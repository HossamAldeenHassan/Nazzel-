import tempfile
import unittest
from pathlib import Path

import nazzel_desktop as app


class ValidationTests(unittest.TestCase):
    def test_valid_url(self):
        self.assertEqual(app.validate_url("https://example.com/watch?v=1"), "https://example.com/watch?v=1")

    def test_rejects_option_injection_and_private_hosts(self):
        for url in ["--exec=calc", "https://127.0.0.1/x", "http://192.168.1.2/x", "https://localhost/x"]:
            with self.subTest(url=url), self.assertRaises(app.NazzelError):
                app.validate_url(url)

    def test_rejects_credentials_and_spaces(self):
        for url in ["https://user:pass@example.com/x", "https://example.com/a b"]:
            with self.subTest(url=url), self.assertRaises(app.NazzelError):
                app.validate_url(url)

    def test_download_command_is_argv_and_url_is_last(self):
        with tempfile.TemporaryDirectory() as tmp:
            command = app.build_download_command(
                app.DownloadRequest("https://example.com/v", Path(tmp), "حتى 720p"),
                Path("yt-dlp.exe"), Path("ffmpeg.exe"),
            )
            self.assertEqual(command[-2:], ["--", "https://example.com/v"])
            self.assertIn("--ignore-config", command)
            self.assertIn("--no-playlist", command)
            self.assertNotIn("shell", command)

    def test_compress_command_never_overwrites_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "clip.mp4"
            source.write_bytes(b"not a real video")
            command, output = app.build_compress_command(
                app.CompressRequest(source, Path(tmp), "متوازن", "حتى 720p"),
                Path("ffmpeg.exe"), None,
            )
            self.assertNotEqual(output.resolve(), source.resolve())
            self.assertIn("-n", command)
            self.assertEqual(command[-1], str(output))

    def test_target_size_requires_duration(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "clip.mp4"
            source.write_bytes(b"x")
            with self.assertRaises(app.NazzelError):
                app.build_compress_command(
                    app.CompressRequest(source, Path(tmp), "متوازن", "الدقة الأصلية", 10),
                    Path("ffmpeg.exe"), None,
                )

    def test_redaction_hides_query(self):
        self.assertEqual(app.redact_url("https://example.com/watch?token=secret"), "https://example.com/…")

    def test_telegram_public_s_link_is_normalized(self):
        self.assertEqual(
            app.validate_url("https://t.me/s/telegram/441"),
            "https://t.me/telegram/441",
        )
        self.assertEqual(
            app.validate_url("https://telegram.me/s/example_channel/123?single"),
            "https://telegram.me/example_channel/123?single",
        )

    def test_telegram_private_invite_and_web_links_are_rejected(self):
        for url in [
            "https://t.me/c/123456/789",
            "https://t.me/+AbCdEfGh",
            "https://t.me/joinchat/AbCdEfGh",
            "https://web.telegram.org/a/#-1001234567890",
        ]:
            with self.subTest(url=url), self.assertRaises(app.NazzelError):
                app.validate_url(url)

    def test_exit_zero_without_file_is_not_success_for_telegram(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            success, message, saved = app.classify_download_result(
                0,
                False,
                "https://t.me/example/543",
                output,
                app.snapshot_output_files(output),
                ["WARNING: Extractor telegram:embed returned nothing"],
            )
            self.assertFalse(success)
            self.assertIsNone(saved)
            self.assertIn("20MB", message)
            self.assertIn("ضغط فيديو", message)
            self.assertNotIn("خلص التنزيل بنجاح", message)

    def test_exit_zero_without_file_is_not_success_generically(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            success, message, saved = app.classify_download_result(
                0, False, "https://example.com/post", output,
                app.snapshot_output_files(output), [],
            )
            self.assertFalse(success)
            self.assertIsNone(saved)
            self.assertIn("ما نزلش ملف", message)

    def test_exit_zero_with_new_file_is_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            before = app.snapshot_output_files(output)
            saved_file = output / "clip [123].mp4"
            saved_file.write_bytes(b"video")
            success, message, saved = app.classify_download_result(
                0, False, "https://example.com/v", output, before, [],
            )
            self.assertTrue(success)
            self.assertEqual(saved, saved_file.resolve())
            self.assertIn("خلص التنزيل بنجاح", message)

    def test_already_downloaded_existing_file_is_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            saved_file = output / "clip.mp4"
            saved_file.write_bytes(b"video")
            before = app.snapshot_output_files(output)
            success, _message, saved = app.classify_download_result(
                0,
                False,
                "https://example.com/v",
                output,
                before,
                [f"[download] {saved_file} has already been downloaded"],
            )
            self.assertTrue(success)
            self.assertEqual(saved, saved_file.resolve())

    def test_cancelled_download_is_never_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp)
            success, message, saved = app.classify_download_result(
                0, True, "https://example.com/v", output, {}, [],
            )
            self.assertFalse(success)
            self.assertIsNone(saved)
            self.assertIn("اتلغت", message)


if __name__ == "__main__":
    unittest.main()
