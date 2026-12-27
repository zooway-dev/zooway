"""Check screenshot pairs in the private worktree and the exported public tree."""
import sys
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path
from struct import unpack

ROOT = Path(__file__).resolve().parents[1]
# Require the original nine walkthroughs even if a link disappears in both languages.
SCENES = {
    "README.md": ("portal-models", "portal-model-detail", "control-cost-analytics",
                  "control-billing-requests", "control-cluster-storage"),
    "deployment.md": ("setup-bootstrap", "setup-provider-key", "setup-team-grant", "setup-portal-key"),
    "quickstart-api.md": ("portal-model-detail", "setup-first-receipt"),
}


class Images(HTMLParser):
    def __init__(self):
        super().__init__()
        self.links = []
        self.anchor = ""

    def handle_starttag(self, tag, attrs):
        if tag == "a":
            self.anchor = dict(attrs).get("href") or ""
        elif tag == "img" and self.anchor.endswith(".png") and dict(attrs).get("src") != self.anchor:
            raise ValueError(f"thumbnail and full-size screenshot differ for {self.anchor}")
        for name, value in attrs:
            if name in ("src", "href", "srcset") and value:
                self.links.append((name, value))

    def handle_endtag(self, tag):
        if tag == "a":
            self.anchor = ""


def references(text):
    html = Images()
    html.feed(text)
    html.close()
    yield from html.links
    # Plain local filenames only. Both embedded images and text links point at assets/.
    for line in text.splitlines():
        for part in line.split("](")[1:]:
            yield "markdown", part.partition(")")[0].strip()
        if "]: " in line:
            yield "reference", line.partition("]: ")[2].strip()


def document(file, language, root):
    scenes = Counter()
    prefix = "assets/" if file.parent == root else "../assets/"
    for kind, path in references(file.read_text("utf-8")):
        if path.startswith(("https://", "http://")):
            continue
        name = Path(path).name
        if name.endswith(".png"):
            suffix = "-" + language + ".png"
        elif name.startswith("architecture-") and name.endswith(".svg"):
            suffix = "-" + language + ("-dark.svg" if name.endswith("-dark.svg") else ".svg")
        else:
            continue
        if path != prefix + name or not name.endswith(suffix):
            raise ValueError(f"{file.name}: expected {prefix}*{suffix}, got {path}")
        if not (root / "assets" / name).is_file():
            raise ValueError(f"{file.name}: missing {name}")
        scenes[kind, name.removesuffix(suffix)] += 1
    return scenes


def screenshot(file):
    data = file.read_bytes()
    if (not data.startswith(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR") or
            not data.endswith(b"\0\0\0\0IEND\xae\x42\x60\x82") or len(data) < 45 or
            unpack(">II", data[16:24]) != (2880, 1800)):
        raise ValueError(f"{file.name}: expected a complete 2880×1800 PNG")
    return data


def check(root):
    guides = root / ("public-docs" if (root / "public-docs").is_dir() else "docs")
    pages = {root / "README.md", guides / "deployment.md", guides / "quickstart-api.md"}
    for file in guides.rglob("*.md"):
        pages.add(file.with_name(file.name.removesuffix(".zh-CN.md") + ".md") if file.name.endswith(".zh-CN.md") else file)
    images = set()
    for en in sorted(pages):
        zh = en.with_suffix(".zh-CN.md")
        links = document(en, "en", root)
        if links != document(zh, "zh", root):
            raise ValueError(f"{en.name}: English and Chinese image links differ")
        if en == root / "README.md" or en.name in ("deployment.md", "quickstart-api.md"):
            required = ("src", "href") if en.parent == root else ("markdown",)
            for scene in SCENES[en.name]:
                if any(not links[kind, scene] for kind in required):
                    raise ValueError(f"{en.name}: missing {scene} screenshot or link")
        images.update(scene for _, scene in links if scene != "architecture")
    for scene in sorted(images):
        en, zh = (root / "assets" / f"{scene}-{lang}.png" for lang in ("en", "zh"))
        if screenshot(en) == screenshot(zh):
            raise ValueError(f"{scene}: both languages use identical image bytes")
        if (root / "assets" / f"{scene}.png").exists():
            raise ValueError(f"{scene}: remove obsolete unlocalized screenshot")
    return len(images)


if __name__ == "__main__":
    try:
        print(f"Verified {check(ROOT)} bilingual screenshot pairs and their references.")
    except (ValueError, OSError) as problem:
        sys.exit(str(problem))
