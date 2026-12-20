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


if __name__ == "__main__":
    unittest.main()
