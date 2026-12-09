"""Export rendered Chinese Minecraft Wiki articles as Markdown (requires markdownify and lxml).

With --images the referenced illustrations are downloaded next to the articles into ``images/`` and
the Markdown links to those local files. Sprites and icons keep their rendered size (they are tiny),
while real illustrations (thumbnails of at least --image-threshold pixels) are upgraded to
--image-width pixels so that text in screenshots stays readable.
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import gzip
import http.client
import json
from html import unescape
from pathlib import Path
import re
from threading import Lock
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote, unquote, urlencode, urljoin
from urllib.request import Request, urlopen
from uuid import uuid4

from bs4 import BeautifulSoup
from markdownify import MarkdownConverter


SITE = "https://zh.minecraft.wiki"
USER_AGENT = "AICraft-Knowledge/1.2"
ROOT = Path(__file__).resolve().parent
DEFAULT_PACK = ROOT / "src/main/resources/aicraft/aicraft-wiki-26.3.json.gz"
PRIORITY = ("酿造台", "药水酿造", "药水", "交易", "村民", "锻造", "锻造台", "合成", "工作台", "烧炼", "熔炉")
RETRY_CODES = {429, 500, 502, 503, 504}
REQUEST_LOCK = Lock()
last_request = 0.0

# Image download state (only used with --images).
IMAGE_VERSION = 3
IMAGE_LOCK = Lock()
IMAGE_INDEX = {}     # local file name -> source URL
IMAGE_TARGETS = {}   # source URL -> local file name
IMAGE_PENDING = set()
IMAGE_FAILURES = []
IMAGE_GAP = 0.08
image_last = 0.0
IMAGE_POOL = None
IMAGE_DIR = None
IMAGE_WIDTH = 640
IMAGE_THRESHOLD = 150
IMAGE_MIN_WIDTH = 120
IMAGES_SCHEDULED = 0
IMAGES_SKIPPED = 0


def api(**fields):
    global last_request
    query = urlencode({"format": "json", "formatversion": 2, "maxlag": 5, **fields})
    request = Request(f"{SITE}/api.php?{query}",
                      headers={"User-Agent": USER_AGENT, "Accept-Encoding": "gzip"})
    for attempt in range(5):
        try:
            with REQUEST_LOCK:
                time.sleep(max(0, last_request + 0.65 - time.monotonic()))
                last_request = time.monotonic()
            with urlopen(request, timeout=40) as response:
                payload = response.read()
                if response.headers.get("Content-Encoding") == "gzip":
                    payload = gzip.decompress(payload)
            result = json.loads(payload)
            error = result.get("error")
            if not error:
                return result
            if error["code"] not in {"maxlag", "ratelimited"}:
                raise ValueError(f'{error["code"]}: {error["info"]}')
            delay = 5
        except HTTPError as error:
            if error.code not in RETRY_CODES or attempt == 4:
                raise
            retry_after = error.headers.get("Retry-After", "")
            delay = max(5, int(retry_after)) if retry_after.isdecimal() else 5
            with REQUEST_LOCK:
                last_request = max(last_request, time.monotonic() + delay)
        except (URLError, TimeoutError, ConnectionError, OSError, http.client.HTTPException):
            # The wiki drops connections now and then (RemoteDisconnected, resets, stalled reads).
            if attempt == 4:
                raise
            delay = 3
        if attempt < 4:
            time.sleep(delay * (attempt + 1))
    raise RuntimeError("MediaWiki remained busy")


def safe_name(name):
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f()\[\]]', "_", name)
    name = re.sub(r"\s+", "_", name).strip(" ._")
    if not name:
        return "image"
    if len(name) > 100:
        stem, dot, suffix = name.rpartition(".")
        if dot and stem and len(suffix) <= 10:
            name = stem[: 100 - len(suffix) - 1] + "." + suffix
        else:
            name = name[:100]
    return name


def image_file_name(src):
    path = urljoin(SITE + "/", src).split("?", 1)[0]
    return re.sub(r"^\d+px-", "", unquote(path.rsplit("/", 1)[-1]))


def image_urls(src):
    """Return (target, fallback) for an illustration, or (None, None) for UI icons and sprites."""
    base = urljoin(SITE + "/", src)
    path = base.split("?", 1)[0]
    match = re.search(r"/images/thumb/.+/(\d+)px-([^/]+)$", path)
    if match:
        width = int(match.group(1))
        if width < IMAGE_MIN_WIDTH:
            return None, None
        if width >= IMAGE_THRESHOLD:
            upgraded = re.sub(r"/(\d+)px-([^/]+)$", f"/{IMAGE_WIDTH}px-\\2", path)
            return upgraded, base
        return base, None
    name = image_file_name(src)
    if "Sprite" in name or "Invicon" in name:
        return None, None
    return base, None


def schedule_image(src):
    """Queue a download for one image and return the local file name used in Markdown."""
    global IMAGES_SCHEDULED, IMAGES_SKIPPED
    if IMAGE_POOL is None or not src or src.startswith("data:"):
        return None
    target, fallback = image_urls(src)
    if not target:
        with IMAGE_LOCK:
            IMAGES_SKIPPED += 1
        return None
    name = safe_name(image_file_name(src))
    with IMAGE_LOCK:
        known = IMAGE_TARGETS.get(target)
        if known:
            if (IMAGE_DIR / known).is_file():
                return known
            if target in IMAGE_PENDING:
                return known
            name = known
        else:
            if name in IMAGE_INDEX:
                # Same media name at another rendered size: reuse the existing file.
                return name
            if (IMAGE_DIR / name).is_file():
                IMAGE_INDEX[name] = target
                IMAGE_TARGETS[target] = name
                return name
            IMAGE_INDEX[name] = target
            IMAGE_TARGETS[target] = name
        IMAGE_PENDING.add(target)
        IMAGES_SCHEDULED += 1
    IMAGE_POOL.submit(image_task, target, fallback, IMAGE_DIR / name)
    return name


def image_task(target, fallback, path):
    try:
        try:
            download_image(target, path)
            return
        except Exception as error:  # noqa: BLE001 - retried once with the lower resolution
            if fallback and fallback != target:
                try:
                    download_image(fallback, path)
                    return
                except Exception:  # noqa: BLE001
                    pass
            with IMAGE_LOCK:
                IMAGE_FAILURES.append({"url": target, "file": path.name, "error": str(error)})
    finally:
        with IMAGE_LOCK:
            IMAGE_PENDING.discard(target)


def download_image(url, path):
    global image_last
    if path.is_file() and path.stat().st_size > 64:
        return  # already downloaded by an earlier run
    for attempt in range(4):
        try:
            with IMAGE_LOCK:
                wait = image_last + IMAGE_GAP - time.monotonic()
            if wait > 0:
                time.sleep(wait)
            with IMAGE_LOCK:
                image_last = time.monotonic()
            request = Request(url, headers={"User-Agent": USER_AGENT})
            with urlopen(request, timeout=60) as response:
                payload = response.read()
            if not payload:
                raise ValueError("empty image body")
            if path.exists() and path.stat().st_size == len(payload):
                return
            temp = path.with_name(f".{uuid4().hex}.tmp")
            try:
                temp.write_bytes(payload)
                temp.replace(path)
            finally:
                temp.unlink(missing_ok=True)
            return
        except HTTPError as error:
            if attempt == 3 or error.code in (400, 404):
                raise
            time.sleep(1.5 * (attempt + 1))
        except (URLError, TimeoutError):
            if attempt == 3:
                raise
            time.sleep(1.5 * (attempt + 1))
    raise RuntimeError(f"could not download {url}")


class ArticleMarkdown(MarkdownConverter):
    def __init__(self, images, **options):
        super().__init__(**options)
        self.images = images

    def convert_table(self, element, text, parent_tags):
        # Markdown pipe tables cannot represent spanning headers or nested tables.
        if (element.find(["table", "caption"])
                or element.find(["th", "td"], attrs={"rowspan": True})
                or element.find(["th", "td"], attrs={"colspan": True})):
            return f"\n\n{element}\n\n"
        return super().convert_table(element, text, parent_tags)

    def convert_img(self, element, text, parent_tags):
        src = element.attrs.get("src") or element.attrs.get("data-src") or ""
        alt = element.attrs.get("alt") or ""
        if not alt:
            tooltip = element.find_parent(attrs={"title": True})
            if tooltip:
                alt = str(tooltip.get("title") or "").removeprefix("文件:").removeprefix("File:")
        if not src or src.startswith("data:"):
            return " ".join(alt.split())
        index = len(self.images)
        self.images.append((src, " ".join(alt.split())))
        return f"@@AICRAFTIMG{index}@@"


def markdown(markup):
    soup = BeautifulSoup(markup, "lxml")
    for tag in soup.select("script, style, link, iframe, audio, video, .mw-editsection, #toc, .toc, .navbox, "
                           ".printfooter, .searchaux, .mw-empty-elt, [style*='display:none'], "
                           "[style*='display: none']"):
        tag.decompose()
    # Icons, sprites and inventory images only carry a tooltip; keep the text, not the binary.
    for tag in soup.select("img"):
        src = tag.get("src") or tag.get("data-src") or ""
        if image_urls(src)[0] is not None:
            continue
        label = tag.get("alt") or tag.get("title") or ""
        anchor = tag.find_parent("a")
        if anchor is not None and not anchor.get_text(strip=True):
            anchor.decompose()
            continue
        tag.replace_with(" ".join(label.split()))
    for tag in soup.select("a[href]"):
        href = tag["href"]
        target = urljoin(SITE + "/", href)
        if target.startswith(("https://", "http://")):
            tag["href"] = target
        elif not href.startswith("#"):
            del tag["href"]
    images = []
    body = ArticleMarkdown(images, heading_style="ATX", bullets="-", escape_asterisks=False,
                           escape_underscores=False).convert_soup(soup).strip()
    body = re.sub(r"(?m)^\[\]\([^)\n]*\)\s*$\n?", "", body)
    return body, images


def main_titles():
    cursor = {}
    while True:
        result = api(action="query", list="allpages", apnamespace=0,
                     apfilterredir="nonredirects", aplimit=500, **cursor)
        yield from (page["title"] for page in result["query"]["allpages"])
        cursor = result.get("continue")
        if not cursor:
            return


def put(path, content):
    # Multiple input titles can redirect to the same article.
    temp = path.with_name(f".{uuid4().hex}.tmp")
    try:
        temp.write_text(content, encoding="utf-8")
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def fetch(title, output, rights, previous, refresh):
    if title in previous and not refresh:
        row = previous[title]
        fresh = (output / row["file"]).is_file()
        if IMAGE_POOL is None:
            if fresh:
                return row
        elif fresh and row.get("images") and row.get("imageVersion", 0) >= IMAGE_VERSION:
            return row
    page = api(action="parse", page=title, redirects=1, prop="text|revid",
               variant="zh-cn", disableeditsection=1, disabletoc=1)["parse"]
    page_id, rev = page["pageid"], page["revid"]
    name = page["title"]
    filename = f'{page_id}-{re.sub(r"""[\\/:*?"<>|\x00-\x1f]""", "_", name)[:85].rstrip(" .")}.md'
    title_url = quote(name.replace(" ", "_"), safe="/:")
    history = f"{SITE}/index.php?title={title_url}&action=history"
    source = f"{SITE}/index.php?oldid={rev}"
    body, images = markdown(page["text"])
    if not body:
        raise ValueError("No article body after rendering")
    links = {}
    for index, (src, alt) in enumerate(images):
        local = schedule_image(src)
        links[f"@@AICRAFTIMG{index}@@"] = f"![{alt}](images/{local})" if local else alt
    for marker, replacement in links.items():
        body = body.replace(marker, replacement)
    images_exported = IMAGE_POOL is not None
    suffix = "图片已下载到 `images/` 子目录。" if images_exported else "图片仅保留可用文字标签。"
    put(output / filename, f'# {name}\n\n> 来源与贡献者：'
        f'[固定修订 {rev}]({source}) · [编辑历史]({history}) · '
        f'[{rights["text"]}]({rights["url"]})。已转换为 Markdown，{suffix}\n\n{body}\n')
    return {"requested": title, "title": name, "pageId": page_id, "revision": rev, "url": source,
            "file": filename, "images": images_exported, "imageVersion": IMAGE_VERSION if images_exported else 0,
            "imageCount": len(images), "fetchedAt": datetime.now(timezone.utc).isoformat()}


