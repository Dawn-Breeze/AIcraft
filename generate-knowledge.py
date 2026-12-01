"""Generate the bundled reference from the 26.3 archive and workspace terminology."""

import argparse
from collections import defaultdict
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


def generate(jar, terms):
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
        en = json.loads(archive.read("assets/minecraft/lang/en_us.json"))
        recipes = defaultdict(list)
        tags = defaultdict(list)
        for path in archive.namelist():
            tag = re.fullmatch(r"data/([^/]+)/tags/(block|item|fluid)/(.+)\.json", path)
            if tag:
                namespace, kind, name = tag.groups()
                tags[f"{namespace}:{name}"].append(f"{kind}_tag")
            recipe = re.fullmatch(r"data/([^/]+)/recipe/(.+)\.json", path)
            if recipe:
                namespace, name = recipe.groups()
                data = json.loads(archive.read(path))
                result = data.get("result")
                target = result.get("id") if isinstance(result, dict) else result
                if isinstance(target, str):
                    target = target if ":" in target else f"minecraft:{target}"
                    recipes[target].append({"id": f"{namespace}:{name}", "data": data})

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
    en_kind = {"block": "block", "item": "item", "entity_type": "entity",
               "mob_effect": "effect", "enchantment": "enchantment"}
    for _, entry in sorted(entries.items()):
        namespace, sep, path = entry["id"].partition(":")
        names = entry.pop("aliases")
        if entry["name"] != "—" and ":" not in entry["name"]:
            names.add(entry["name"])
        if sep:
            for kind in entry["kinds"]:
                name = en.get(f"{en_kind.get(kind, 'unavailable')}.{namespace}.{path}")
                if name:
                    names.add(name)
        entry["names"] = sorted(term for term in names if term)
        result.append(entry)
    return {"version": "26.3-" + hashlib.sha256(markdown.encode()).hexdigest()[:12],
            "terms": result, "recipes": dict(sorted(recipes.items()))}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--terms", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    data = generate(args.jar, args.terms)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    print(f"{len(data['terms'])} terminology records, {sum(map(len, data['recipes'].values()))} indexed recipes")
