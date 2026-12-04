"""Generate the bundled reference from the 26.3 archive and workspace terminology."""

import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
import zipfile


def rows(markdown, section):
    part = re.split(rf"^## {section}\s+.*$", markdown, maxsplit=1, flags=re.M)[1]
    part = re.split(r"^## ", part, maxsplit=1, flags=re.M)[0]
    return [[cell.strip() for cell in re.split(r"(?<!\\)\|", line.strip()[1:-1])]
            for line in part.splitlines() if line.startswith("| ")]


def chinese_language(jar):
    profile = json.loads(jar.with_suffix(".json").read_text(encoding="utf-8-sig"))
    assets = jar.resolve().parents[2] / "assets"
    index = json.loads((assets / "indexes" / (profile["assetIndex"]["id"] + ".json")).read_text(encoding="utf-8"))
    digest = index["objects"]["minecraft/lang/zh_cn.json"]["hash"]
    return assets / "objects" / digest[:2] / digest


def add_vanilla_names(entries, en, zh, potion_ids):
    en_kind = {"block": "block", "item": "item", "entity_type": "entity",
               "mob_effect": "effect", "enchantment": "enchantment"}
    prefixes = {value: key for key, value in en_kind.items()}
    for key in sorted(en.keys() | zh.keys()):
        match = re.fullmatch(r"(block|item|entity|effect|enchantment)\.minecraft\.([a-z0-9_]+)", key)
        if not match:
            continue
        prefix, path = match.groups()
        kind = prefixes[prefix]
        id = "minecraft:" + path
        category = "block_item" if kind in {"block", "item"} else kind
        entry = entries.setdefault((id, category), dict(id=id, name=zh.get(key, en.get(key)), kinds=[],
                                                         description="", aliases=set()))
        if kind not in entry["kinds"]:
            entry["kinds"].append(kind)
        entry["aliases"].update(value for value in (en.get(key), zh.get(key)) if value)

    for (_, category), entry in list(entries.items()):
        path = entry["id"].removeprefix("minecraft:")
        kind = "item" if "item" in entry["kinds"] else next(iter(entry["kinds"]), "")
        key = f"{en_kind.get(kind, '')}.minecraft.{path}"
        if category == "tag" or ":" not in entry["id"]:
            continue
        if key in zh:
            if entry["name"] != "—" and ":" not in entry["name"]:
                entry["aliases"].add(entry["name"])
            entry["name"] = zh[key]
        if key in en:
            entry["englishName"] = en[key]
        elif "block" in entry["kinds"] and f"block.minecraft.{path}" in en:
            entry["englishName"] = en[f"block.minecraft.{path}"]
        if kind == "item":
            for suffix in (".new", ".desc"):
                label = zh.get(key + suffix) or en.get(key + suffix)
                if not label:
                    continue
                entry["qualifier"] = label
                for language in (en, zh):
                    if key + suffix in language:
                        entry["aliases"].add(language[key + suffix])
                        if key in language:
                            entry["aliases"].add(f"{language[key]} ({language[key + suffix]})")

    for form in ("potion", "splash_potion", "lingering_potion", "tipped_arrow"):
        prefix = f"item.minecraft.{form}.effect."
        variants = {key.removeprefix(prefix) for key in en if key.startswith(prefix)}
        for potion in sorted(variants | potion_ids):
            base = potion.removeprefix("long_").removeprefix("strong_")
            key = prefix + base
            english = en.get(key)
            if not english:
                continue
            chinese = zh.get(key, english)
            aliases = {chinese, english}
            qualifier = "普通"
            if potion.startswith("long_"):
                aliases.update((f"{chinese}（延长）", "延长版" + chinese, f"{english} (Extended)"))
                qualifier = "延长"
            elif potion.startswith("strong_"):
                aliases.update((f"{chinese} II", "强化版" + chinese, f"{english} II", f"{english} (Enhanced)"))
                qualifier = "强化"
            id = "minecraft:" + form
            potion_id = "minecraft:" + potion
            entries[id, "potion/" + potion] = dict(
                id=id, name=chinese, englishName=english, qualifier=qualifier, kinds=["item", "potion"],
                description="通过物品 ID 和 potion_contents 区分具体药水或药箭。",
                components={"potion_contents": {"potion": potion_id}}, aliases=aliases)

    used = Counter(entry["englishName"].casefold() for entry in entries.values()
                   if "item" in entry["kinds"] and entry.get("englishName"))
    for entry in entries.values():
        label = entry.get("englishName")
        if "item" in entry["kinds"] and label and used[label.casefold()] > 1 and "qualifier" not in entry:
            entry["qualifier"] = entry["id"].split(":", 1)[1].replace("_", " ")


