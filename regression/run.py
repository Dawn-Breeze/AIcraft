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


def archive(save, out):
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
        receipts = set()
        event_count = 0
        if journal.exists():
            with journal.open(encoding="utf-8") as events:
                for line in events:
                    row = json.loads(line)
                    event_count += 1
                    if row["kind"].startswith("model/"):
                        raise ValueError("日志里有模型事件，不能作为纯脚本回归归档。")
                    if row["kind"] == "tool/result":
                        receipts.add(row["data"]["job"])
        if any(step["job"] not in receipts for step in result["steps"] if "job" in step):
            raise ValueError("报告中的作业与日志回执不匹配。")
        result_dir = out / run
        result_dir.mkdir(parents=True, exist_ok=False)
        for name in ("run.json", "scene.json", "result.json"):
            shutil.copyfile(control / name, result_dir / name)
        for name in ("events.jsonl", "routes-v1.json"):
            value = world / "aicraft" / name
            if value.is_file():
                shutil.copyfile(value, result_dir / name)
        write_json(result_dir / "world-after.json", {**inspect_world(world),
                   "levelSha256": fingerprint(world / "level.dat"), "journalEvents": event_count})
    print(f"{result['status']} · {result_dir.resolve()}")
    return 0 if result["status"] == "passed" else 1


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
