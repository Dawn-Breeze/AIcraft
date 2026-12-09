"""Build the bundled offline Wiki from the curated local Markdown and an earlier pack."""

import argparse
from collections import Counter
import gzip
import json
from pathlib import Path
import re
from urllib.parse import quote, unquote


PAGE_NAME = re.compile(r"(\d+)-.+\.md$")
HEADING = re.compile(r"#{2,6}\s+(.+?)\s*#*\s*$")
REVISION = re.compile(r"\[固定修订 (\d+)\]\(https://zh\.minecraft\.wiki/index\.php\?oldid=\1\)")
LINK = re.compile(r"\]\((?:<([^<>\n]+)>|([^()\s]+))\)")


def read_pack(path):
    if path.suffix == ".gz":
        with gzip.open(path, "rt", encoding="utf-8") as stream:
            return json.load(stream)
    return json.loads(path.read_text(encoding="utf-8"))


def sectionize(lines):
    parts = []
    title, anchor, body = "概览", "overview", []
    anchors = Counter({anchor: 1})
    fence = None
    for line in lines:
        marker = re.match(r"^\s*(`{3,}|~{3,})", line)
        if marker:
            if fence is None:
                fence = marker[1]
            elif marker[1].startswith(fence) and not line[marker.end():].strip():
                fence = None
        heading = HEADING.fullmatch(line) if fence is None else None
        if heading is None:
            body.append(line)
            continue
        parts.append((title, anchor, body))
        title = heading[1].strip()
        slug = re.sub(r"\s+", "_", re.sub(r"[*`]|</?[^>]+>", "", title))
        anchors[slug] += 1
        anchor = slug if anchors[slug] == 1 else f"{slug}_{anchors[slug]}"
        body = []
    parts.append((title, anchor, body))
    return [{"title": title, "anchor": anchor, "text": text}
            for title, anchor, body in parts if (text := "\n".join(body).strip())]


def convert(path, page_id, previous):
    lines = path.read_text(encoding="utf-8-sig").splitlines()
    if not lines or not lines[0].startswith("# "):
        raise ValueError(f"Missing title in {path}")
    title = lines[0][2:].strip()
    revision = next((match for line in lines if (match := REVISION.search(line))), None)
    if revision is None and PAGE_NAME.fullmatch(path.name):
        raise ValueError(f"Missing fixed revision in {path}")
    oldid = int(revision[1]) if revision else 0
    sections = sectionize(lines[1:])
    if not sections:
        raise ValueError(f"Missing content in {path}")
    source = f"https://zh.minecraft.wiki/w/{quote(title.replace(' ', '_'), safe=':')}" if oldid else "Minecraft Java 26.3 原版配方数据"
    return {"id": page_id, "title": title, "language": "zh", "source": source,
            "revision": oldid, "revisionUrl": f"https://zh.minecraft.wiki/index.php?oldid={oldid}" if oldid else "",
            "timestamp": previous.get("timestamp", "") if previous.get("revision") == oldid else "",
            "aliases": previous.get("aliases", []), "sections": sections}


def fragment_key(fragment):
    return re.sub(r"\s+", "_", unquote(fragment).strip()).casefold()


def rewrite_links(text, page_id, files, anchors):
    def rewrite(match):
        address = match[1] or match[2]
        local, _, fragment = address.partition("#")
        target = files.get(unquote(local)) if local else page_id
        if target is None or not (local or fragment):
            return match[0]
        suffix = anchors[target].get(fragment_key(fragment), "") if fragment else ""
        suffix = f"#{suffix}" if suffix else ""
        return f"](wiki:{target}{suffix})"
    return LINK.sub(rewrite, text)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("markdown", type=Path)
    parser.add_argument("--base", type=Path, required=True, help="Previous JSON or gzip pack, for English pages and aliases")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    previous = read_pack(args.base)
    old_pages = {page["id"]: page for page in previous["pages"]}
    files = {path.name: f"zh-{match[1]}" for path in sorted(args.markdown.glob("*.md"))
             if (match := PAGE_NAME.fullmatch(path.name))}
    if not files or len(set(files.values())) != len(files):
        raise ValueError("Missing or duplicate Wiki page IDs")
    for name, suffix in [("药水酿造", "brewing"), ("合成配方", "crafting"), ("烧炼与烹饪", "cooking")]:
        files[f"数据附录-{name}.md"] = f"zh-recipes-{suffix}"
    chinese = [convert(args.markdown / name, page_id, old_pages.get(page_id, {})) for name, page_id in files.items()]
    anchors = {}
    for page in chinese:
        page_anchors = {}
        for index, section in enumerate(page["sections"]):
            encoded = quote(section["anchor"], safe="_:-.")
            key = encoded if len(encoded) <= 200 else f"s{index}"
            page_anchors[fragment_key(section["anchor"])] = key
            page_anchors.setdefault(fragment_key(section["title"]), key)
        anchors[page["id"]] = page_anchors
    for page in chinese:
        for section in page["sections"]:
            section["text"] = rewrite_links(section["text"], page["id"], files, anchors)
    english = [page for page in previous["pages"] if page["language"] == "en"]
    pack = {"schema": 1, "gameVersion": "26.3", "edition": "java", "cutoff": "per-page",
            "license": previous["license"], "licenseUrl": previous["licenseUrl"], "attribution": previous["attribution"],
            "versionNote": "正文按页固定修订，可能提及其他版本。26.3 配方和物品组件以 knowledge.recipes 为准。",
            "modified": "Curated Chinese Markdown sectioned for offline use; English snapshot retained",
            "pages": sorted(chinese + english, key=lambda page: page["id"])}
    raw = (json.dumps(pack, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temp = args.output.with_suffix(args.output.suffix + ".tmp")
    temp.write_bytes(gzip.compress(raw, mtime=0))
    temp.replace(args.output)
    print(f"{len(chinese)} ZH (including 3 appendices), {len(english)} EN; {len(raw):,} bytes before compression")
    print(f"{args.output} ({args.output.stat().st_size:,} bytes)")


if __name__ == "__main__":
    main()