LINK_PATTERN = re.compile(r'\]\((https://zh\.minecraft\.wiki/w/[^)\s]+)(?:\s+"[^"]*")?\)')
FILE_IMAGE_PATTERN = re.compile(r'\[(!\[[^\]]*\]\(images/[^)]+\))\]\(https://zh\.minecraft\.wiki/w/File:[^)]*\)')
KEPT_NAMESPACES = {"Special", "Category", "Talk", "User", "User talk", "Template", "Template talk", "Help",
                   "Portal", "Module", "MediaWiki", "Draft", "Gadget", "TimedText", "Widget", "File"}


def anchor_text(fragment):
    """Keep link fragments usable inside angle-bracket link targets."""
    text = unquote(fragment)
    return text.replace("<", "%3C").replace(">", "%3E").replace(" ", "%20")


def link_target(match):
    raw = unquote(match.group(1).split("?", 1)[0])
    prefix = "https://zh.minecraft.wiki/w/"
    return raw[len(prefix):] if raw.startswith(prefix) else raw


def article_title(target):
    """Return the article title for a wiki URL destination, or None when it is not an article link."""
    if target.startswith("File:"):
        return None
    namespace = target.split(":", 1)[0] if ":" in target.split("/", 1)[0] else ""
    if namespace in KEPT_NAMESPACES:
        return None
    return target.partition("#")[0].replace("_", " ").strip() or None


