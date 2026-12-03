"""Build an offline Java 26.3 Wiki pack from two MediaWiki sites (requires lxml)."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

from lxml import html


VERSION = "26.3"
# The last UTC day before the first 26.4 snapshot, after the 26.3 release.
CUTOFF = "2026-09-21T23:59:59Z"
HOSTS = {"en": "minecraft.wiki", "zh": "zh.minecraft.wiki"}
HEADINGS = {"h2", "h3", "h4", "h5", "h6"}
BLOCKS = {"p", "ul", "ol", "dl", "table", "pre", "blockquote"}
SKIP_SECTION = re.compile(
    r"^(gallery|history|trivia|issues|references|external links|see also|navigation|sounds|videos|"
    r"data values|achievements|bedrock edition|legacy console edition|upcoming|"
    r"画廊|图库|历史|你知道吗|漏洞|参考|注释|外部链接|参见|导航|音效|数据值|成就|基岩版|即将推出)(\b|$)",
    re.I)
SKIP_CLASS = re.compile(
    r"(?:^|\s)(?:navbox(?:-[^\s]+)?|infobox(?:-[^\s]+)?|toc|mw-editsection|"
    r"references|reference|ambox(?:-[^\s]+)?|hatnote|sistersitebox|noprint|"
    r"edition-bedrock|bedrock-edition|upcoming|nowraplinks)(?:\s|$)", re.I)


class Wiki:
    def __init__(self, lang):
        self.host = HOSTS[lang]
        self.lang = lang

    def api(self, **params):
        query = urlencode(dict(format="json", formatversion=2, maxlag=5, **params))
        request = Request(f"https://{self.host}/api.php?{query}",
                          headers={"User-Agent": "AICraft-Knowledge/1.2"})
        for attempt in range(3):
            try:
                with urlopen(request, timeout=18) as answer:
                    result = json.load(answer)
                time.sleep(0.2)
                error = result.get("error")
                if error is None or error.get("code") != "maxlag":
                    return result
                delay = 5
            except HTTPError as error:
                if error.code not in (429, 500, 502, 503, 504) or attempt == 2:
                    raise
                value = error.headers.get("Retry-After", "")
                delay = max(5, int(value)) if value.isdecimal() else 5
            except (URLError, TimeoutError):
                if attempt == 2:
                    raise
                delay = 3
            if attempt == 2:
                raise RuntimeError("MediaWiki maxlag")
            time.sleep(delay + attempt * 2)

    def titles(self, names):
        metadata = {}
        for start in range(0, len(names), 40):
            batch = names[start:start + 40]
            props = "revisions|langlinks" if self.lang == "en" else "revisions"
            extras = {"lllang": "zh", "lllimit": 50} if self.lang == "en" else {}
            q = self.api(action="query", titles="|".join(batch), prop=props,
                         rvprop="ids|timestamp", redirects=1, **extras)["query"]
            by_title = {page["title"]: page for page in q["pages"]}
            mapped = {item["from"]: item["to"] for group in ("normalized", "redirects")
                      for item in q.get(group, [])}
            for name in batch:
                title = name
                for _ in range(10):
                    if title not in mapped:
                        break
                    title = mapped[title]
                metadata[name] = by_title.get(title, {})
        return metadata

    def revision(self, page):
        latest = page.get("revisions", [])
        if latest and latest[0]["timestamp"] <= CUTOFF:
            return latest[0]
        if not latest:
            return None
        pages = self.api(action="query", pageids=page["pageid"], prop="revisions", rvprop="ids|timestamp",
                         rvstart=CUTOFF, rvlimit=1)["query"]["pages"]
        revisions = pages[0].get("revisions", [])
        return revisions[0] if revisions else None


def clean_text(node):
    return re.sub(r"\s+", " ", node.text_content()).strip()


def extract_sections(markup):
    tree = html.fromstring(markup)
    for node in reversed(list(tree.iterdescendants())):
        if (not isinstance(node.tag, str) or node.tag in {"script", "style", "figure", "audio", "video"}
                or SKIP_CLASS.search(node.get("class", "")) or "display:none" in node.get("style", "").replace(" ", "")):
            if node.getparent() is not None:
                node.drop_tree() if hasattr(node, "drop_tree") else node.getparent().remove(node)
    sections = []
    headings = []
    blocks = []
    ignored_level = None

    def flush():
        if blocks:
            labels = [name for _, name, _ in headings]
            sections.append({"title": " › ".join(labels) or "概览",
                             "anchor": headings[-1][2] if headings else "",
                             "text": "\n\n".join(blocks)})
            blocks.clear()

    def visit(node):
        nonlocal ignored_level
        if node.tag in HEADINGS:
            flush()
            level = int(node.tag[1])
            while headings and headings[-1][0] >= level:
                headings.pop()
            if ignored_level is not None and level > ignored_level:
                return
            title = clean_text(node)
            ignored_level = level if SKIP_SECTION.match(title) else None
            if ignored_level is None:
                ids = node.xpath(".//*[@id]/@id")
                headings.append((level, title, node.get("id") or next(iter(ids), "")))
        elif node.tag in BLOCKS:
            if ignored_level is not None:
                return
            if node.tag == "table":
                lines = []
                for row in node.xpath("./tr|./thead/tr|./tbody/tr"):
                    cells = [clean_text(cell) for cell in row.xpath("./th|./td")]
                    if sum(bool(cell) for cell in cells) >= 2:
                        lines.append(" | ".join(cells))
                if lines:
                    blocks.append("\n".join(lines))
            elif node.tag in {"ul", "ol", "dl"}:
                lines = [clean_text(child) for child in node if isinstance(child.tag, str)]
                if any(lines):
                    blocks.append("\n".join("- " + line for line in lines if line))
            else:
                value = clean_text(node)
                if value:
                    blocks.append(value)
        else:
            for child in node:
                visit(child)

    visit(tree)
    flush()
    return sections


def load_pages(wiki, topics, metadata, cache):
    pages = {}
    unavailable = []
    for index, (requested, aliases) in enumerate(topics.items(), 1):
        page = metadata.get(requested, {})
        title = page.get("title", requested)
        pageid = page.get("pageid")
        if not pageid or (page.get("ns") != 0 and not title.startswith(("Tutorial:", "教程:"))):
            unavailable.append(requested)
            continue
        if pageid in pages:
            pages[pageid]["aliases"] = sorted(set(pages[pageid]["aliases"] + aliases))
            continue
        cache_file = cache / f"{wiki.lang}-{pageid}.json"
        try:
            record = None
            if cache_file.is_file():
                cached = json.loads(cache_file.read_text(encoding="utf-8"))
                if cached.get("timestamp", "9999") <= CUTOFF:
                    record = cached
            if record is None:
                revision = wiki.revision(page)
                if revision is None:
                    unavailable.append(requested)
                    continue
                revid = revision["revid"]
                parsed = wiki.api(action="parse", oldid=revid, prop="text|revid", disableeditsection=1)
                if "error" in parsed:
                    unavailable.append(requested)
                    continue
                parsed = parsed["parse"]
                if parsed.get("revid") != revid:
                    unavailable.append(requested)
                    continue
                sections = extract_sections(parsed["text"])
                if not sections:
                    unavailable.append(requested)
                    continue
                source = f"https://{wiki.host}/w/{quote(title.replace(' ', '_'), safe=':')}"
                record = {"id": f"{wiki.lang}-{pageid}", "language": wiki.lang, "title": title,
                          "source": source, "revisionUrl": f"https://{wiki.host}/index.php?oldid={revid}",
                          "revision": revid, "timestamp": revision["timestamp"], "sections": sections}
                temp = cache_file.with_suffix(".tmp")
                temp.write_text(json.dumps(record, ensure_ascii=False), encoding="utf-8")
                temp.replace(cache_file)
            pages[pageid] = dict(record, aliases=sorted(set(aliases + [requested])))
        except (HTTPError, URLError, TimeoutError, RuntimeError) as error:
            print(f"[{wiki.lang}] {title}: {error}", flush=True)
            unavailable.append(requested)
        if index % 10 == 0:
            print(f"[{wiki.lang}] {index}/{len(topics)}, {len(pages)} pages cached", flush=True)
    return list(pages.values()), unavailable


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pages", type=Path, default=Path(__file__).with_name("wiki-pages-26.3.tsv"))
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--cache", type=Path, default=Path(__file__).parent / "build" / f"wiki-cache-{CUTOFF[:10]}")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    topics = {}
    for line in args.pages.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        title, *columns = line.split("\t")
        topics[title] = columns[0].split() + [phrase.strip() for phrase in columns[1:] if phrase.strip()] if columns else []
    en, zh = Wiki("en"), Wiki("zh")
    en_meta = en.titles(list(topics))
    zh_topics = {}
    for requested, page in en_meta.items():
        for link in page.get("langlinks", []):
            title = link.get("title", link.get("*"))
            if title:
                zh_topics.setdefault(title, []).extend([requested, *topics[requested]])
    print(f"Selected {len(topics)} English and {len(zh_topics)} linked Chinese titles", flush=True)

    def load_chinese():
        return load_pages(zh, zh_topics, zh.titles(list(zh_topics)), args.cache)

    with ThreadPoolExecutor(max_workers=2) as pool:
        english = pool.submit(load_pages, en, topics, en_meta, args.cache)
        chinese = pool.submit(load_chinese)
        en_pages, en_missing = english.result()
        zh_pages, zh_missing = chinese.result()
    pages = sorted(en_pages + zh_pages, key=lambda page: page["id"])
    if not pages:
        raise SystemExit("No Wiki pages were imported")
    pack = {"schema": 1, "gameVersion": VERSION, "edition": "java", "cutoff": CUTOFF,
            "createdAt": datetime.now(timezone.utc).isoformat(), "modified": "HTML cleaned and sectioned",
            "license": "CC BY-NC-SA 3.0", "licenseUrl": "https://creativecommons.org/licenses/by-nc-sa/3.0/",
            "attribution": "Minecraft Wiki contributors; use the revision URL for article history and authors",
            "unavailable": {"en": en_missing, "zh": zh_missing}, "pages": pages}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temp = args.output.with_suffix(".tmp")
    temp.write_text(json.dumps(pack, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    temp.replace(args.output)
    print(f"{len(en_pages)} EN, {len(zh_pages)} ZH, {sum(len(p['sections']) for p in pages)} sections")
    print(f"{args.output} ({args.output.stat().st_size:,} bytes)")
    print(f"Unavailable: {json.dumps(pack['unavailable'], ensure_ascii=False)}")


if __name__ == "__main__":
    main()
