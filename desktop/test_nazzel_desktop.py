import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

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

    def test_360p_exists_for_download_and_compress(self):
        self.assertIn("height<=360", app.QUALITY_FORMATS["حتى 360p"])
        self.assertEqual(app.HEIGHT_PRESETS["حتى 360p"], 360)
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "episode.mp4"
            source.write_bytes(b"video")
            command, _output = app.build_compress_command(
                app.CompressRequest(source, Path(tmp), "متوازن", "حتى 360p"),
                Path("ffmpeg.exe"), None,
            )
            scale = command[command.index("-vf") + 1]
            self.assertIn("min(iw,360)", scale)
            self.assertIn("min(ih,360)", scale)

    def test_folder_collection_sorts_episodes_and_skips_outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for name in ["episode 10.mp4", "episode 2.mp4", "episode 1.mp4", "episode 1_compressed.mp4", "notes.txt"]:
                (folder / name).write_bytes(b"x")
            found = app.collect_folder_videos(folder)
            self.assertEqual([item.name for item in found], ["episode 1.mp4", "episode 2.mp4", "episode 10.mp4"])

    def test_batch_outputs_are_separate_and_never_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first_dir = root / "a"; second_dir = root / "b"; output = root / "out"
            first_dir.mkdir(); second_dir.mkdir(); output.mkdir()
            first = first_dir / "episode.mp4"; second = second_dir / "episode.mp4"
            first.write_bytes(b"1234"); second.write_bytes(b"123456")
            (output / "episode_compressed.mp4").write_bytes(b"old")
            items = app.plan_batch_outputs([first, second], output)
            self.assertEqual(len({item.output for item in items}), 2)
            self.assertNotIn((output / "episode_compressed.mp4").resolve(), {item.output for item in items})
            self.assertTrue(all(item.output != item.source for item in items))
            self.assertEqual(first.read_bytes(), b"1234")
            self.assertEqual(second.read_bytes(), b"123456")

    def test_parse_download_urls_dedupes_and_keeps_invalid_as_failed(self):
        items = app.parse_download_urls(
            "https://example.com/a\n"
            "https://example.com/a\n"
            "https://t.me/s/channel/12, https://example.com/b\n"
            "https://t.me/c/123/456\n"
            "# تعليق\n"
        )
        self.assertEqual(
            [(item.url, item.status) for item in items],
            [
                ("https://example.com/a", "pending"),
                ("https://t.me/channel/12", "pending"),
                ("https://example.com/b", "pending"),
                ("https://t.me/c/123/456", "failed"),
            ],
        )

    def test_read_urls_file_and_download_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "links.txt"
            path.write_text("https://example.com/a\nhttps://example.com/b\n", encoding="utf-8-sig")
            self.assertIn("https://example.com/a", app.read_urls_file(path))
        items = [
            app.DownloadBatchItem("https://example.com/a", "success", "تم", Path("a.mp4"), 1000),
            app.DownloadBatchItem("https://example.com/b?token=secret", "failed", "ما نزلش ملف"),
            app.DownloadBatchItem("https://example.com/c", "skipped", "لم يبدأ"),
        ]
        report = app.format_download_report(items, "حتى 360p")
        self.assertIn("نجح 1 من 3", report)
        self.assertIn("حتى 360p", report)
        self.assertNotIn("secret", report)

    def test_watch_tracker_waits_for_stable_new_file_and_never_repeats(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            watch = root / "telegram"; output = root / "compressed"
            watch.mkdir(); output.mkdir()
            (watch / "old episode.mp4").write_bytes(b"old")
            tracker = app.WatchFolderTracker(watch, output, stable_polls=2)
            self.assertEqual(tracker.poll(), [])
            new = watch / "episode 1.mp4"
            new.write_bytes(b"1234")
            self.assertEqual(tracker.poll(), [])
            new.write_bytes(b"12345678")
            self.assertEqual(tracker.poll(), [])
            self.assertEqual(tracker.poll(), [new.resolve()])
            self.assertEqual(tracker.poll(), [])
            (watch / "episode 1_compressed.mp4").write_bytes(b"done")
            self.assertEqual(tracker.poll(), [])
            self.assertEqual(tracker.poll(), [])

    def test_batch_report_counts_failures_and_sizes(self):
        items = [
            app.BatchCompressItem(Path("one.mp4"), Path("one_compressed.mp4"), 1000, "success", "تم", 400),
            app.BatchCompressItem(Path("two.mp4"), Path("two_compressed.mp4"), 2000, "failed", "ملف تالف"),
            app.BatchCompressItem(Path("three.mp4"), Path("three_compressed.mp4"), 3000, "skipped", "لم يبدأ"),
        ]
        report = app.format_batch_report(items)
        self.assertIn("نجح 1 من 3", report)
        self.assertIn("فشل وتخطيناه: two.mp4", report)
        self.assertIn("الأصول لم تُحذف", report)

    def test_playlist_subtitles_thumbnail_and_episode_naming(self):
        with tempfile.TemporaryDirectory() as tmp:
            req = app.DownloadRequest("https://example.com/list", Path(tmp), "حتى 360p",
                playlist=True, playlist_items="1-10", subtitles=True, thumbnail=True,
                episode_series="مسلسلي", episode_number=4)
            cmd = app.build_download_command(req, Path("yt-dlp"), Path("ffmpeg"))
            self.assertIn("--yes-playlist", cmd); self.assertIn("--playlist-items", cmd)
            self.assertIn("--write-subs", cmd); self.assertIn("--write-thumbnail", cmd)
            self.assertIn("--download-archive", cmd)
            self.assertTrue(any("الحلقة" in part for part in cmd))
            with self.assertRaises(app.NazzelError):
                app.build_download_command(app.DownloadRequest(
                    "https://example.com/list", Path(tmp), "حتى 360p",
                    playlist=True, playlist_items="1; rm"), Path("yt-dlp"), None)

    def test_estimate_budget_update_history_duplicates(self):
        self.assertEqual(app.estimate_info_size({"filesize_approx": 1234}), 1234)
        self.assertEqual(app.estimate_info_size({"entries": [{"filesize": 100}, {"filesize": 200}]}), 300)
        self.assertIn("يتجاوز", app.budget_status(600*1024*1024, 500))
        self.assertIn("داخل", app.budget_status(100*1024*1024, 500))
        latest = app.latest_desktop_release([
            {"tag_name": "desktop-v0.1.4"}, {"tag_name": "v0.2.0"}, {"tag_name": "desktop-v0.1.5"}])
        self.assertEqual(latest["tag_name"], "desktop-v0.1.5")
        with tempfile.TemporaryDirectory() as tmp:
            a = Path(tmp)/"ep.mp4"; b = Path(tmp)/"ep.mp4"
            a.write_bytes(b"1234")
            self.assertEqual(app.find_duplicate_files([a, a]), [a])

    def test_speed_presets_and_eta(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)/"ep.mp4"; src.write_bytes(b"x")
            for speed, preset in (("سريع", "veryfast"), ("متوازن", "fast"), ("أصغر حجم", "medium")):
                cmd, _ = app.build_compress_command(
                    app.CompressRequest(src, Path(tmp), "متوازن", "حتى 480p", speed=speed),
                    Path("ffmpeg"), 60)
                self.assertIn(preset, cmd)
        self.assertIn("دقيقة", app.format_eta(125))
        self.assertEqual(app.parse_ffmpeg_speed("speed=2.5x"), 2.5)

    def test_v016_rtl_maxpath_subtitle_fallback_and_priority(self):
        # Mixed Arabic + Latin/number strings get RLM/LRM markers without losing text.
        wrapped = app.rtl_text("حتى 720p")
        self.assertTrue(wrapped.startswith("\u200f") and wrapped.endswith("\u200f"))
        self.assertIn("\u200e720p\u200e", wrapped)
        self.assertEqual(app.rtl_text("English only"), "English only")
        # Shortened templates avoid Windows MAX_PATH failures on long Telegram captions.
        with tempfile.TemporaryDirectory() as tmp:
            single_cmd = app.build_download_command(
                app.DownloadRequest("https://t.me/telegram/459", Path(tmp), "حتى 360p", subtitles=True),
                Path("yt-dlp"), Path("ffmpeg"),
            )
            self.assertTrue(any("%(title)." in part and "B [" in part for part in single_cmd))
            self.assertIn("--windows-filenames", single_cmd)
            self.assertNotIn("--restrict-filenames", single_cmd)
            self.assertIn("ar,en", single_cmd)
            list_cmd = app.build_download_command(
                app.DownloadRequest("https://example.com/list", Path(tmp), "حتى 360p", playlist=True),
                Path("yt-dlp"), Path("ffmpeg"),
            )
            self.assertTrue(any("%(playlist_index)02d - %(title)." in part for part in list_cmd))
        # Subtitle 429 detection triggers retry-without-subtitles path cleanly.
        self.assertTrue(app.is_subtitle_rate_limit(
            ["ERROR: Unable to download video subtitles for 'ar': HTTP Error 429: Too Many Requests"]
        ))
        self.assertFalse(app.is_subtitle_rate_limit(["ERROR: Video unavailable"]))
        # Safe cleanup helper removes partial output without throwing.
        with tempfile.TemporaryDirectory() as tmp:
            part = Path(tmp) / "partial.mp4"
            part.write_bytes(b"abc")
            self.assertTrue(app.remove_file_quietly(part))
            self.assertFalse(part.exists())
            self.assertFalse(app.remove_file_quietly(part))

    def test_v017_estimate_reacts_to_resolution_quality_speed_and_target(self):
        source = 153 * 1024 * 1024
        duration = 22 * 60
        estimates = {
            height: app.estimate_compress_bytes(source, duration, height, "أصغر حجم", "سريع")
            for height in ("حتى 720p", "حتى 480p", "حتى 360p")
        }
        self.assertGreater(estimates["حتى 720p"], estimates["حتى 480p"])
        self.assertGreater(estimates["حتى 480p"], estimates["حتى 360p"])
        self.assertGreater(
            app.estimate_compress_bytes(source, duration, "حتى 480p", "جودة عالية", "سريع"),
            app.estimate_compress_bytes(source, duration, "حتى 480p", "أصغر حجم", "سريع"),
        )
        self.assertLess(
            app.estimate_compress_bytes(source, duration, "حتى 480p", "متوازن", "سريع"),
            app.estimate_compress_bytes(source, duration, "حتى 480p", "متوازن", "أصغر حجم"),
        )
        self.assertEqual(
            app.estimate_compress_bytes(source, duration, "حتى 720p", "متوازن", "سريع", 50),
            50 * 1024 * 1024,
        )
        self.assertEqual(app.parse_target_mb(" 50,5 "), 50.5)
        self.assertIsNone(app.parse_target_mb(""))
        with self.assertRaises(app.NazzelError):
            app.parse_target_mb("abc")
        source_text = Path(app.__file__).read_text(encoding="utf-8")
        self.assertEqual(app.APP_VERSION, "0.1.10")
        self.assertIn('variable.trace_add("write"', source_text)
        self.assertIn('self.target_var.trace_add("write"', source_text)
        self.assertIn("حلقة واحدة في نفس الوقت: أخف على الجهاز", source_text)
        self.assertIn("حلقتان معًا: قد تخلص المجموعة أسرع", source_text)
        self.assertIn("حلقة 46 دقيقة أخذت 12.3 دقيقة", source_text)

    def test_v017_unicode_title_is_preserved_safely(self):
        title = "《一生一世》片尾曲MV《續寫》單依純 再重來一次也會記得愛你這件事 | 愛奇藝"
        with tempfile.TemporaryDirectory() as tmp:
            cmd = app.build_download_command(
                app.DownloadRequest("https://www.youtube.com/watch?v=tF3Ie4chm_g", Path(tmp), "حتى 720p"),
                Path("yt-dlp"), Path("ffmpeg"),
            )
            self.assertIn("--windows-filenames", cmd)
            self.assertNotIn("--restrict-filenames", cmd)
            template = cmd[cmd.index("--output") + 1]
            budget = int(template.split("%(title).")[1].split("B")[0])
            self.assertGreaterEqual(budget, len(title.encode("utf-8")))
            # Simulate yt-dlp's byte truncation + Windows sanitisation.
            stem = app.truncate_utf8_bytes(title, budget).replace("|", "｜")
            filename = f"{stem} [tF3Ie4chm_g].mp4"
            self.assertIn("一生一世", filename)
            self.assertIn("單依純", filename)
            self.assertIn("愛奇藝", filename)
            self.assertNotIn("|", filename)
            self.assertLessEqual(len((Path(tmp) / filename).as_posix().encode("utf-8")), 240)
        self.assertLess(app.output_title_byte_budget(Path("C:/" + "x" * 150)),
                        app.output_title_byte_budget(Path("C:/Downloads")))

    def test_v018_calibrated_estimate_time_and_report(self):
        # Hossam's real case: 153.5MB -> 99.2MB, balanced/smallest/480p.
        # Duration inferred from the bitrate cap is about 12 minutes; the
        # calibrated estimate must land near the real result, not 89.9MB.
        est = app.estimate_compress_bytes(
            int(153.5 * 1024 * 1024), 46 * 60, "حتى 480p", "متوازن", "أصغر حجم")
        self.assertGreater(est, 94 * 1024 * 1024)
        self.assertLess(est, 105 * 1024 * 1024)
        low, high = app.estimate_time_range_seconds(46 * 60, "أصغر حجم")
        self.assertLess(low, 736.7)
        self.assertGreater(high, 736.7)
        fast_low, fast_high = app.estimate_time_range_seconds(46 * 60, "سريع")
        self.assertLess(fast_low, low)
        self.assertLess(fast_high, high)
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "Sunshine.Through.the.Rain.S01E01.mp4"
            src.write_bytes(b"x")
            item = app.BatchCompressItem(
                source=src, output=Path(tmp) / "out.mp4",
                source_size=int(153.5 * 1024 * 1024), status="success",
                output_size=int(99.2 * 1024 * 1024),
                quality_label="متوازن/حتى 480p/أصغر حجم/libx264",
                elapsed_seconds=736.7,
            )
            report = app.format_batch_report([item])
            self.assertIn("الملف: Sunshine.Through.the.Rain.S01E01.mp4", report)
            self.assertIn("الإعدادات: الجودة متوازن، الدقة حتى 480p، السرعة أصغر حجم، المشفر libx264", report)
            self.assertIn("الوقت: 12.3 دقيقة (736.7 ثانية)", report)


def fake_runner(outputs):
    """runner stand-in: outputs maps binary file name -> stdout text,
    an exception instance, or (returncode, stdout)."""
    def run(argv, **kwargs):
        assert argv[1:] == ["--version"]
        assert kwargs.get("timeout") == app.JS_RUNTIME_PROBE_TIMEOUT
        result = outputs[Path(argv[0]).name]
        if isinstance(result, BaseException):
            raise result
        if isinstance(result, tuple):
            return subprocess.CompletedProcess(argv, result[0], stdout=result[1], stderr="")
        return subprocess.CompletedProcess(argv, 0, stdout=result, stderr="")
    return run


class JsRuntimeTests(unittest.TestCase):
    def test_parse_runtime_versions(self):
        self.assertEqual(
            app.parse_js_runtime_version("deno", "deno 2.3.1 (stable, release, x86_64-pc-windows-msvc)\nv8 13.5"),
            (2, 3, 1))
        self.assertEqual(app.parse_js_runtime_version("node", "v22.11.0\n"), (22, 11, 0))
        self.assertEqual(
            app.parse_js_runtime_version("qjs", "QuickJS version 2024-01-13"), (2024, 1, 13))
        self.assertIsNone(app.parse_js_runtime_version("deno", "no version here"))
        self.assertIsNone(app.parse_js_runtime_version("node", ""))

    def test_minimum_versions_are_enforced(self):
        self.assertTrue(app.js_runtime_version_ok("deno", (2, 3, 0)))
        self.assertFalse(app.js_runtime_version_ok("deno", (2, 2, 9)))
        self.assertTrue(app.js_runtime_version_ok("node", (22, 0, 0)))
        self.assertFalse(app.js_runtime_version_ok("node", (21, 9, 9)))
        self.assertTrue(app.js_runtime_version_ok("qjs", (2023, 12, 9)))
        self.assertFalse(app.js_runtime_version_ok("qjs", (2023, 2, 14)))
        self.assertTrue(app.js_runtime_version_ok("qjs", (0, 10, 0), "QuickJS-NG version 0.10.0"))
        self.assertFalse(app.js_runtime_version_ok("deno", None))

    def test_probe_skips_old_broken_and_hanging_tools(self):
        old = fake_runner({"deno.exe": "deno 2.0.0 (stable)"})
        self.assertIsNone(app.probe_js_runtime("deno", Path("tools/deno.exe"), runner=old))
        broken = fake_runner({"node.exe": (1, "")})
        self.assertIsNone(app.probe_js_runtime("node", Path("node.exe"), runner=broken))
        hanging = fake_runner({"deno.exe": subprocess.TimeoutExpired("deno", 3)})
        self.assertIsNone(app.probe_js_runtime("deno", Path("deno.exe"), runner=hanging))
        missing = fake_runner({"deno.exe": FileNotFoundError("deno")})
        self.assertIsNone(app.probe_js_runtime("deno", Path("deno.exe"), runner=missing))
        good = fake_runner({"deno.exe": "deno 2.4.0 (stable)"})
        runtime = app.probe_js_runtime("deno", Path("tools/deno.exe"), runner=good)
        self.assertEqual(runtime.name, "deno")
        self.assertEqual(runtime.version_text, "2.4.0")
        self.assertEqual(runtime.yt_dlp_arg(), f"deno:{Path('tools/deno.exe')}")

    def test_discovery_order_deno_then_node_then_qjs(self):
        candidates = {
            "deno": [Path("tools/deno.exe")],
            "node": [Path("C:/nodejs/node.exe")],
            "qjs": [Path("tools/qjs.exe")],
        }
        all_good = fake_runner({
            "deno.exe": "deno 2.3.0", "node.exe": "v22.0.0",
            "qjs.exe": "QuickJS version 2024-01-13"})
        self.assertEqual(app.discover_js_runtime(candidates, runner=all_good).name, "deno")
        old_deno = fake_runner({
            "deno.exe": "deno 1.46.0", "node.exe": "v22.0.0",
            "qjs.exe": "QuickJS version 2024-01-13"})
        self.assertEqual(app.discover_js_runtime(candidates, runner=old_deno).name, "node")
        only_qjs = fake_runner({
            "deno.exe": "deno 1.46.0", "node.exe": "v20.0.0",
            "qjs.exe": "QuickJS version 2024-01-13"})
        runtime = app.discover_js_runtime(candidates, runner=only_qjs)
        self.assertEqual(runtime.name, "qjs")
        # yt-dlp knows the runtime as "quickjs", not by its binary name.
        self.assertTrue(runtime.yt_dlp_arg().startswith("quickjs:"))
        none_good = fake_runner({
            "deno.exe": "deno 1.46.0", "node.exe": "v20.0.0",
            "qjs.exe": "QuickJS version 2020-01-01"})
        self.assertIsNone(app.discover_js_runtime(candidates, runner=none_good))
        self.assertIsNone(app.discover_js_runtime({}, runner=all_good))

    def test_tools_candidate_wins_and_old_tools_falls_through_to_path(self):
        candidates = {"deno": [Path("tools/deno.exe"), Path("C:/deno/deno.exe")]}
        seen = []

        def runner(argv, **kwargs):
            seen.append(argv[0])
            version = "deno 2.5.0" if argv[0].startswith("tools") else "deno 2.6.0"
            return subprocess.CompletedProcess(argv, 0, stdout=version, stderr="")

        runtime = app.discover_js_runtime(candidates, runner=runner)
        self.assertEqual(runtime.path, Path("tools/deno.exe"))
        self.assertEqual(len(seen), 1)  # PATH copy never probed once tools/ works

        def old_tools_runner(argv, **kwargs):
            version = "deno 2.0.0" if argv[0].startswith("tools") else "deno 2.6.0"
            return subprocess.CompletedProcess(argv, 0, stdout=version, stderr="")

        runtime = app.discover_js_runtime(candidates, runner=old_tools_runner)
        self.assertEqual(runtime.path, Path("C:/deno/deno.exe"))

    def test_download_command_carries_js_runtime_before_url(self):
        runtime = app.JsRuntime("node", Path("C:/nodejs/node.exe"), (22, 11, 0))
        with tempfile.TemporaryDirectory() as tmp:
            command = app.build_download_command(
                app.DownloadRequest("https://example.com/v", Path(tmp), "حتى 720p"),
                Path("yt-dlp.exe"), Path("ffmpeg.exe"), js_runtime=runtime)
            self.assertEqual(
                command[command.index("--js-runtimes") + 1], f"node:{Path('C:/nodejs/node.exe')}")
            self.assertLess(command.index("--js-runtimes"), command.index("--"))
            self.assertEqual(command[-2:], ["--", "https://example.com/v"])
            plain = app.build_download_command(
                app.DownloadRequest("https://example.com/v", Path(tmp), "حتى 720p"),
                Path("yt-dlp.exe"), Path("ffmpeg.exe"))
            self.assertNotIn("--js-runtimes", plain)
        self.assertEqual(app.js_runtime_args(None), [])

    def test_size_check_command_carries_js_runtime(self):
        runtime = app.JsRuntime("deno", Path("tools/deno.exe"), (2, 3, 1))
        command = app.build_size_check_command(
            Path("yt-dlp.exe"), "https://example.com/v", "حتى 480p",
            playlist=True, playlist_items="1-10", js_runtime=runtime)
        self.assertIn("--skip-download", command)
        self.assertEqual(
            command[command.index("--js-runtimes") + 1], f"deno:{Path('tools/deno.exe')}")
        self.assertEqual(command[command.index("--playlist-items") + 1], "1-10")
        self.assertEqual(command[-2:], ["--", "https://example.com/v"])
        plain = app.build_size_check_command(
            Path("yt-dlp.exe"), "https://example.com/v", "حتى 480p")
        self.assertNotIn("--js-runtimes", plain)
        with self.assertRaises(app.NazzelError):
            app.build_size_check_command(Path("yt-dlp.exe"), "https://example.com/v", "جودة وهمية")
        with self.assertRaises(app.NazzelError):
            app.build_size_check_command(
                Path("yt-dlp.exe"), "https://example.com/v", "حتى 480p",
                playlist=True, playlist_items="1; rm")

    def test_find_js_runtime_caches_probe_result(self):
        runtime = app.JsRuntime("deno", Path("tools/deno.exe"), (2, 3, 1))
        with mock.patch.object(app, "discover_js_runtime", return_value=runtime) as discover:
            app._js_runtime_cache = app._JS_RUNTIME_UNSET
            try:
                self.assertIs(app.find_js_runtime(), runtime)
                self.assertIs(app.find_js_runtime(), runtime)
                self.assertEqual(discover.call_count, 1)
                self.assertIs(app.find_js_runtime(refresh=True), runtime)
                self.assertEqual(discover.call_count, 2)
            finally:
                app._js_runtime_cache = app._JS_RUNTIME_UNSET

    def test_v0110_gpu_encoders_have_bitrate_cap_and_honest_range(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "episode.mp4"; src.write_bytes(b"x" * 1024)
            for encoder in ("h264_qsv", "h264_amf", "h264_nvenc", "libx264"):
                cmd, _ = app.build_compress_command(
                    app.CompressRequest(src, Path(tmp), "حجم أصغر", "حتى 480p", None, "متوازن", encoder),
                    Path("ffmpeg"), 3600)
                self.assertIn("-maxrate", cmd, encoder)
                self.assertIn("-bufsize", cmd, encoder)
        text = Path(app.__file__).read_text(encoding="utf-8")
        self.assertIn("after * 0.85", text); self.assertIn("after * 1.45", text)
        self.assertIn("حركة المشاهد وFPS وكودك المصدر والمشفر", text)


if __name__ == "__main__":
    unittest.main()
