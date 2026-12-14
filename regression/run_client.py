"""Launch an isolated Windows Fabric client against a regression world copy."""

import argparse
from dataclasses import dataclass
import os
from pathlib import Path
import re
from secrets import randbits
import shutil
import subprocess
from tempfile import mkdtemp
from time import perf_counter

from run import archive, fingerprint, prepare, prepare_fresh, read_json, write_json


REPO = Path(__file__).resolve().parent.parent
DEFAULT_PROFILE = "26.3-Fabric 0.20.1"
DEFAULT_JAVA = Path(os.environ.get("APPDATA", ".")) / ".minecraft/runtime/java-runtime-epsilon/bin/java.exe"
DEFAULT_GO_MODEL = "deepseek-v4.1-flash"
MAX_CLIENT_ATTEMPTS = 6


@dataclass(frozen=True)
class OpenCodeGo:
    key_file: Path
    model: str
    thinking: str
    json_mode: bool

    def credential(self):
        key = self.key_file.read_text(encoding="utf-8-sig").strip()
        if not re.fullmatch(r"[A-Za-z0-9_.-]{8,512}", key):
            raise ValueError("密钥文件应只包含一个 OpenCode Go API 密钥。")
        return key


class RegressionClient:
    def __init__(self, minecraft, profile, java, timeout):
        self.minecraft = minecraft.resolve()
        self.profile = profile
        self.java = java.resolve(strict=True)
        self.timeout = timeout
        directory = self.minecraft / "versions" / profile
        self.version = read_json(directory / f"{profile}.json")
        self.template = directory / "saves/wtest"
        api = sorted((directory / "mods").glob("fabric-api-*.jar"))
        if len(api) != 1:
            raise ValueError("测试配置的 mods 目录应有一份 Fabric API。")
        version = read_json(REPO / "src/main/resources/fabric.mod.json")["version"]
        self.jars = (api[0], REPO / f"build/libs/aicraft-{version}.jar",
                     REPO / f"build/libs/aicraft-regression-{version}.jar")
        self.fingerprints = {jar.name: fingerprint(jar) for jar in self.jars}
        libraries = []
        for library in self.version["libraries"]:
            path = library.get("downloads", {}).get("artifact", {}).get("path")
            if not path:
                group, name, release, *classifier = library["name"].split(":")
                stem = f"{group.replace('.', '/')}/{name}/{release}/{name}-{release}"
                path = stem + ("-" + classifier[0] if classifier else "") + ".jar"
            resolved = self.minecraft / "libraries" / path
            if resolved.is_file():
                libraries.append(str(resolved))
        libraries.append(str((directory / f"{profile}.jar").resolve(strict=True)))
        self.classpath = os.pathsep.join(libraries)

    def run(self, template, scene, seed_routes=False, live=None, seed=None, no_monsters=False, kit=None, natural_observer=None):
        scenario = read_json(scene)
        fresh = scenario.get("fixture") == "natural"
        if (scenario.get("liveModelTest") is True) != (live is not None):
            raise ValueError("实时模型配置与用例的 liveModelTest 不一致。")
        if fresh and (template is not None or seed_routes) or not fresh and (seed is not None or no_monsters):
            raise ValueError("新世界不能使用基准存档或路线。指定种子或关闭怪物生成只适用于新世界用例。")
        if kit is not None:
            if not fresh:
                raise ValueError("开局 Kit 只适用于新世界用例。")
            scenario["starterKit"] = read_json(kit)
        if natural_observer is not None:
            if not fresh:
                raise ValueError("复现出生脚位需要自然生成世界。")
            scenario["naturalObserver"] = natural_observer
        if fresh and seed is None:
            seed = randbits(64) - (1 << 63)
        instance = Path(mkdtemp(prefix="test-client-", dir=REPO / "build"))
        for name in ("mods", "saves", "natives"):
            (instance / name).mkdir()
        for jar in self.jars:
            copied = instance / "mods" / jar.name
            shutil.copy2(jar, copied)
            if fingerprint(copied) != self.fingerprints[jar.name]:
                raise RuntimeError(f"测试期间 JAR 已发生变化 · {jar.name}")
        if "projection" in scenario:
            refs = REPO.parent / "refs"
            for mod in ("litematica-fabric-26.3-0.29.2.jar", "malilib-fabric-26.3-0.30.3.jar"):
                shutil.copy2(refs / mod, instance / "mods")
            relative = Path(scenario["projection"]["file"])
            if relative.anchor or ".." in relative.parts or relative.suffix != ".litematic":
                raise ValueError("Invalid schematic path")
            target = instance / "schematics" / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(refs / "schematics" / relative, target)
        world = prepare_fresh(instance / "saves", scenario, seed, no_monsters) if fresh else prepare(template, instance / "saves", scene)
        if fresh:
            print(f"原版新世界 · 种子 {seed} · {instance}", flush=True)
        if seed_routes:
            (world / "aicraft").mkdir()
            shutil.copy2(template / "aicraft/routes-v1.json", world / "aicraft/routes-v1.json")
        (instance / "options.txt").write_text(
            "pauseOnLostFocus:false\nrenderDistance:5\nsimulationDistance:5\nmaxFps:30\n", encoding="utf-8")
        if live is not None:
            (instance / "config").mkdir()
            write_json(instance / "config/aicraft-model.json", {"provider": "opencode-go", "model": live.model,
                                                               "thinking": live.thinking, "jsonMode": live.json_mode})
        natives = instance / "natives"
        command = [str(self.java), "-Xmx3G", "--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED",
                   f"-Djava.library.path={natives}", f"-Dorg.lwjgl.system.SharedLibraryExtractPath={natives}",
                   "-Daicraft.regression.autorun=true", "-Dminecraft.launcher.brand=aicraft-regression",
                   "-cp", self.classpath, "net.fabricmc.loader.impl.launch.knot.KnotClient",
                   "--username", "AICraftQA", "--uuid", "c7ef4c36-a219-4cee-b96b-30ef333ccbca", "--accessToken", "0",
                   "--version", self.profile, "--gameDir", str(instance), "--assetsDir", str(self.minecraft / "assets"),
                   "--assetIndex", str(self.version["assetIndex"]["id"]), "--clientId", "0", "--xuid", "0",
                   "--userType", "legacy", "--versionType", "test", "--width", "854", "--height", "480"]
        redact = set()
        start = perf_counter()
        for attempt in range(MAX_CLIENT_ATTEMPTS):
            control = world / "aicraft-regression"
            result, restart = control / "result.json", control / "restart.json"
            prior_restart = restart.read_bytes() if restart.is_file() else None
            launch = ([command[0], f"-Daicraft.regression.createWorld={world.name}", *command[1:]]
                      if fresh and not (world / "level.dat").is_file()
                      else [*command, "--quickPlaySingleplayer", world.name])
            env = os.environ.copy()
            for name in ("OPENCODE_API_KEY", "DEEPSEEK_API_KEY"):
                env.pop(name, None)
            if live is not None:
                key = live.credential()
                env["OPENCODE_API_KEY"] = key
                redact.add(key.encode("utf-8"))
            with (instance / f"client-console-{attempt + 1}.log").open("wb") as log:
                try:
                    client = subprocess.run(launch, cwd=instance, env=env, stdout=log, stderr=subprocess.STDOUT,
                                            creationflags=subprocess.CREATE_NO_WINDOW, timeout=self.timeout)
                except subprocess.TimeoutExpired as error:
                    raise RuntimeError(f"客户端启动或运行超时 · {instance}") from error
            if result.is_file():
                break
            started = (control / "started").is_file()
            restart_requested = restart.is_file()
            if started and not restart_requested:
                break
            if attempt + 1 == MAX_CLIENT_ATTEMPTS:
                break
            if restart_requested and restart.read_bytes() != prior_restart:
                print("已保存并重开本轮测试世界", flush=True)
            elif fresh and not started and not restart_requested:
                # Minecraft can write level.dat before the dimension settings are saved.
                # Keep the interrupted world for diagnosis and retry generation with the original seed.
                print(f"测试尚未开始，客户端退出码 {client.returncode} · 保留 {world.name}，按同一种子重新生成", flush=True)
                world = prepare_fresh(instance / "saves", scenario, seed, no_monsters)
        if not result.is_file():
            raise RuntimeError(f"客户端退出码 {client.returncode}，缺少结果 · {instance}")
        wall_seconds = perf_counter() - start
        out = REPO / "build/regression-results"
        archive(world, out, redact)
        return out / read_json(result)["run"], wall_seconds, instance, attempt + 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenes", nargs="+", type=Path)
    parser.add_argument("--template", type=Path, help="已退出的基准存档，默认使用 wtest")
    parser.add_argument("--seed", type=int, help="新世界种子，省略时每个用例独立随机生成")
    parser.add_argument("--no-monsters", action="store_true", help="创建新世界时通过原版规则关闭怪物生成")
    parser.add_argument("--kit", type=Path, help="新世界的初始背包与随身库存配置，开启死亡保留物品")
    parser.add_argument("--natural-observer", nargs=3, type=int, metavar=("X","Y","Z"),
                        help="新世界召唤机器人前复现测试玩家的出生脚位")
    parser.add_argument("--minecraft", type=Path, default=REPO.parent / ".minecraft")
    parser.add_argument("--profile", default=DEFAULT_PROFILE)
    parser.add_argument("--java", type=Path, default=DEFAULT_JAVA)
    parser.add_argument("--timeout", type=int, help="每次启动的最长秒数，新世界默认 2700，其他模型用例 900，离线用例 150")
    parser.add_argument("--seed-routes", action="store_true", help="把基准存档的已知路线复制给用例")
    parser.add_argument("--opencode-key-file", type=Path, help="每次启动从该文件读取单行密钥")
    parser.add_argument("--model", default=DEFAULT_GO_MODEL)
    parser.add_argument("--thinking", choices=("off", "auto", "on"), default="auto")
    parser.add_argument("--json-mode", action=argparse.BooleanOptionalAction,
                        help="向 OpenCode Go 请求 JSON 响应格式，DeepSeek V4.1 Flash 默认开启")
    args = parser.parse_args()
    if args.timeout is not None and args.timeout < 1:
        parser.error("超时必须为正整数。")
    if args.seed is not None and not -(1 << 63) <= args.seed < (1 << 63):
        parser.error("种子必须是有符号 64 位整数。")
    json_mode = args.json_mode if args.json_mode is not None else args.model.removeprefix("opencode-go/") == DEFAULT_GO_MODEL
    live = OpenCodeGo(args.opencode_key_file, args.model, args.thinking, json_mode) if args.opencode_key_file else None
    scenes = [(scene, read_json(scene).get("fixture") == "natural") for scene in args.scenes]
    default_timeout = 2700 if any(fresh for _, fresh in scenes) else 900 if live else 150
    client = RegressionClient(args.minecraft, args.profile, args.java, args.timeout or default_timeout)
    failures = 0
    for scene, fresh in scenes:
        print(scene, flush=True)
        try:
            template = args.template if fresh else (args.template or client.template).resolve(strict=True)
            out, seconds, _, _ = client.run(template, scene, seed_routes=args.seed_routes, live=live, seed=args.seed,
                                              no_monsters=args.no_monsters, kit=args.kit, natural_observer=args.natural_observer)
            result = read_json(out / "result.json")
            audit = read_json(out / "live-model.json") if live else None
            status = audit["status"] if audit else result["status"]
            print(f'{result["scene"]} · {status} · {len(result["steps"])} 步 · {result["elapsedTicks"]} 刻'
                  f' · 客户端 {seconds:.1f} 秒', flush=True)
            if status != "passed":
                failures += 1
                if result["status"] != "passed":
                    print(f'{result.get("failedStep", "")} · {result.get("reason", "")}', flush=True)
                for issue in audit["issues"] if audit else ():
                    print(issue, flush=True)
        except (OSError, RuntimeError, ValueError) as error:
            print(error, flush=True)
            failures += 1
    return int(failures > 0)


if __name__ == "__main__":
    raise SystemExit(main())
