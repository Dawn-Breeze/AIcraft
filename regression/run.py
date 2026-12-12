"""Prepare an isolated test save and archive its local regression evidence."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import gzip
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import re
import shutil
from statistics import median
import struct
from uuid import uuid4


SMOKE = Path(__file__).with_name("scenes") / "smoke.json"
STATE_DIRECTORIES = ("dimensions", "data", "datapacks", "generated", "region", "entities", "poi", "DIM-1", "DIM1")
REGION_NAME = re.compile(r"r\.-?\d+\.-?\d+\.mca")


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def fingerprint(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def world_root(path):
    path = path.resolve(strict=True)
    if (path / "level.dat").is_file():
        return path
    worlds = [child for child in path.iterdir() if child.is_dir() and (child / "level.dat").is_file()]
    if len(worlds) != 1:
        raise ValueError("指定目录应包含 level.dat，或只包裹一个世界目录。")
    return worlds[0]


def read_nbt(path):
    """Decode a gzip NBT metadata file without interpreting any chunk payloads."""
    limit = 32 * 1024 * 1024
    with gzip.open(path, "rb") as stream:
        raw = stream.read(limit + 1)
    if len(raw) > limit:
        raise ValueError("level.dat 解压后过大。")
    reader = BytesIO(raw)

    def take(length):
        if length < 0 or length > len(raw) - reader.tell():
            raise ValueError("level.dat 的 NBT 长度无效。")
        return reader.read(length)

    def number(fmt):
        fmt = ">" + fmt
        return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]

    def string():
        return take(number("H")).decode("utf-8", errors="replace")

    def payload(kind, depth):
        if depth > 64:
            raise ValueError("level.dat 的 NBT 嵌套过深。")
        formats = {1: "b", 2: "h", 3: "i", 4: "q", 5: "f", 6: "d"}
        if kind in formats:
            return number(formats[kind])
        if kind in (7, 11, 12):
            take(number("i") * {7: 1, 11: 4, 12: 8}[kind])
            return None
        if kind == 8:
            return string()
        if kind == 9:
            item_kind, length = number("B"), number("i")
            if length < 0 or length > 1_000_000:
                raise ValueError("level.dat 的 NBT 列表长度无效。")
            for _ in range(length):
                payload(item_kind, depth + 1)
            return None
        if kind == 10:
            values = {}
            while child := number("B"):
                name = string()
                values[name] = payload(child, depth + 1)
            return values
        raise ValueError(f"level.dat 包含未知的 NBT 类型 {kind}。")

    if number("B") != 10:
        raise ValueError("level.dat 缺少 NBT 根复合标签。")
    string()
    return payload(10, 0)


def inspect_world(world):
    data = read_nbt(world / "level.dat")["Data"]
    version = data.get("Version", {})
    settings_file = world / "data" / "minecraft" / "world_gen_settings.dat"
    settings = read_nbt(settings_file).get("data", {}) if settings_file.is_file() else data.get("WorldGenSettings", {})
    # Minecraft 26.3 has dimensions/<namespace>/<path>/region. Legacy saves can have region or DIM*/region.
    candidates = [world / "region", world / "DIM-1" / "region", world / "DIM1" / "region"]
    dimensions = world / "dimensions"
    if dimensions.is_dir():
        candidates.extend(dimensions.rglob("region"))
    regions = {}
    for directory in sorted(candidates):
        if directory.is_dir():
            count = sum(entry.is_file() and REGION_NAME.fullmatch(entry.name) is not None
                        for entry in directory.iterdir())
            regions[directory.relative_to(world).as_posix()] = count
    return {"dataVersion": data.get("DataVersion", version.get("Id")), "gameVersion": version.get("Name"),
            "seed": settings.get("seed", data.get("RandomSeed")), "regions": regions}


@contextmanager
def closed_world(world):
    lock_path = world / "session.lock"
    if not lock_path.exists():
        yield
        return
    with lock_path.open("r+b") as lock:
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB, 1)
        except OSError as error:
            raise ValueError("世界正在使用。退出该世界后重新运行。") from error
        yield


def copy_template(source, target):
    files = {}

    def copy(folder):
        for entry in sorted(folder.iterdir()):
            if entry.is_symlink() or entry.is_junction():
                raise ValueError(f"基准存档包含链接 {entry.relative_to(source)}。")
            relative = entry.relative_to(source)
            if entry.is_dir():
                copy(entry)
            elif entry.is_file():
                save_file(entry, relative)

    def save_file(entry, relative):
        if entry.is_symlink() or entry.is_junction():
            raise ValueError(f"基准存档包含链接 {relative}。")
        destination = target / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(entry, destination)
        files[relative.as_posix()] = fingerprint(destination)

    save_file(source / "level.dat", Path("level.dat"))
    for name in STATE_DIRECTORIES:
        folder = source / name
        if folder.is_symlink() or folder.is_junction():
            raise ValueError(f"基准存档包含链接 {name}。")
        if folder.is_dir():
            copy(folder)
    return files


def prepare(template, saves, scene_file):
    source = world_root(template)
    saves = saves.resolve(strict=True)
    if not saves.is_dir() or saves.is_relative_to(source):
        raise ValueError("测试副本应放在基准存档之外的 saves 目录。")
    scene = read_json(scene_file)
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,39}", scene["id"]) or not scene["steps"]:
        raise ValueError("用例集 ID 或步骤无效。")
    step_ids = [step["id"] for step in scene["steps"]]
    if len(step_ids) != len(set(step_ids)):
        raise ValueError("用例步骤 ID 需要唯一。")
    run = f"{scene['id']}-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}-{uuid4().hex[:8]}"
    with closed_world(source):
        metadata = inspect_world(source)
        if metadata["gameVersion"] != "26.3":
            raise ValueError(f"当前夹具需要 26.3 存档，基准版本为 {metadata['gameVersion']}。")
        staged = saves.parent / (".aicraft-preparing-" + run)
        staged.mkdir()
        try:
            baseline = copy_template(source, staged)
            if any(fingerprint(source / key) != digest for key, digest in baseline.items()):
                raise ValueError("基准存档复制时发生变化，请退出世界后重试。")
            control = staged / "aicraft-regression"
            control.mkdir()
            write_json(control / "scene.json", scene)
            write_json(control / "run.json", {"schema": 1, "run": run, "world": metadata,
                                              "baseline": baseline, "sceneSha256": fingerprint(control / "scene.json")})
            destination = saves / ("aicraft-test-" + run)
            staged.rename(destination)
        finally:
            if staged.exists():
                shutil.rmtree(staged)
    return destination


def prepare_fresh(saves, scene, seed, no_monsters=False):
    if scene.get("fixture") != "natural" or not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,39}", scene["id"]):
        raise ValueError("新世界需要 fixture 为 natural 且用例 ID 有效。")
    preset = scene.get("worldPreset")
    if preset not in (None, "flat_void"):
        raise ValueError(f"未知的测试世界预设 · {preset}")
    step_ids = [step["id"] for step in scene["steps"]]
    if not step_ids or len(step_ids) != len(set(step_ids)):
        raise ValueError("用例需要至少一步且步骤 ID 唯一。")
    run = f"{scene['id']}-{datetime.now(timezone.utc):%Y%m%dT%H%M%SZ}-{uuid4().hex[:8]}"
    world = saves / ("aicraft-test-" + run)
    control = world / "aicraft-regression"
    world.mkdir()
    control.mkdir()
    write_json(control / "scene.json", scene)
    world_config = {"gameVersion": "26.3", "fresh": True, "seed": seed,
                    "noMonsters": no_monsters, "keepInventory": "starterKit" in scene}
    if preset is not None:
        world_config["worldPreset"] = preset
    write_json(control / "run.json", {"schema": 1, "run": run, "baseline": {}, "world": world_config,
                                      "sceneSha256": fingerprint(control / "scene.json")})
    return world


def live_model_report(scene, result, events):
    by_task = {}
    for row in events:
        by_task.setdefault(row.get("task"), []).append(row)
    labels = result.get("liveTasks", {})
    coverage, issues = {}, []
    for label, check in scene.get("liveExpect", {}).items():
        task = by_task.get(labels.get(label), []) if label in labels else []
        requests = [r["data"] for r in task if r["kind"] == "model/request"]
        replies = [r["data"] for r in task if r["kind"] == "model/result"]
        decisions = [r["data"] for r in task if r["kind"] == "model/decision"]
        thinking_requests = sum(r.get("thinkingRequested") is True for r in requests)
        request_modes = {r["requestId"]: r.get("thinkingRequested") for r in requests}
        ordinary = [r for r in replies if r["received"] and request_modes.get(r["requestId"]) is False]
        reasoning_replies = sum(r.get("reasoningReturned") is True for r in replies)
        calls = [r for r in task if r["kind"] == "tool/call"]
        tools = [r["data"]["tool"] for r in task if r["kind"] == "tool/result"
                 and r["data"]["receipt"]["state"] == "verified"]
        terminal = [r for r in task if r["kind"] in {"goal/completed", "goal/cancelled"}]
        terminal_kind = terminal[-1]["kind"] if terminal else None
        if label not in labels or terminal_kind != check.get("terminal"):
            issues.append(f"{label}: unexpected terminal event {terminal_kind}")
        if terminal_kind == "goal/cancelled" and any(r["seq"] > terminal[-1]["seq"] for r in calls):
            issues.append(f"{label}: new tool call after cancellation")
        if (len(requests) < check.get("minRequests", 0) or len(decisions) < check.get("minDecisions", 0)
                or set(check.get("verifiedTools", [])) - set(tools)):
            issues.append(f"{label}: missing decisions or verified tools")
        if thinking_requests < check.get("minThinkingRequests", 0):
            issues.append(f"{label}: expected reasoning requests were not made")
        if "maxThinkingRequests" in check and thinking_requests > check["maxThinkingRequests"]:
            issues.append(f"{label}: automatic reasoning budget was exceeded")
        if check.get("verifyReasoningControl") and (not ordinary or not reasoning_replies
                                                   or any(r.get("reasoningReturned") is not False for r in ordinary)):
            issues.append(f"{label}: provider did not confirm both reasoning modes")
        if check.get("noRequests") and (requests or calls):
            issues.append(f"{label}: a deleted queued task was started")
        if check.get("noToolCalls") and calls:
            issues.append(f"{label}: tool call was dispatched during the cancellation test")
        routed_replies = sum(r["kind"] == "message/routed" and r["data"].get("kind") == "REPLY" for r in task)
        if check.get("requireChatReply") and not routed_replies:
            issues.append(f"{label}: chat reply was not routed to the original task")
        revisions = {r["intentRevision"] for r in requests}
        revision = check.get("requireRevision")
        if revision is not None and revision not in revisions:
            issues.append(f"{label}: model never received the required intent revision")
        verified_order = iter(tools)
        if not all(any(observed == required for observed in verified_order) for required in check.get("orderedTools", [])):
            issues.append(f"{label}: verified tools occurred in the wrong order")
        times = [r["elapsedMs"] for r in replies if r["received"]]
        coverage[label] = {"terminal": terminal_kind, "modelRequests": len(requests), "modelDecisions": len(decisions),
                           "requestsThinkingOn": thinking_requests,
                           "requestRevisions": sorted(revisions),
                           "modelErrors": len(replies) - len(times), "ignoredOrPendingRequests": len(requests) - len(replies),
                           "modelResponseMedianMs": median(times) if times else None, "successfulResponseMs": sum(times),
                           "reasoningReplies": reasoning_replies,
                           "ordinaryRepliesWithReasoning": sum(r.get("reasoningReturned") is True for r in ordinary),
                           "reportedInputTokens": sum(r.get("inputTokens", 0) for r in replies),
                           "reportedOutputTokens": sum(r.get("outputTokens", 0) for r in replies),
                           "verifiedTools": tools, "toolCalls": len(calls), "routedChatReplies": routed_replies,
                           "modelRejects": sum(r["kind"] == "model/rejected" for r in task)}
    model_ids = sorted({r["data"]["model"] for r in events if r["kind"] == "model/request"})
    if not model_ids or not any(r["kind"] == "model/result" and r["data"]["received"] for r in events):
        issues.append("no successful OpenCode Go response")
    status = "passed" if result["status"] == "passed" and not issues else "failed"
    return {"status": status, "models": model_ids, "tasks": coverage, "issues": issues}


def archive(save, out, redact=()):
    world = world_root(save)
    control = world / "aicraft-regression"
    with closed_world(world):
        manifest = read_json(control / "run.json")
        result = read_json(control / "result.json")
        if result["run"] != manifest["run"] or fingerprint(control / "scene.json") != manifest["sceneSha256"]:
            raise ValueError("用例或报告与本轮清单不匹配。")
        run = manifest["run"]
        if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*-\d{8}T\d{6}Z-[0-9a-f]{8}", run):
            raise ValueError("本轮 ID 无效。")
        journal = world / "aicraft" / "events.jsonl"
        scene = read_json(control / "scene.json")
        planning = scene.get("planningTest") is True
        live = scene.get("liveModelTest") is True
        if planning and live:
            raise ValueError("同一用例只能选择一种模型模式。")
        model_requests = {}
        model_tasks = set()
        events_for_live_report = []
        receipts = set()
        event_count = 0
        if journal.exists():
            with journal.open(encoding="utf-8") as events:
                for line in events:
                    row = json.loads(line)
                    if live:
                        events_for_live_report.append(row)
                    event_count += 1
                    kind = row["kind"]
                    if kind.startswith("model/"):
                        if not planning and not live:
                            raise ValueError("无模型用例的日志里有模型事件。")
                        data = row["data"]
                        task = row["task"]
                        if kind == "model/request":
                            if data.get("provider") != ("opencode-go" if live else "scripted") or data.get("requestId") != row["seq"]:
                                raise ValueError("规划请求的提供商或请求编号与用例不符。")
                            model_requests[row["seq"]] = (task, data["intentRevision"])
                            model_tasks.add(task)
                        elif kind in ("model/result", "model/decision"):
                            if model_requests.get(data["requestId"]) != (task, data["intentRevision"]):
                                raise ValueError("规划结果与原请求不匹配。")
                        elif kind not in ("model/plan", "model/rejected") or task not in model_tasks:
                            raise ValueError("规划日志中出现未认领的模型事件。")
                    if row["kind"] == "tool/result":
                        receipts.add(row["data"]["job"])
        if any(step["job"] not in receipts for step in result["steps"] if "job" in step):
            raise ValueError("报告中的作业与日志回执不匹配。")
        result_dir = out / run
        result_dir.mkdir(parents=True, exist_ok=False)
        def copy_evidence(path):
            if redact:
                payload = path.read_bytes()
                for word in redact:
                    payload = payload.replace(word, b"[redacted]")
                (result_dir / path.name).write_bytes(payload)
            else:
                shutil.copyfile(path, result_dir / path.name)
        for name in ("run.json", "scene.json", "result.json"):
            copy_evidence(control / name)
        for name in ("events.jsonl", "routes-v1.json"):
            value = world / "aicraft" / name
            if value.is_file():
                copy_evidence(value)
        saved_metadata = inspect_world(world)
        if manifest["world"].get("fresh") and saved_metadata["seed"] != manifest["world"]["seed"]:
            raise ValueError("新世界存档的种子与用例清单不一致。")
        selected = {}
        if manifest["world"].get("noMonsters"):
            selected.update({f"minecraft:{rule}": False for rule in (
                "spawn_monsters", "spawn_patrols", "spawn_phantoms", "spawn_wardens", "spawner_blocks_work", "raids")})
        if manifest["world"].get("keepInventory"):
            selected["minecraft:keep_inventory"] = True
        if selected:
            rules = read_nbt(world / "data/minecraft/game_rules.dat")["data"]
            mismatches = [rule for rule, value in selected.items() if rules.get(rule) != value]
            if mismatches:
                raise ValueError(f"新世界存档的游戏规则未按场景写入 · {', '.join(mismatches)}")
            saved_metadata["gameRules"] = {rule: bool(rules[rule]) for rule in selected}
        write_json(result_dir / "world-after.json", {**saved_metadata,
                   "levelSha256": fingerprint(world / "level.dat"), "journalEvents": event_count,
                   "scriptedPlanningRequests": len(model_requests) if planning else 0,
                   "livePlanningRequests": len(model_requests) if live else 0})
        measured = live_model_report(scene, result, events_for_live_report) if live else None
        if measured is not None:
            write_json(result_dir / "live-model.json", measured)
    status = measured["status"] if measured is not None else result["status"]
    print(f"{status} · {result_dir.resolve()}")
    return 0 if status == "passed" else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    probe = commands.add_parser("inspect")
    probe.add_argument("world", type=Path)
    setup = commands.add_parser("prepare")
    setup.add_argument("--template", required=True, type=Path)
    setup.add_argument("--saves", required=True, type=Path)
    setup.add_argument("--scene", default=SMOKE, type=Path)
    finish = commands.add_parser("archive")
    finish.add_argument("world", type=Path)
    finish.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    try:
        if args.command == "inspect":
            print(json.dumps(inspect_world(world_root(args.world)), ensure_ascii=False, indent=2))
        elif args.command == "prepare":
            print(prepare(args.template, args.saves, args.scene))
        else:
            return archive(args.world, args.out)
    except (OSError, ValueError, KeyError, EOFError) as error:
        parser.exit(2, f"{error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
