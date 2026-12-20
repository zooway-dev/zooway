"""Check the distribution as a consumer sees it, without importing from the source checkout."""
import importlib
import subprocess
import sys
from html.parser import HTMLParser
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parent.parent


class Links(HTMLParser):
    def __init__(self):
        super().__init__()
        self.refs = []
        self.anchors = set()

    def handle_starttag(self, tag, attrs):
        for key, value in attrs:
            if value and key in ("src", "href"):
                self.refs.append(value)
            if value and key == "srcset":
                self.refs.extend(item.split()[0] for item in value.split(",") if item.strip())
            if value and key in ("id", "name"):
                self.anchors.add(value)

    def read(self, text):
        fence = None
        for line in text.splitlines():
            trimmed = line.lstrip()
            if fence:
                if trimmed.startswith(fence):
                    fence = None
                continue
            if trimmed.startswith(("```", "~~~")):
                fence = trimmed[:3]
                continue
            if line.startswith("#"):
                title = line.lstrip("#").strip().lower()
                self.anchors.add("".join(c for c in title if c.isalnum() or c in "-_ ").replace(" ", "-"))
            self.feed(line + "\n")
            # Inline links and linked screenshots share this syntax in the public Markdown.
            for suffix in line.split("](")[1:]:
                self.refs.append(suffix.partition(")")[0].strip().partition(" ")[0].strip("<>"))
        self.close()
        return self


def check_links(root):
    pages = {}
    for folder in (root, root / "docs", root / "tests"):
        for path in folder.glob("*.md"):
            pages[path] = Links().read(path.read_text(encoding="utf-8"))
    count = 0
    for path, page in pages.items():
        for ref in page.refs:
            url = urlsplit(ref)
            if url.scheme or url.netloc:
                continue
            target = (path.parent / unquote(url.path)).resolve() if url.path else path
            if not target.is_relative_to(root) or not target.exists():
                raise ValueError(f"{path.name}: missing local target {ref}")
            if url.fragment and target in pages and unquote(url.fragment) not in pages[target].anchors:
                raise ValueError(f"{path.name}: missing anchor {ref}")
            count += 1
    return len(pages), count


def check_history(root):
    """Only literal git show <hex>:<file> examples in the internal manuals."""
    refs = set()
    for doc in (root / "docs").rglob("*.md"):
        for example in doc.read_text(encoding="utf-8").split("git show ")[1:]:
            spec = example.partition("`")[0].split(maxsplit=1)
            if not spec:
                continue
            commit, _, path = spec[0].partition(":")
            if path and 7 <= len(commit) <= 40 and all(c in "0123456789abcdef" for c in commit):
                refs.add((commit, path))
    for commit in sorted({rev for rev, _ in refs}):
        subprocess.run(["git", "merge-base", "--is-ancestor", commit, "HEAD"], check=True, cwd=root)
    for commit, path in sorted(refs):
        subprocess.run(["git", "cat-file", "-e", commit + ":" + path], check=True, cwd=root)
    print(f"Verified {len(refs)} archived paths on reachable commits")


def check_distribution(root):
    pages, links = check_links(root)
    print(f"Verified {links} local links in {pages} public Markdown files")
    sys.path[:0] = [str(root / "tests"), str(root)]
    scripts = sorted((root / "tests").rglob("*.py"))
    for file in scripts:
        module = ".".join(file.relative_to(root / "tests").with_suffix("").parts)
        if Path(importlib.import_module(module).__file__).resolve() != file:
            raise ValueError(f"{file}: resolved outside the public snapshot")
    subprocess.run([sys.executable, "-B", "tests/run_smokes.py", "--tier", "release", "--dry-run"],
                   cwd=root, check=True, stdout=subprocess.DEVNULL)
    print(f"Imported {len(scripts)} public test modules and checked the release smoke plan")


def main():
    if not (ROOT / "tools/export_public.sh").is_file():
        check_distribution(ROOT)
        return
    check_history(ROOT)
    with TemporaryDirectory() as temp:
        output = Path(temp) / "snapshot"
        subprocess.run(["bash", "tools/export_public.sh", "--worktree", output], cwd=ROOT,
                       stdout=subprocess.DEVNULL, check=True)
        for name in ("tools/export_public.sh", "public-docs", "changelog.md", "releaselog.md", "AGENTS.md"):
            if (output / name).exists():
                raise ValueError(f"Private file in snapshot: {name}")
        # -I also excludes PYTHONPATH and the user's site packages on the maintainer's machine.
        subprocess.run([sys.executable, "-I", "-B", "tools/check_public_tree.py"], cwd=output, check=True)


if __name__ == "__main__":
    main()
