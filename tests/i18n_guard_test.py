"""Regression cases for public page copy and localized product screenshots."""
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))

import check_i18n
import check_screenshots


class ResponseCopyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.translated = check_i18n.validations()

    def issues(self, code, path="control/api/admin/TestController.kt"):
        return list(check_i18n.findings(path, code, self.translated))

    def test_literal_page_response_in_kotlin_or_java(self):
        for code in (
            'PageResponse(400, null, "Invalid settings")',
            'PageResponse.failure(\n  422, "Please try again.", request.id)',
            'PageResponse.success("Saved")',
            'PageResponse(200, "Saved", "")',
            'val message: String = "Help is available"',
            'return new PageResponse(400, null, "Invalid settings");',
            'return ResponseEntity.ok("Saved");',
            'return "Saved"',
        ):
            with self.subTest(code=code):
                self.assertTrue(self.issues(code))
        self.assertTrue(self.issues('PageResponse.failure(403, "Forbidden", id)', "gateway/api/Example.kt"))

    def test_direct_diagnostic_and_mail_copy(self):
        for code in (
            'ControlProblem(HttpStatus.BAD_REQUEST, "INVALID_NAME", "name", "Invalid name")',
            'ResponseStatusException(HttpStatus.BAD_REQUEST, "Check this input")',
            'mapOf("reason" to "Check the team budget")',
            'dto.copy(message = "Request failed")',
            'target.put("description", "Missing model")',
            'issues += "No price"',
            'reasons.add("Too many requests")',
            'mapOf("reason" to if (enabled) "Available" else uiText("page.json"))',
            'mapOf("reason" to if (enabled) uiText("page.json") else "Unavailable")',
            'mail.sendMessage(to, "Verification code", uiText("mail.test.body"))',
            'mail.sendMessage(to, uiText("mail.test.subject"), """Use code $token""")',
        ):
            with self.subTest(code=code):
                self.assertTrue(self.issues(code))
        self.assertTrue(self.issues('dto.put("message", "Timeout")', "protocol/diagnostics/Probe.kt"))

    def test_legacy_match_is_exact_and_status_sensitive(self):
        self.assertFalse(self.issues('badInput("Invalid email address")'))
        self.assertTrue(self.issues('badInput("Invalid email address.")'))
        self.assertTrue(self.issues('conflict("Invalid email address")'))
        self.assertTrue(self.issues('ControlProblem(HttpStatus.BAD_REQUEST, "OTHER", "email", "Invalid email address")'))
        self.assertFalse(self.issues('badInput(uiText("page.json"))'))
        self.assertTrue(self.issues('badInput(uiText("not.a.known.message"))'))

    def test_stable_identifiers_provider_evidence_and_comments(self):
        code = '''
            // PageResponse.failure(400, "invalid", "id")
            /* 上游消息不能翻译 */
            logger.info("Something went wrong")
            return mapOf("code" to "INVALID_PRICE", "message" to redactedUpstream,
                         "label" to uiText("page.json"), "requestId" to id)
        '''
        self.assertEqual([], self.issues(code))
        self.assertTrue(self.issues('val display = "错误提示"', "common/http/PageResponse.kt"))
        self.assertTrue(self.issues(r'val display = "\u63d0\u793a"', "common/http/PageResponse.kt"))
        self.assertFalse(self.issues('fun save() = badInput("Invalid wire data")', "control/batch/BatchFileManifestService.kt"))
        self.assertTrue(self.issues('fun save() = PageResponse.failure(400, "Forbidden", id)', "control/batch/BatchFileManifestService.kt"))


class ScreenshotTest(unittest.TestCase):
    def test_both_markdown_links_and_html_must_match_the_document_locale(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "assets").mkdir()
            (root / "docs").mkdir()
            for lang in ("en", "zh"):
                (root / "assets" / f"scene-{lang}.png").touch()
            page = root / "docs" / "manual.md"
            for link in ('<a href="{}">full size</a>', '<img src="{}">', '![example]({})', '[details]({})'):
                with self.subTest(link=link):
                    page.write_text(link.format("../assets/scene-en.png"), "utf-8")
                    self.assertTrue(check_screenshots.document(page, "en", root))
                    for bad in ("../assets/scene-zh.png", "../assets/missing-en.png", "assets/scene-en.png"):
                        page.write_text(link.format(bad), "utf-8")
                        with self.assertRaises(ValueError):
                            check_screenshots.document(page, "en", root)

    def test_full_size_link_cannot_point_to_another_scene_in_the_same_language(self):
        text = '<a href="assets/a-en.png"><img src="assets/b-en.png"></a>'
        with self.assertRaises(ValueError):
            list(check_screenshots.references(text))

    def test_truncated_png_is_rejected(self):
        with TemporaryDirectory() as tmp:
            file = Path(tmp) / "screen.png"
            file.write_bytes(b"\x89PNG\r\n\x1a\n")
            with self.assertRaises(ValueError):
                check_screenshots.screenshot(file)


if __name__ == "__main__":
    unittest.main()
