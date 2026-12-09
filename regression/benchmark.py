"""Run and measure scripted transfers on fresh copies of the portal fixture."""

import argparse
import os
from pathlib import Path
from statistics import median
from tempfile import mkdtemp

from run import fingerprint, read_json, write_json
from run_client import DEFAULT_PROFILE, REPO, RegressionClient


OVERWORLD = "minecraft:overworld"
NETHER = "minecraft:the_nether"
CASES = {
    "nether-direct": ("主世界→下界", "transfer-nether", [NETHER, OVERWORLD, NETHER], 0),
    "nether-resume": ("主世界→下界（载货重开）", "transfer-nether", [NETHER, OVERWORLD, NETHER], 1),
    "via-nether": ("主世界→下界→主世界（旧门失效）", "transfer-via-nether", [NETHER, OVERWORLD], 0),
    "end-local": ("末地本地搬运与跨界前置拒绝", "transfer-end", [], 0),
}


def make_scene(case, out):
    _, scene_id, _, _ = CASES[case]
    scene = read_json(REPO / f"regression/scenes/{scene_id}.json")
    scene.update(id=f"bench-{case}", measureTransfer=True)
    steps = scene["steps"]
    if case == "nether-direct":
        steps[:] = [step for step in steps if step["op"] not in {"restart", "packSlot", "transferResume"}]
    spec, = (step["args"] for step in steps if step["op"] == "transferStart" and not step.get("expectRejection"))
    dimension = scene.get("startDimension", OVERWORLD)
    for side, expected in (("from", 0), ("to", spec["amount"])):
        steps.append({"id": f"verify-{side}-item-total", "op": "itemCount", "item": spec["item"],
                      "pos": spec[side], "dimension": spec.get(f"{side}Dimension", dimension), "expect": {"count": expected}})
    steps.append({"id": "verify-pack-item-total", "op": "itemCount", "item": spec["item"], "expect": {"count": 0}})
    path = out / f"{case}.json"
    write_json(path, scene)
    return path


def measure(case, result):
    probe = result["transferMetrics"]
    first, *rest = probe["samples"]
    last = rest[-1]
    checks = {row["id"]: row["actual"]["count"] for row in result["steps"] if row["id"].endswith("-item-total")}
    if (first.get("marker") != "transferStart" or first["activeTicks"] != 0 or last["state"] != "complete"
            or last["inTransit"] != 0 or last["delivered"] != first["amount"]
            or checks != {"verify-from-item-total": 0, "verify-to-item-total": first["amount"], "verify-pack-item-total": 0}):
        raise ValueError("首尾采样、工具回执与实物数量不一致。")
    portals, batches = [], []
    pickup = None
    previous = first
    for row in rest:
        if row["dimension"] != previous["dimension"]:
            portals.append({"from": previous["dimension"], "to": row["dimension"], "tick": row["activeTicks"]})
        delivered = row["delivered"] - previous["delivered"]
        if row["inTransit"] > previous["inTransit"]:
            if pickup is not None or previous["inTransit"] != 0:
                raise ValueError("上一批货物尚未交付。")
            pickup = row
        if delivered:
            if pickup is None or row["inTransit"] != 0 or delivered != pickup["inTransit"]:
                raise ValueError("批次取货和交付数量不一致。")
            batches.append({"items": delivered, "pickupTick": pickup["activeTicks"], "deliveryTick": row["activeTicks"],
                            "carryTicks": row["activeTicks"] - pickup["activeTicks"]})
            pickup = None
        previous = row
    _, _, expected_portals, expected_reopens = CASES[case]
    markers = [row["marker"] for row in rest if "marker" in row]
    if ([row["to"] for row in portals] != expected_portals or markers != ["restart", "transferResume"] * expected_reopens
            or pickup is not None or sum(batch["items"] for batch in batches) != last["delivered"]
            or last["writes"] != 2 * len(batches)):
        raise ValueError("实际过门、重开或容器写入次数与场景不一致。")
    ticks, nanos = probe["activeTicks"], probe["activeNanos"]
    if ticks <= 0 or nanos <= 0 or (ticks, nanos) != (last["activeTicks"], last["activeNanos"]):
        raise ValueError("任务结束采样的计时无效。")
    return {"items": last["delivered"], "activeTicks": ticks, "activeSeconds": nanos / 1e9,
            "itemsPerSecond": last["delivered"] * 1e9 / nanos, "writes": last["writes"],
            "portals": portals, "batches": batches, "reopens": expected_reopens}