def resolve_titles(titles):
    """Resolve redirects (and title normalization) through the MediaWiki query API."""
    todo = sorted({title for title in titles if title})
    resolved = {}

    def work(chunk):
        part = {}
        try:
            query = api(action="query", titles="|".join(chunk), redirects=1)["query"]
            for row in query.get("normalized", []):
                part[row["from"]] = row["to"]
            for row in query.get("redirects", []):
                part[row["from"]] = row["to"]
        except Exception as error:  # noqa: BLE001 - a failed batch leaves those links as web links
            print(f"  resolve batch failed ({len(chunk)} titles): {type(error).__name__}: {error}", flush=True)
        return part

    chunks = [todo[start:start + 50] for start in range(0, len(todo), 50)]
    print(f"resolving {len(todo)} unknown titles in {len(chunks)} batches", flush=True)
    with ThreadPoolExecutor(max_workers=4) as pool:
        for index, part in enumerate(pool.map(work, chunks), 1):
            resolved.update(part)
            if index % 10 == 0 or index == len(chunks):
                print(f"  resolved {index}/{len(chunks)} batches", flush=True)
    return resolved


def manifest_mapping(out):
    """Title (normalized) -> local file name, built from the manifest."""
    mapping = {}
    for line in (out / "manifest.jsonl").read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        for key in {row["requested"], row["title"]}:
            mapping[key.replace("_", " ").strip()] = row["file"]
    return mapping


