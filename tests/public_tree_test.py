from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from tools.check_public_tree import check_links


class PublicReferences(unittest.TestCase):
    def test_markdown_html_and_anchors_resolve_in_the_export(self):
        with TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            (root / "docs").mkdir()
            (root / "docs/setup.md").write_text('# 使用手册\n<a id="setup"></a>\n', encoding="utf-8")
            (root / "logo.svg").touch()
            page = root / "README.md"
            page.write_text('[Guide](docs/setup.md#setup) [中文](docs/setup.md#使用手册)\n'
                            '<a href="docs/setup.md"><img src="logo.svg"></a>\n'
                            '```md\n[example](not-a-link.md)\n```\n', encoding="utf-8")
            self.assertEqual((2, 4), check_links(root))
            for bad in ("[guide](public-docs/setup.md)", "[guide](docs/setup.md#gone)",
                        '<img src="old.png">', '<source srcset="old.svg">', "[outside](../README.md)"):
                with self.subTest(bad=bad), self.assertRaises(ValueError):
                    page.write_text(bad, encoding="utf-8")
                    check_links(root)