def write_report(out, manifest, trials):
    write_json(out / "metrics.json", {**manifest, "trials": trials})
    lines = ["# 搬运执行与效率", "", "耗时从派发到任务完成。游戏刻和实际秒数都扣除测试布置、关闭及重开世界的停顿。",
             "每格速度先逐轮计算物品数除以实际执行秒数，再取中位数。启动到退出另见 JSON。", "",
             "| 场景 | 通过 | 每轮交付 | 执行刻中位数（最小–最大） | 实际秒中位数 | 件/秒中位数 | 过门次数 |",
             "| --- | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for case, (label, _, _, _) in CASES.items():
        selected = [trial for trial in trials if trial["case"] == case]
        if not selected:
            continue
        passed = [trial["measurement"] for trial in selected if trial["status"] == "passed"]
        if passed:
            ticks = [row["activeTicks"] for row in passed]
            stats = (f'{passed[0]["items"]} | {median(ticks):g}（{min(ticks)}–{max(ticks)}） | '
                     f'{median(row["activeSeconds"] for row in passed):.2f} | '
                     f'{median(row["itemsPerSecond"] for row in passed):.2f} | {len(passed[0]["portals"])}')
        else:
            stats = "— | — | — | — | —"
        lines.append(f"| {label} | {len(passed)}/{len(selected)} | {stats} |")
    lines += ["", "## 每轮批次与过门", "",
              "时间为累计执行刻。批次列依次为取货刻、交付刻、数量。过门列记录实际维度变化。", "",
              "| 用例 | 轮次 | 每批取货→交付（件数） | 过门刻 | 证据 |", "| --- | ---: | --- | --- | --- |"]
    for trial in trials:
        data = trial.get("measurement")
        if data:
            batches = "、".join(f'{b["pickupTick"]}→{b["deliveryTick"]}（{b["items"]}）' for b in data["batches"])
            portals = "、".join(str(portal["tick"]) for portal in data["portals"]) or "无"
        else:
            batches, portals = trial["reason"].replace("|", "\\|").replace("\n", " "), "失败"
        evidence = f'[结果](../../regression-results/{trial["run"]}/result.json)' if "run" in trial else "见客户端日志"
        lines.append(f'| {trial["case"]} | {trial["trial"]} | {batches} | {portals} | {evidence} |')
    (out / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", action="append", choices=CASES, help="可重复传入，默认全部用例")
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--template", type=Path, help="包含已知地狱门网的已关闭测试存档。默认使用实例的 wtest")
    parser.add_argument("--minecraft", default=REPO.parent / ".minecraft", type=Path)
    parser.add_argument("--profile", default=DEFAULT_PROFILE)
    parser.add_argument("--java", default=Path(os.environ.get("APPDATA", ".")) / ".minecraft/runtime/java-runtime-epsilon/bin/java.exe", type=Path)
    parser.add_argument("--timeout", type=int, default=150, help="每次启动的最长秒数")
    args = parser.parse_args()
    if args.repeats < 1 or args.timeout < 1:
        parser.error("轮数与超时必须为正整数。")
    cases = tuple(dict.fromkeys(args.case or CASES))
    client = RegressionClient(args.minecraft, args.profile, args.java, args.timeout)
    template = (args.template or client.template).resolve(strict=True)
    nether = set(cases) - {"end-local"}
    manifest = {"profile": args.profile, "jarSha256": client.fingerprints, "repeats": args.repeats, "cases": cases}
    if nether:
        manifest["routeSha256"] = fingerprint(template / "aicraft/routes-v1.json")
    root = REPO / "build/transfer-benchmarks"
    root.mkdir(parents=True, exist_ok=True)
    out = Path(mkdtemp(prefix="run-", dir=root))
    scenes = {case: make_scene(case, out) for case in cases}
    trials = []
    print(f"基准测试报告 · {out}", flush=True)
    for number in range(1, args.repeats + 1):
        for case in cases:
            print(f"{case} · {number}/{args.repeats}", flush=True)
            trial = {"case": case, "trial": number, "status": "failed"}
            try:
                evidence, wall, instance, launches = client.run(template, scenes[case], seed_routes=case in nether)
                result = read_json(evidence / "result.json")
                trial.update(run=result["run"], launchToExitSeconds=wall, clientLaunches=launches,
                             instance=instance.name)
                if result["status"] != "passed":
                    raise ValueError(f'{result.get("failedStep", "场景失败")} · {result.get("reason", "无详细原因")}')
                trial.update(measurement=measure(case, result), status="passed")
            except (RuntimeError, ValueError) as error:
                trial["reason"] = str(error)
                print(trial["reason"], flush=True)
            trials.append(trial)
            write_report(out, manifest, trials)
    print(out / "summary.md", flush=True)
    return int(any(trial["status"] != "passed" for trial in trials))


if __name__ == "__main__":
    raise SystemExit(main())