def relink(out):
    """Point in-article wiki links at the exported local files instead of the website."""
    manifest = out / "manifest.jsonl"
    mapping = manifest_mapping(out)
    images_dir = out / "images"
    files = sorted(out.glob("*.md"))

    # First find link targets that are not exported under their own title (redirects, variants).
    unknown = set()
    for index, path in enumerate(files, 1):
        for match in LINK_PATTERN.finditer(path.read_text(encoding="utf-8")):
            title = article_title(link_target(match))
            if title and title not in mapping:
                unknown.add(title)
        if index % 1000 == 0:
            print(f"  scanned {index}/{len(files)} articles, {len(unknown)} unknown titles", flush=True)
    redirect_anchors = {}
    for source, destination in resolve_titles(unknown).items():
        anchor = destination.partition("#")[2]
        destination = destination.partition("#")[0].replace("_", " ").strip()
        file = mapping.get(destination)
        if file:
            mapping[source] = file
            if anchor:
                redirect_anchors[source] = anchor

    stats = {"rewritten": 0, "file_links": 0, "unresolved": 0, "same_page": 0, "files": 0, "samples": []}
    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")

        def replace(match, path=path):
            target = link_target(match)
            if target.startswith("File:"):
                name = safe_name(target[5:].replace("_", " "))
                local = images_dir / name
                if local.is_file():
                    stats["file_links"] += 1
                    return f"](<images/{local.name}>)"
                stats["unresolved"] += 1
                return match.group(0)
            title = article_title(target)
            if title is None:
                stats["unresolved"] += 1
                return match.group(0)
            file = mapping.get(title)
            if file is None:
                stats["unresolved"] += 1
                if len(stats["samples"]) < 20:
                    stats["samples"].append(title)
                return match.group(0)
            fragment = target.partition("#")[2]
            anchor = f"#{anchor_text(fragment)}" if fragment else ""
            if not anchor and title in redirect_anchors:
                anchor = f"#{anchor_text(redirect_anchors[title])}"
            if file == path.name:
                stats["same_page"] += 1
                return f"]({anchor})" if anchor else match.group(0)
            stats["rewritten"] += 1
            return f"](<{file}{anchor}>)"

        updated = FILE_IMAGE_PATTERN.sub(r"\1", text)
        updated = LINK_PATTERN.sub(replace, updated)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  relinked {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


LOCAL_IMAGE_PATTERN = re.compile(r'!\[([^\]]*)\]\(images/([^)]+)\)')

HTML_IMG_PATTERN = re.compile(r'(<img\b[^>]*?\bsrc=")([^"]+)(")')
HTML_A_PATTERN = re.compile(r'(<a\b[^>]*?\bhref=")([^"]+)(")')


def html_article_target(href):
    """Return the article title of an absolute wiki URL inside raw HTML, or None."""
    href = unescape(href).split("?", 1)[0].split("#", 1)[0]
    prefix = SITE + "/w/"
    if not href.startswith(prefix):
        return None
    return article_title(unquote(href[len(prefix):]))


def html_links(out):
    """Rewrite article links that remain inside raw HTML tables to their local files."""
    mapping = manifest_mapping(out)
    files = sorted(out.glob("*.md"))
    unknown = set()
    for path in files:
        for match in HTML_A_PATTERN.finditer(path.read_text(encoding="utf-8", errors="ignore")):
            title = html_article_target(match.group(2))
            if title and title not in mapping:
                unknown.add(title)
    print(f"html: {len(unknown)} unknown link titles", flush=True)
    redirect_anchors = {}
    for source, destination in resolve_titles(unknown).items():
        anchor = destination.partition("#")[2]
        destination = destination.partition("#")[0].replace("_", " ").strip()
        file = mapping.get(destination)
        if file:
            mapping[source] = file
            if anchor:
                redirect_anchors[source] = anchor
    stats = {"files": 0, "links_rewritten": 0, "links_unresolved": 0}
    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")

        def link(match):
            title = html_article_target(match.group(2))
            if title is None:
                return match.group(0)
            file = mapping.get(title)
            if file is None:
                stats["links_unresolved"] += 1
                return match.group(0)
            fragment = match.group(2).partition("#")[2]
            anchor = f"#{fragment}" if fragment else ""
            if not anchor and title in redirect_anchors:
                anchor = f"#{redirect_anchors[title]}"
            stats["links_rewritten"] += 1
            return f"{match.group(1)}{file}{anchor}{match.group(3)}"

        updated = HTML_A_PATTERN.sub(link, text)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  html links {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


LOCAL_ANCHOR_PATTERN = re.compile(r'\]\(<([^<>\n]+\.md)(#[^\n]*?)>\)')


def fix_anchors(out):
    """Percent-encode angle brackets inside local anchors so ``<...>`` link targets stay valid."""
    stats = {"files": 0, "clean": 0, "fixed": 0}
    files = sorted(out.glob("*.md"))

    def replace(match):
        fragment = match.group(2) or ""
        clean = f"#{anchor_text(fragment[1:])}" if fragment else ""
        if clean == fragment:
            stats["clean"] += 1
            return match.group(0)
        stats["fixed"] += 1
        return f"](<{match.group(1)}{clean}>)"

    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")
        updated = LOCAL_ANCHOR_PATTERN.sub(replace, text)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  anchors {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


ANGLE_LINK_PATTERN = re.compile(r'\]\(<([^<>\n]+?\.md(?:#[^<>\n]*)?)>\)')


def plain_links(out):
    """Use plain relative targets for local links that need no angle brackets."""
    stats = {"files": 0, "plain": 0, "kept": 0}
    files = sorted(out.glob("*.md"))

    def replace(match):
        target = match.group(1)
        if any(ch in target for ch in " ()\t"):
            stats["kept"] += 1
            return match.group(0)
        stats["plain"] += 1
        return f"]({target})"

    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")
        updated = ANGLE_LINK_PATTERN.sub(replace, text)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  plain {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


HTML_IMG_TAG = re.compile(r"<img\b[^>]*>", re.S)
HTML_SRC_ATTR = re.compile(r'src="([^"]+)"')


def relative_html(out):
    """Keep raw-HTML images relative: point local ones at images/, drop the rest."""
    images_dir = out / "images"
    files = sorted(out.glob("*.md"))
    stats = {"tags": 0, "localized": 0, "removed": 0, "files": 0}
    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")

        def replace(match):
            tag = match.group(0)
            stats["tags"] += 1
            attr = HTML_SRC_ATTR.search(tag)
            if attr is None:
                return tag
            src = unescape(attr.group(1))
            if "/images/" not in src:
                return tag
            name = safe_name(image_file_name(src))
            if (images_dir / name).is_file():
                stats["localized"] += 1
                return HTML_SRC_ATTR.sub(f'src="images/{name}"', tag, count=1)
            stats["removed"] += 1
            return ""

        updated = HTML_IMG_TAG.sub(replace, text)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  relative html {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


def fix_html(out):
    """Localize images and article links that remain inside raw HTML tables."""
    mapping = manifest_mapping(out)
    images_dir = out / "images"
    images_dir.mkdir(parents=True, exist_ok=True)
    files = sorted(out.glob("*.md"))
    sources = {}
    unknown = set()
    for path in files:
        text = path.read_text(encoding="utf-8", errors="ignore")
        for match in HTML_IMG_PATTERN.finditer(text):
            src = match.group(2)
            if "/images/" in src:
                sources[safe_name(image_file_name(src))] = src
        for match in HTML_A_PATTERN.finditer(text):
            title = html_article_target(match.group(2))
            if title and title not in mapping:
                unknown.add(title)
    print(f"html: {len(sources)} images, {len(unknown)} unknown link titles", flush=True)
    for source, destination in resolve_titles(unknown).items():
        destination = destination.partition("#")[0].replace("_", " ").strip()
        file = mapping.get(destination)
        if file:
            mapping[source] = file

    def download(item):
        name, src = item
        path = images_dir / name
        if path.is_file() and path.stat().st_size > 64:
            return name, True
        url = urljoin(SITE + "/", unescape(src))
        try:
            download_image(url, path)
            return name, path.is_file() and path.stat().st_size > 64
        except Exception:  # noqa: BLE001 - a decorative table icon may fail
            return name, False

    downloaded = failed = 0
    with ThreadPoolExecutor(max_workers=6) as pool:
        for _, ok in pool.map(download, sources.items()):
            if ok:
                downloaded += 1
            else:
                failed += 1
    print(f"html images downloaded={downloaded} failed={failed}", flush=True)

    stats = {"files": 0, "images_rewritten": 0, "links_rewritten": 0, "links_unresolved": 0}
    for index, path in enumerate(files, 1):
        text = path.read_text(encoding="utf-8")

        def image(match):
            name = safe_name(image_file_name(match.group(2)))
            if not (images_dir / name).is_file():
                return match.group(0)
            stats["images_rewritten"] += 1
            return f"{match.group(1)}images/{name}{match.group(3)}"

        def link(match):
            title = html_article_target(match.group(2))
            if title is None:
                return match.group(0)
            file = mapping.get(title)
            if file is None:
                stats["links_unresolved"] += 1
                return match.group(0)
            fragment = match.group(2).partition("#")[2]
            anchor = f"#{fragment}" if fragment else ""
            stats["links_rewritten"] += 1
            return f"{match.group(1)}{file}{anchor}{match.group(3)}"

        updated = HTML_IMG_PATTERN.sub(image, text)
        updated = HTML_A_PATTERN.sub(link, updated)
        if updated != text:
            put(path, updated)
            stats["files"] += 1
        if index % 1000 == 0:
            print(f"  html fixed {index}/{len(files)}", flush=True)
    print(json.dumps(stats, ensure_ascii=False), flush=True)
    return 0


def repair_images(out):
    """Download images that referenced articles still miss, then fall back to alt text for failures."""
    global IMAGE_POOL, IMAGE_DIR
    IMAGE_DIR = out / "images"
    IMAGE_DIR.mkdir(parents=True, exist_ok=True)
    if IMAGE_POOL is None:
        IMAGE_POOL = ThreadPoolExecutor(max_workers=4)
    files = sorted(out.glob("*.md"))
    missing = {}
    for path in files:
        text = path.read_text(encoding="utf-8")
        title = text.split("\n", 1)[0].removeprefix("# ").strip()
        for alt, name in LOCAL_IMAGE_PATTERN.findall(text):
            if not (IMAGE_DIR / name).is_file():
                missing[name] = title
    print(f"{len(missing)} missing images in {len({t for _, t in missing.items() if t})} articles", flush=True)
    titles = sorted({title for title in missing.values() if title})
    queued = 0
    for index, title in enumerate(titles, 1):
        try:
            page = api(action="parse", page=title, redirects=1, prop="text", variant="zh-cn")["parse"]
            _, images = markdown(page["text"])
            for src, _alt in images:
                name = safe_name(image_file_name(src))
                if name not in missing or (IMAGE_DIR / name).is_file():
                    continue
                target, fallback = image_urls(src)
                if not target:
                    continue
                IMAGE_POOL.submit(image_task, target, fallback, IMAGE_DIR / name)
                queued += 1
        except Exception as error:  # noqa: BLE001 - keep repairing the rest
            print(f"  {title}: {type(error).__name__}: {error}", flush=True)
        if index % 10 == 0 or index == len(titles):
            print(f"  {index}/{len(titles)} articles, {queued} images queued", flush=True)
    IMAGE_POOL.shutdown(wait=True)
    IMAGE_POOL = None
    replaced = 0
    for path in files:
        text = path.read_text(encoding="utf-8")

        def replace(match):
            nonlocal replaced
            if (IMAGE_DIR / match.group(2)).is_file():
                return match.group(0)
            replaced += 1
            return match.group(1)

        updated = LOCAL_IMAGE_PATTERN.sub(replace, text)
        if updated != text:
            put(path, updated)
    still = sum(1 for path in files for _alt, name in LOCAL_IMAGE_PATTERN.findall(path.read_text(encoding="utf-8"))
                if not (IMAGE_DIR / name).is_file())
    print(json.dumps({"queued": queued, "replaced_with_alt": replaced, "missing_after": still,
                      "image_failures": len(IMAGE_FAILURES)}, ensure_ascii=False), flush=True)
    return 0


def finalize(out):
    """Rebuild INDEX.md and failures.json from the manifest (useful after an interrupted run)."""
    rows = {}
    manifest = out / "manifest.jsonl"
    for line in manifest.read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        rows[row["requested"]] = row
    docs = {row["file"]: row for row in rows.values()}
    missing = [row["title"] for row in docs.values() if not (out / row["file"]).is_file()]
    items = [f'- [{row["title"]}]({row["file"]})' for row in sorted(docs.values(), key=lambda row: row["title"])]
    images = list((out / "images").glob("*")) if (out / "images").is_dir() else []
    put(out / "INDEX.md", "# 中文 Minecraft Wiki 本地索引\n\n"
        f"共 {len(items)} 篇，来自中文 Wiki 的固定修订。每篇记录修订及编辑历史。"
        f"插图保存在 `images/` 子目录（{len(images)} 个文件）。\n\n" + "\n".join(items) + "\n")
    put(out / "failures.json", json.dumps([{"title": title, "error": "missing file"} for title in missing],
                                          ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({"articles": len(items), "missing_files": len(missing),
                      "image_files": len(images)}, ensure_ascii=False), flush=True)
    return 0


def main():
    global IMAGE_POOL, IMAGE_DIR, IMAGE_WIDTH, IMAGE_THRESHOLD, IMAGE_MIN_WIDTH
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "build/wiki-zh-markdown")
    parser.add_argument("--title", action="append", help="Export only these titles, repeat for each title")
    parser.add_argument("--all-main", action="store_true", help="Add every non-redirect title in the article namespace")
    parser.add_argument("--refresh", action="store_true", help="Fetch new revisions for already exported articles")
    parser.add_argument("--images", action="store_true", help="Download the referenced images next to the articles")
    parser.add_argument("--image-width", type=int, default=640, help="Width used for real illustrations (default 640)")
    parser.add_argument("--image-threshold", type=int, default=150,
                        help="Thumbnails at least this wide are treated as illustrations (default 150)")
    parser.add_argument("--image-min-width", type=int, default=120,
                        help="Skip thumbnails narrower than this (default 120)")
    parser.add_argument("--image-workers", type=int, default=8, help="Concurrent image downloads (default 8)")
    parser.add_argument("--workers", type=int, default=4, help="Concurrent article requests (default 4)")
    parser.add_argument("--relink", action="store_true",
                        help="Rewrite in-article wiki links to the exported local files (run after exporting)")
    parser.add_argument("--fix-html", action="store_true",
                        help="Localize images and links that remain inside raw HTML tables")
    parser.add_argument("--html-links", action="store_true",
                        help="Rewrite only the article links inside raw HTML tables (no image downloads)")
    parser.add_argument("--fix-anchors", action="store_true",
                        help="Percent-encode angle brackets inside local link anchors")
    parser.add_argument("--plain-links", action="store_true",
                        help="Drop <...> around local link targets that need no escaping")
    parser.add_argument("--relative-html", action="store_true",
                        help="Point raw-HTML images at images/ and drop those not downloaded")
    parser.add_argument("--repair-images", action="store_true",
                        help="Download only the images that already exported articles still reference")
    parser.add_argument("--finalize", action="store_true",
                        help="Rebuild INDEX.md and failures.json from the manifest")
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    if args.finalize:
        return finalize(args.out)
    if args.repair_images:
        return repair_images(args.out)
    if args.relink:
        return relink(args.out)
    if args.fix_html:
        return fix_html(args.out)
    if args.html_links:
        return html_links(args.out)
    if args.fix_anchors:
        return fix_anchors(args.out)
    if args.plain_links:
        return plain_links(args.out)
    if args.relative_html:
        return relative_html(args.out)
    if args.images:
        IMAGE_WIDTH = max(64, args.image_width)
        IMAGE_THRESHOLD = max(16, args.image_threshold)
        IMAGE_MIN_WIDTH = max(16, args.image_min_width)
        IMAGE_DIR = args.out / "images"
        IMAGE_DIR.mkdir(parents=True, exist_ok=True)
        IMAGE_POOL = ThreadPoolExecutor(max_workers=max(1, args.image_workers))
    manifest = args.out / "manifest.jsonl"
    previous = {}
    if manifest.exists():
        for line in manifest.read_text(encoding="utf-8").splitlines():
            row = json.loads(line)
            previous[row["requested"]] = row
    rights = api(action="query", meta="siteinfo", siprop="rightsinfo")["query"]["rightsinfo"]
    if args.title:
        titles = args.title
    else:
        with gzip.open(DEFAULT_PACK, "rt", encoding="utf-8") as source:
            pack = json.load(source)
        titles = [*PRIORITY, *(page["title"] for page in pack["pages"] if page["language"] == "zh" and page["revision"])]
    if args.all_main:
        titles = [*titles, *main_titles()]
    titles = list(dict.fromkeys(titles))

    def attempt(title):
        try:
            return title, fetch(title, args.out, rights, previous, args.refresh), None
        except Exception as error:  # one bad page must not kill the whole export
            return title, None, f"{type(error).__name__}: {error}"

    failures = []
    try:
        with ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool, manifest.open("a", encoding="utf-8") as log:
            for index, (title, row, error) in enumerate(pool.map(attempt, titles), 1):
                if error is not None:
                    failures.append({"title": title, "error": error})
                    print(f"[{index}/{len(titles)}] {title}: {error}", flush=True)
                elif row != previous.get(title):
                    log.write(json.dumps(row, ensure_ascii=False) + "\n")
                    log.flush()
                    previous[title] = row
                if index % 20 == 0 or index == len(titles):
                    print(f"{index}/{len(titles)} processed, {len(failures)} failed, "
                          f"{IMAGES_SCHEDULED} images queued, {IMAGES_SKIPPED} icons skipped", flush=True)
    finally:
        if IMAGE_POOL is not None:
            IMAGE_POOL.shutdown(wait=True)
    docs = {row["file"]: row for row in previous.values()}
    items = [f'- [{row["title"]}]({row["file"]})' for row in sorted(docs.values(), key=lambda row: row["title"])]
    image_note = "插图保存在 `images/` 子目录。" if args.images else "未下载插图。"
    put(args.out / "INDEX.md", "# 中文 Minecraft Wiki 本地索引\n\n"
        f"共 {len(items)} 篇，来自中文 Wiki 的固定修订。每篇记录修订及编辑历史。{image_note}\n\n"
        + "\n".join(items) + "\n")
    put(args.out / "failures.json", json.dumps(failures, ensure_ascii=False, indent=2) + "\n")
    if args.images:
        put(args.out / "image-failures.json",
            json.dumps(IMAGE_FAILURES, ensure_ascii=False, indent=2) + "\n")
    print(f"done: {len(docs)} articles, {len(failures)} failures, "
          f"{IMAGES_SCHEDULED} images queued, {IMAGES_SKIPPED} icons skipped, "
          f"{len(IMAGE_FAILURES)} image failures", flush=True)
    return bool(failures)


if __name__ == "__main__":
    raise SystemExit(main())