def generate(jar, terms, zh_lang):
    markdown = terms.read_text(encoding="utf-8")
    entries = {}
    for section, kind in ((1, "block_item"), (2, "entity_type"), (3, "mob_effect"), (4, "enchantment")):
        for name, key, detail in rows(markdown, section):
            if not key.startswith("minecraft:"):
                continue
            kinds = [kind] if section != 1 else [t for t, label in (("block", "方块"), ("item", "物品")) if label in detail]
            path = key.split(":")[1]
            description = ""
            if "block" in kinds:
                if path.endswith("_log"):
                    description = "树木的原木方块，可在世界中按方块查找。"
                elif path == "barrel":
                    description = "可放置和打开的木制容器方块。"
                else:
                    description = "可在世界中按方块类型查找。"
                if "item" in kinds:
                    description += "同 ID 也有物品形式。"
            entries[key, kind] = dict(id=key, name=name, kinds=kinds, description=description, aliases=set())

    for row in rows(markdown, 12):
        if len(row) != 3:
            continue
        spoken = re.split(r"\s*/\s*", row[0])
        official = re.split(r"\s*/\s*", row[1])
        keys = [key if ":" in key else f"minecraft:{key}"
                for key in re.findall(r"\x60([a-z0-9_./:-]+)\x60", row[2])]
        if not keys or "…" in row[2] or "（" in row[2]:
            continue
        if len(keys) == 1:
            pairs = [(term, keys[0]) for term in spoken]
        elif len(keys) == len(spoken) and len(keys) == len(official):
            pairs = zip(spoken, keys)
        else:
            continue
        for term, key in pairs:
            for kind in ("block_item", "entity_type", "mob_effect", "enchantment"):
                entry = entries.get((key, kind))
                if entry and (kind == "block_item" or entry["name"] in official):
                    entry["aliases"].add(re.sub(r"（[^）]*）$", "", term).strip())

    with zipfile.ZipFile(jar) as archive:
        game = json.loads(archive.read("version.json"))["id"]
        if game != "26.3":
            raise ValueError(f"Expected Minecraft Java 26.3, got {game}")
        en = json.loads(archive.read("assets/minecraft/lang/en_us.json"))
        zh = json.loads(zh_lang.read_text(encoding="utf-8"))
        recipes = defaultdict(list)
        dynamic = []
        potion_ids = set()
        tags = defaultdict(list)
        brewing_defaults = {
            "usesPerFuel": json.loads(archive.read("data/minecraft/context_int_provider/brewing/uses_default.json")),
            "speedMultiplier": json.loads(archive.read("data/minecraft/context_float_provider/brewing/speed_default.json")),
        }
        for path in archive.namelist():
            tag = re.fullmatch(r"data/([^/]+)/tags/(block|item|fluid)/(.+)\.json", path)
            if tag:
                namespace, kind, name = tag.groups()
                tags[f"{namespace}:{name}"].append(f"{kind}_tag")
            recipe = re.fullmatch(r"data/([^/]+)/recipe/(.+)\.json", path)
            if recipe:
                namespace, name = recipe.groups()
                data = json.loads(archive.read(path))
                result = data.get("result", data.get("output"))
                target = result.get("id") if isinstance(result, dict) else result
                row = {"id": f"{namespace}:{name}", "data": data}
                if isinstance(target, str):
                    target = target if ":" in target else f"minecraft:{target}"
                    recipes[target].append(row)
                else:
                    dynamic.append(row)
                if data["type"] == "minecraft:brewing":
                    for potion in (data["input"]["potion_contents"]["potions"],
                                   result["components"]["minecraft:potion_contents"]["potion"]):
                        potion_ids.add(potion.removeprefix("minecraft:"))

    add_vanilla_names(entries, en, zh, potion_ids)

    labels = {}
    for row in rows(markdown, 14):
        if len(row) < 2:
            continue
        keys = re.findall(r"\x60#(minecraft:[a-z0-9_./*-]+)\x60", row[0])
        if len(keys) == 1 and " / " not in row[0]:
            labels[keys[0]] = row[1].replace("**", "")
    tag_aliases = {
        "minecraft:logs": ["原木", "木头"],
        "minecraft:logs_that_burn": ["可烧木头", "能烧的木头", "可燃原木"],
        "minecraft:planks": ["木板"],
        "minecraft:wool_slabs": ["羊毛台阶"],
        "minecraft:wool_stairs": ["羊毛楼梯"],
        "minecraft:pickaxes": ["镐"],
        "minecraft:copper_chests": ["铜箱"],
        "minecraft:wooden_shelves": ["木架"],
    }
    for key, kinds in tags.items():
        name = labels.get(key, key)
        entries[key, "tag"] = dict(id=key, kinds=sorted(kinds), name=name,
                                   description="注册表标签，成员以运行时数据为准。", aliases=set(tag_aliases.get(key, [])))

    for row in rows(markdown, 17):
        if len(row) == 2 and row[0].startswith(chr(96)):
            key = row[0].strip(chr(96))
            entries[key, "creative_tab"] = dict(id=key, kinds=["creative_tab"], name=row[1],
                                                description="创造模式界面分组，同一物品可出现于多个分组。", aliases=set())

    result = []
    for _, entry in sorted(entries.items()):
        names = entry.pop("aliases")
        if entry["name"] != "—" and ":" not in entry["name"]:
            names.add(entry["name"])
        entry["names"] = sorted(term for term in names if term)
        result.append(entry)
    data = {"gameVersion": game, "terms": result, "recipes": dict(sorted(recipes.items())),
            "dynamicRecipes": dynamic, "brewingDefaults": brewing_defaults}
    digest = hashlib.sha256(json.dumps(data, ensure_ascii=False, sort_keys=True).encode()).hexdigest()
    return dict(version=game + "-" + digest[:12], **data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--terms", type=Path, required=True)
    parser.add_argument("--zh-lang", type=Path, help="Override the zh_cn.json from the game profile asset index.")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    data = generate(args.jar, args.terms, args.zh_lang or chinese_language(args.jar))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"{len(data['terms'])} terminology records, {sum(map(len, data['recipes'].values()))} output-indexed recipes, "
          f"{len(data['dynamicRecipes'])} dynamic-output recipes")
