#!/usr/bin/env python3
"""Nazzel Desktop - local Arabic downloader and video compressor.

Windows-first, no account and no server. External tools (yt-dlp and FFmpeg)
are discovered beside the executable in ``tools/`` first, then on PATH.
A JavaScript runtime for yt-dlp (deno, then node, then qjs) is discovered
the same way and passed with ``--js-runtimes``; it is never bundled.
All user input reaches those tools as separate argv items; no shell is used.
"""

from __future__ import annotations

import ipaddress
import signal
import json
import urllib.request
import webbrowser
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

APP_NAME = "نزّل Desktop"
APP_VERSION = "0.1.10"
WINDOWS_BELOW_NORMAL = 0x00004000


def ffmpeg_creationflags() -> int:
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    if os.name == "nt":
        flags |= WINDOWS_BELOW_NORMAL
    return flags


def rtl_text(text: str) -> str:
    """Keep mixed Arabic + Latin/number strings ordered properly in Tk 8.6.

    Windows Tk uses an LTR base paragraph direction by default, which moves
    trailing punctuation left and turns 'حتى 720p' into 'pحتى 720'. Wrapping
    with RLM (U+200F) and isolating ASCII tokens with LRM (U+200E) fixes both
    without reversing Arabic characters (Uniscribe already shapes Arabic).
    """
    if not text or not re.search(r"[\u0600-\u06FF]", text):
        return text
    lines_out = []
    for line in text.splitlines():
        if not re.search(r"[\u0600-\u06FF]", line):
            lines_out.append(line)
            continue
        fixed = re.sub(
            r"([A-Za-z0-9][A-Za-z0-9._:/+\-]*)",
            lambda m: f"\u200e{m.group(1)}\u200e",
            line,
        )
        lines_out.append(f"\u200f{fixed}\u200f")
    return "\n".join(lines_out)


def is_subtitle_rate_limit(lines: list[str]) -> bool:
    joined = "\n".join(lines).lower()
    return "unable to download video subtitles" in joined and ("429" in joined or "too many requests" in joined)


def remove_file_quietly(path: Path | None) -> bool:
    if path is None:
        return False
    try:
        if path.exists():
            path.unlink()
            return True
    except OSError:
        return False
    return False
VIDEO_EXTENSIONS = {".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v", ".wmv", ".flv", ".mpg", ".mpeg", ".3gp"}
MAX_DOWNLOAD = "4G"
TELEGRAM_HOSTS = {"t.me", "www.t.me", "telegram.me", "www.telegram.me"}
DOWNLOAD_EXTENSIONS = VIDEO_EXTENSIONS | {".mp3", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".flac"}

QUALITY_FORMATS = {
    "أفضل جودة": "bv*+ba/b",
    "حتى 1080p": "bv*[height<=1080]+ba/b[height<=1080]/b",
    "حتى 720p": "bv*[height<=720]+ba/b[height<=720]/b",
    "حتى 480p": "bv*[height<=480]+ba/b[height<=480]/b",
    "حتى 360p": "bv*[height<=360]+ba/b[height<=360]/b",
    "صوت MP3 فقط": "ba/b",
}
CRF_PRESETS = {"جودة عالية": 20, "متوازن": 24, "حجم أصغر": 28, "أصغر حجم": 32}
SPEED_PRESETS = {"سريع": "veryfast", "متوازن": "fast", "أصغر حجم": "medium"}
SPEED_NOTES = {
    "سريع": "سريع: يخلص أسرع، والجودة أقل شوية، والحجم قد يكون أكبر قليلًا.",
    "متوازن": "متوازن: وقت أطول من السريع، وتفاصيل أوضح، وحجم وسط.",
    "أصغر حجم": "أصغر حجم: أبطأ وضع؛ حلقة 46 دقيقة أخذت 12.3 دقيقة على لابتوب ضعيف، و«سريع» غالبًا حجم قريب بوقت أقل.",
}
PARALLEL_NOTES = {
    "١": "حلقة واحدة في نفس الوقت: أخف على الجهاز، وهي الاختيار الأفضل للابتوب الضعيف.",
    "٢": "حلقتان معًا: قد تخلص المجموعة أسرع على جهاز قوي، لكنها تستهلك معالجًا وذاكرة أكثر وتثقل الجهاز الضعيف.",
}
HEIGHT_PRESETS = {"الدقة الأصلية": None, "حتى 1080p": 1080, "حتى 720p": 720, "حتى 480p": 480, "حتى 360p": 360}


class NazzelError(ValueError):
    pass


def app_base_dir() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


def find_tool(name: str) -> Path | None:
    exe = f"{name}.exe" if os.name == "nt" else name
    candidates = [app_base_dir() / "tools" / exe, app_base_dir() / exe]
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    found = shutil.which(name)
    return Path(found) if found else None


# --- JavaScript runtime discovery (yt-dlp EJS) ---
# yt-dlp needs an external JS runtime for full YouTube support; without one
# some formats silently disappear. Deno is yt-dlp's default, Node and
# QuickJS must be enabled explicitly. We never bundle a runtime (package
# size and download data); we discover one in tools/ beside the app first,
# then on PATH, verify its version, and pass it with --js-runtimes.
JS_RUNTIME_ORDER = ("deno", "node", "qjs")
# Binary name -> runtime name yt-dlp expects after --js-runtimes.
JS_RUNTIME_YTDLP_NAMES = {"deno": "deno", "node": "node", "qjs": "quickjs"}
JS_RUNTIME_MIN_VERSIONS = {"deno": (2, 3, 0), "node": (22, 0, 0), "qjs": (2023, 12, 9)}
JS_RUNTIME_PROBE_TIMEOUT = 3.0


@dataclass(frozen=True)
class JsRuntime:
    name: str  # binary name: deno / node / qjs
    path: Path
    version: tuple[int, ...]

    @property
    def version_text(self) -> str:
        return ".".join(str(part) for part in self.version)

    def yt_dlp_arg(self) -> str:
        return f"{JS_RUNTIME_YTDLP_NAMES[self.name]}:{self.path}"


def parse_js_runtime_version(name: str, output: str) -> tuple[int, ...] | None:
    """Extract a version tuple from ``<runtime> --version`` output.

    deno prints ``deno 2.3.1 (stable, ...)``, node prints ``v22.11.0`` and
    QuickJS prints a date version such as ``QuickJS version 2024-01-13``.
    """
    text = output or ""
    if name == "qjs":
        dated = re.search(r"(\d{4})-(\d{1,2})-(\d{1,2})", text)
        if dated:
            return tuple(int(part) for part in dated.groups())
    dotted = re.search(r"(\d+)\.(\d+)(?:\.(\d+))?", text)
    if dotted:
        return tuple(int(part) for part in dotted.groups() if part is not None)
    return None


def js_runtime_version_ok(name: str, version: tuple[int, ...] | None, output: str = "") -> bool:
    if version is None:
        return False
    if name == "qjs" and "quickjs-ng" in (output or "").lower():
        return True  # yt-dlp accepts every QuickJS-NG version
    minimum = JS_RUNTIME_MIN_VERSIONS[name]
    padded = version + (0,) * max(0, len(minimum) - len(version))
    return padded >= minimum


def probe_js_runtime(name: str, path: Path, runner=None) -> JsRuntime | None:
    """Run ``--version`` with a short timeout; skip missing/old/broken tools."""
    run = runner or subprocess.run
    try:
        result = run(
            [str(path), "--version"],
            capture_output=True, text=True, timeout=JS_RUNTIME_PROBE_TIMEOUT,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    output = f"{result.stdout or ''}\n{result.stderr or ''}"
    version = parse_js_runtime_version(name, output)
    if not js_runtime_version_ok(name, version, output):
        return None
    return JsRuntime(name=name, path=Path(path), version=version)


def js_runtime_candidates(name: str) -> list[Path]:
    """tools/ beside the app first, then the app folder, then PATH."""
    exe = f"{name}.exe" if os.name == "nt" else name
    candidates = [app_base_dir() / "tools" / exe, app_base_dir() / exe]
    found = shutil.which(name)
    if found:
        candidates.append(Path(found))
    unique: list[Path] = []
    seen: set[str] = set()
    for candidate in candidates:
        key = str(candidate).lower() if os.name == "nt" else str(candidate)
        if key not in seen and candidate.is_file():
            seen.add(key)
            unique.append(candidate)
    return unique


def discover_js_runtime(
    candidate_map: dict[str, list[Path]] | None = None, runner=None
) -> JsRuntime | None:
    """First supported runtime in deno -> node -> qjs order, else None."""
    for name in JS_RUNTIME_ORDER:
        candidates = (
            candidate_map.get(name, []) if candidate_map is not None
            else js_runtime_candidates(name)
        )
        for path in candidates:
            runtime = probe_js_runtime(name, Path(path), runner=runner)
            if runtime is not None:
                return runtime
    return None


_JS_RUNTIME_UNSET = object()
_js_runtime_cache = _JS_RUNTIME_UNSET


def find_js_runtime(refresh: bool = False) -> JsRuntime | None:
    """Cached discovery: probing runs --version, so do it once per launch."""
    global _js_runtime_cache
    if refresh or _js_runtime_cache is _JS_RUNTIME_UNSET:
        _js_runtime_cache = discover_js_runtime()
    return _js_runtime_cache


def js_runtime_args(runtime: JsRuntime | None) -> list[str]:
    return ["--js-runtimes", runtime.yt_dlp_arg()] if runtime is not None else []


def validate_url(raw: str) -> str:
    url = (raw or "").strip()
    if not url:
        raise NazzelError("الصق رابط الفيديو أو الصوت أولًا.")
    if url.startswith("-") or any(ch.isspace() or ord(ch) < 32 for ch in url):
        raise NazzelError("الرابط فيه مسافة أو رمز تحكم، أو يبدأ بشرطة. انسخه كاملًا من المتصفح.")
    parts = urlsplit(url)
    if parts.scheme not in {"http", "https"} or not parts.hostname:
        raise NazzelError("الرابط لازم يبدأ بـ http:// أو https:// ويكون فيه اسم موقع واضح.")
    if parts.username or parts.password:
        raise NazzelError("لا تستخدم رابطًا فيه اسم مستخدم أو كلمة مرور.")
    host = parts.hostname.rstrip(".").lower()
    if host == "localhost" or host.endswith(".localhost") or host.endswith(".local"):
        raise NazzelError("روابط الشبكة المحلية غير مسموحة.")
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = None
    if address is not None and not address.is_global:
        raise NazzelError("عناوين الشبكة الخاصة أو المحلية غير مسموحة.")
    return _normalize_telegram_url(url, parts)


def _normalize_telegram_url(url: str, parts) -> str:
    host = (parts.hostname or "").rstrip(".").lower()
    if host == "web.telegram.org":
        raise NazzelError(
            "روابط web.telegram.org غير مدعومة هنا لأنها تحتاج تسجيل دخول بحساب تيليجرام. "
            "افتح المنشور في تطبيق تيليجرام وانسخ رابط المنشور العام t.me، أو نزّل الفيديو من التطبيق ثم اضغطه من تبويب «ضغط فيديو»."
        )
    if host not in TELEGRAM_HOSTS:
        return url
    segments = [segment for segment in parts.path.split("/") if segment]
    first = segments[0].lower() if segments else ""
    if first == "c" or first == "joinchat" or first.startswith("+"):
        raise NazzelError(
            "رابط تيليجرام ده خاص أو رابط دعوة، ونزّل لا يسجّل الدخول بحسابك ولا يتجاوز حماية القنوات. "
            "نزّل الفيديو من تطبيق تيليجرام نفسه، وبعدها اضغطه محليًا من تبويب «ضغط فيديو»."
        )
    if first == "s" and len(segments) >= 2:
        segments = segments[1:]
        return urlunsplit((parts.scheme, parts.netloc, "/" + "/".join(segments), parts.query, parts.fragment))
    return url


def redact_url(url: str) -> str:
    try:
        parts = urlsplit(url)
        return f"{parts.scheme}://{parts.hostname or ''}/…"
    except Exception:
        return "رابط مخفي"


def ensure_output_dir(raw: str) -> Path:
    text = (raw or "").strip()
    if not text:
        raise NazzelError("اختر مجلد الحفظ.")
    path = Path(text).expanduser()
    path.mkdir(parents=True, exist_ok=True)
    if not path.is_dir():
        raise NazzelError("مجلد الحفظ غير صالح.")
    return path.resolve()


def unique_path(path: Path) -> Path:
    if not path.exists():
        return path
    for number in range(2, 10000):
        candidate = path.with_name(f"{path.stem} ({number}){path.suffix}")
        if not candidate.exists():
            return candidate
    raise NazzelError("يوجد عدد كبير جدًا من الملفات بنفس الاسم.")


@dataclass(frozen=True)
class DownloadRequest:
    url: str
    output_dir: Path
    quality: str
    playlist: bool = False
    playlist_items: str = ""
    subtitles: bool = False
    thumbnail: bool = False
    skip_duplicates: bool = True
    episode_series: str = ""
    episode_number: int | None = None


def truncate_utf8_bytes(text: str, max_bytes: int) -> str:
    """Truncate by UTF-8 bytes without splitting a character."""
    encoded = text.encode("utf-8")
    if len(encoded) <= max_bytes:
        return text
    return encoded[:max_bytes].decode("utf-8", errors="ignore").rstrip()


def output_title_byte_budget(output_dir: Path, playlist: bool = False) -> int:
    """Keep as much original Unicode title as the output path safely allows.

    The old fixed 80-byte cap was not the main problem: --restrict-filenames
    stripped Chinese/Arabic entirely, leaving e.g. ``MV [id]``. Reserve room
    for `` [id].ext`` (and a playlist prefix), cap the title at 160 bytes,
    and shrink it for long output folders to stay below legacy MAX_PATH."""
    reserve = 30 if playlist else 24
    available = 240 - len(str(output_dir).encode("utf-8")) - reserve
    return max(60, min(160, available))


def build_download_command(
    req: DownloadRequest, yt_dlp: Path, ffmpeg: Path | None,
    js_runtime: JsRuntime | None = None,
) -> list[str]:
    url = validate_url(req.url)
    if req.quality not in QUALITY_FORMATS:
        raise NazzelError("اختيار الجودة غير معروف.")
    output_dir = ensure_output_dir(str(req.output_dir))
    if req.playlist_items and not re.fullmatch(r"[0-9,\-:\s]+", req.playlist_items):
        raise NazzelError("نطاق قائمة التشغيل لازم يكون أرقامًا مثل 1-10 أو 1,3,5-8.")
    series = re.sub(r'[<>:"/\\|?*]+', " ", req.episode_series).strip()[:40]
    if series and req.playlist:
        template = f"{series} - الحلقة %(playlist_index)02d [%(id)s].%(ext)s"
    elif series and req.episode_number is not None:
        template = f"{series} - الحلقة {req.episode_number:02d} [%(id)s].%(ext)s"
    elif req.playlist:
        template = f"%(playlist_index)02d - %(title).{output_title_byte_budget(output_dir, playlist=True)}B [%(id)s].%(ext)s"
    else:
        template = f"%(title).{output_title_byte_budget(output_dir)}B [%(id)s].%(ext)s"
    command = [
        str(yt_dlp),
        "--ignore-config",
        "--yes-playlist" if req.playlist else "--no-playlist",
        "--windows-filenames",  # preserve Arabic/Chinese; only replace Windows-illegal chars
        "--max-filesize", MAX_DOWNLOAD,
        "--newline",
        "--progress",
        "--continue",
        "--format", QUALITY_FORMATS[req.quality],
        "--output", str(output_dir / template),
    ]
    if req.playlist and req.playlist_items.strip():
        command += ["--playlist-items", req.playlist_items.strip()]
    if req.skip_duplicates:
        command += ["--download-archive", str(output_dir / ".nazzel-download-archive.txt")]
    if req.subtitles and req.quality != "صوت MP3 فقط":
        command += ["--write-subs", "--write-auto-subs", "--sub-langs", "ar,en", "--convert-subs", "srt"]
    if req.thumbnail:
        command += ["--write-thumbnail", "--convert-thumbnails", "jpg"]
    if ffmpeg is not None:
        command += ["--ffmpeg-location", str(ffmpeg.parent)]
    command += js_runtime_args(js_runtime)
    if req.quality == "صوت MP3 فقط":
        if ffmpeg is None:
            raise NazzelError("تحويل الصوت إلى MP3 يحتاج FFmpeg. شغّل install-tools.ps1 أولًا.")
        command += ["--extract-audio", "--audio-format", "mp3", "--audio-quality", "0"]
    else:
        command += ["--merge-output-format", "mp4/mkv"]
    command += ["--", url]
    return command


def build_size_check_command(
    yt_dlp: Path, url: str, quality: str, playlist: bool = False,
    playlist_items: str = "", js_runtime: JsRuntime | None = None,
) -> list[str]:
    """yt-dlp metadata-only command for the pre-download size estimate.

    Carries the same --js-runtimes as the real download, otherwise the
    estimate could miss formats the download would actually see."""
    if quality not in QUALITY_FORMATS:
        raise NazzelError("اختيار الجودة غير معروف.")
    if playlist_items and not re.fullmatch(r"[0-9,\-:\s]+", playlist_items):
        raise NazzelError("نطاق قائمة التشغيل لازم يكون أرقامًا مثل 1-10 أو 1,3,5-8.")
    command = [
        str(yt_dlp), "--ignore-config", "--skip-download", "--dump-single-json",
        "--no-warnings", "--yes-playlist" if playlist else "--no-playlist",
        "--format", QUALITY_FORMATS[quality],
    ]
    command += js_runtime_args(js_runtime)
    if playlist and playlist_items.strip():
        command += ["--playlist-items", playlist_items.strip()]
    command += ["--", validate_url(url)]
    return command


@dataclass(frozen=True)
class CompressRequest:
    source: Path
    output_dir: Path
    preset: str
    max_height_label: str
    target_mb: float | None = None
    speed: str = "سريع"
    encoder: str = "libx264"


def validate_video_file(raw: str) -> Path:
    path = Path((raw or "").strip()).expanduser()
    if not path.is_file():
        raise NazzelError("اختر ملف فيديو موجودًا على الجهاز.")
    if path.suffix.lower() not in VIDEO_EXTENSIONS:
        raise NazzelError("امتداد الملف غير مدعوم للضغط.")
    return path.resolve()


def probe_duration_seconds(ffprobe: Path | None, source: Path) -> float | None:
    if ffprobe is None:
        return None
    try:
        result = subprocess.run(
            [str(ffprobe), "-v", "error", "-show_entries", "format=duration",
             "-of", "default=noprint_wrappers=1:nokey=1", "--", str(source)],
            capture_output=True, text=True, timeout=30, check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return float(result.stdout.strip())
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


_HARDWARE_CACHE: dict[str, str | None] = {}

def detect_hardware_encoder(ffmpeg: Path) -> str | None:
    """Probe NVENC/QSV/AMF by really encoding a tiny clip; presence in
    -encoders does not mean the GPU/driver works. Cached per ffmpeg path."""
    key = str(ffmpeg)
    if key in _HARDWARE_CACHE:
        return _HARDWARE_CACHE[key]
    found = None
    for encoder in ("h264_nvenc", "h264_qsv", "h264_amf"):
        try:
            result = subprocess.run(
                [str(ffmpeg), "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                 "-i", "testsrc2=size=320x240:rate=30:duration=0.2",
                 "-c:v", encoder, "-f", "null", "-"],
                capture_output=True, text=True, timeout=20,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if result.returncode == 0:
                found = encoder
                break
        except (OSError, subprocess.SubprocessError):
            continue
    _HARDWARE_CACHE[key] = found
    return found


def safe_thread_count(parallel: int = 1) -> int:
    """Leave headroom so a weak PC stays usable; never choke every core."""
    cores = os.cpu_count() or 2
    per_job = max(1, (cores - 1) // max(1, parallel)) if cores > 2 else 1
    return per_job


def build_compress_command(
    req: CompressRequest,
    ffmpeg: Path,
    duration_seconds: float | None,
    planned_output: Path | None = None,
) -> tuple[list[str], Path]:
    source = validate_video_file(str(req.source))
    output_dir = ensure_output_dir(str(req.output_dir))
    if req.preset not in CRF_PRESETS or req.max_height_label not in HEIGHT_PRESETS or req.speed not in SPEED_PRESETS:
        raise NazzelError("اختيار الضغط أو الدقة غير معروف.")
    output = planned_output.resolve() if planned_output is not None else unique_path(
        output_dir / f"{source.stem}_compressed.mp4"
    )
    if output.parent != output_dir:
        raise NazzelError("ملف الإخراج لازم يكون داخل مجلد الحفظ المختار.")
    if output == source:
        raise NazzelError("ملف الإخراج لا يمكن أن يكون هو الملف الأصلي.")
    if output.exists():
        raise NazzelError(f"ملف الإخراج موجود بالفعل ولن نكتب فوقه: {output.name}")

    command = [str(ffmpeg), "-hide_banner", "-nostdin", "-n", "-i", str(source)]
    max_height = HEIGHT_PRESETS[req.max_height_label]
    if max_height:
        # الرقم يحدد الضلع القصير: 720x1280 عند 360p تصبح 360x640،
        # لا 202x360، بينما يبقى الفيديو الأفقي محدود الارتفاع كالمعتاد.
        command += [
            "-vf",
            (
                f"scale=w='if(gt(iw,ih),-2,min(iw,{max_height}))'"
                f":h='if(gt(iw,ih),min(ih,{max_height}),-2)'"
            ),
        ]
    encoder = req.encoder if req.encoder in {"libx264", "h264_nvenc", "h264_qsv", "h264_amf"} else "libx264"
    if encoder == "h264_nvenc":
        preset = {"سريع": "p2", "متوازن": "p4", "أصغر حجم": "p6"}[req.speed]
        command += ["-map", "0:v:0", "-map", "0:a?", "-c:v", encoder, "-preset", preset, "-tune", "hq"]
    elif encoder == "h264_qsv":
        preset = {"سريع": "veryfast", "متوازن": "fast", "أصغر حجم": "medium"}[req.speed]
        command += ["-map", "0:v:0", "-map", "0:a?", "-c:v", encoder, "-preset", preset]
    elif encoder == "h264_amf":
        quality = {"سريع": "speed", "متوازن": "balanced", "أصغر حجم": "quality"}[req.speed]
        command += ["-map", "0:v:0", "-map", "0:a?", "-c:v", encoder, "-quality", quality]
    else:
        command += ["-map", "0:v:0", "-map", "0:a?", "-c:v", "libx264",
                    "-preset", SPEED_PRESETS[req.speed], "-threads", str(safe_thread_count())]

    if req.target_mb is not None:
        if req.target_mb <= 0:
            raise NazzelError("الحجم المستهدف لازم يكون أكبر من صفر.")
        if not duration_seconds or duration_seconds <= 0:
            raise NazzelError("لا يمكن حساب الحجم المستهدف لأن مدة الفيديو غير معروفة؛ اختر جودة بدلًا منه.")
        total_kbps = (req.target_mb * 8 * 1024) / duration_seconds
        video_kbps = max(100, int(total_kbps - 128))
        command += ["-b:v", f"{video_kbps}k", "-maxrate", f"{video_kbps}k",
                    "-bufsize", f"{video_kbps * 2}k"]
    elif encoder == "h264_nvenc":
        cap = planned_video_kbps(source.stat().st_size, duration_seconds, req.max_height_label, req.preset)
        command += ["-rc", "vbr", "-cq", str(CRF_PRESETS[req.preset]), "-b:v", f"{cap}k",
                    "-maxrate", f"{cap}k", "-bufsize", f"{cap * 2}k"]
    elif encoder in {"h264_qsv", "h264_amf"}:
        # GPU encoders need the same bitrate ceiling as libx264/NVENC;
        # quality-only QSV/AMF overshot the estimate by ~40MB on a fast PC.
        cap = planned_video_kbps(source.stat().st_size, duration_seconds, req.max_height_label, req.preset)
        if encoder == "h264_qsv":
            command += ["-global_quality", str(CRF_PRESETS[req.preset])]
        else:
            command += ["-rc", "cqp", "-qp_i", str(CRF_PRESETS[req.preset]),
                        "-qp_p", str(CRF_PRESETS[req.preset])]
        command += ["-b:v", f"{cap}k", "-maxrate", f"{cap}k", "-bufsize", f"{cap * 2}k"]
    else:
        cap = planned_video_kbps(source.stat().st_size, duration_seconds, req.max_height_label, req.preset)
        command += ["-crf", str(CRF_PRESETS[req.preset]),
                    "-maxrate", f"{cap}k", "-bufsize", f"{cap * 2}k"]

    command += [
        "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart",
        "-progress", "pipe:1", "-nostats", "--", str(output),
    ]
    return command, output


RESOLUTION_BITRATE_KBPS = {360: 650, 480: 1000, 720: 2000, 1080: 4000}

def planned_video_kbps(source_bytes: int, duration: float | None, max_height_label: str, preset: str) -> int | None:
    """Cap output bitrate by resolution AND source efficiency.

    CRF alone on an already-efficient 155MB episode can re-encode at a
    similar bitrate (155 -> 134MB, barely saving). The cap forces a real
    saving: at most the resolution budget, and at most a fraction of the
    source bitrate depending on preset."""
    cap = RESOLUTION_BITRATE_KBPS.get(HEIGHT_PRESETS.get(max_height_label) or 720, 2000)
    factor = {"جودة عالية": 0.8, "متوازن": 0.6, "حجم أصغر": 0.45, "أصغر حجم": 0.35}.get(preset, 0.6)
    if duration and duration > 0 and source_bytes > 0:
        source_kbps = source_bytes * 8 / duration / 1000
        cap = min(cap, int(source_kbps * factor))
    return max(150, int(cap))


def estimate_compress_bytes(
    source_bytes: int,
    duration: float | None,
    max_height_label: str,
    preset: str,
    speed: str = "سريع",
    target_mb: float | None = None,
) -> int | None:
    """Calibrated estimate with an honest safety margin.

    Real case (153.5MB, balanced quality, smallest speed, 480p): the old
    estimate said 89.9MB and the result was 99.2MB. The encoder runs close
    to its planned bitrate cap, so estimate from that cap with speed and
    resolution utilisation, then add 8% instead of promising the low end."""
    if target_mb is not None:
        if target_mb <= 0:
            return None
        return int(target_mb * 1024 * 1024)
    if not duration or duration <= 0 or source_bytes <= 0:
        return None
    cap = planned_video_kbps(source_bytes, duration, max_height_label, preset)
    if cap is None:
        return None
    speed_util = {"سريع": 0.80, "متوازن": 0.90, "أصغر حجم": 0.95}.get(speed, 0.85)
    height = HEIGHT_PRESETS.get(max_height_label)
    resolution_util = {360: 0.85, 480: 0.95, 720: 1.0, 1080: 1.0}.get(height or 1080, 1.0)
    kbps = max(120.0, cap * speed_util * resolution_util)
    audio = 64 if kbps < 400 else 96 if kbps < 800 else 128
    cap_total_kbps = kbps + audio
    # Already-efficient long episodes: Hossam's 46-minute, 153.5MB file
    # (466 kbps source) came out at 99.2MB (288 kbps total), far below a
    # cap-only estimate. Bound the estimate by a source-efficiency model
    # as well and take the lower, more honest of the two.
    source_total_kbps = source_bytes * 8 / duration / 1000
    quality_factor = {"جودة عالية": 0.80, "متوازن": 0.62, "حجم أصغر": 0.50, "أصغر حجم": 0.40}.get(preset, 0.62)
    speed_factor = {"سريع": 0.95, "متوازن": 1.0, "أصغر حجم": 1.02}.get(speed, 1.0)
    source_model_kbps = source_total_kbps * quality_factor * resolution_util * speed_factor
    total_kbps = min(cap_total_kbps, source_model_kbps)
    return int(total_kbps * 1000 / 8 * duration * 1.03)


def estimate_time_range_seconds(duration: float | None, speed: str) -> tuple[float, float] | None:
    """Conservative wall-time range from measured laptop ratios.

    Antigravity's 120s clip was slower per minute (short-clip overhead),
    while Hossam's real 46-minute episode in smallest mode took 12.3
    minutes (3.7x). The range is calibrated to long episodes and still
    warns that smallest is the slow choice."""
    if not duration or duration <= 0:
        return None
    factors = {
        "سريع": (8.0, 4.0),
        "متوازن": (6.0, 3.0),
        "أصغر حجم": (5.0, 2.5),
    }.get(speed, (6.0, 3.0))
    return duration / factors[0], duration / factors[1]


def format_minutes_range(low_seconds: float, high_seconds: float) -> str:
    low = max(0.1, low_seconds / 60)
    high = max(low, high_seconds / 60)
    return f"{low:.1f}–{high:.1f} دقيقة"

def parse_target_mb(raw: str) -> float | None:
    """Return None for blank, raise NazzelError for an invalid target."""
    text = (raw or "").strip().replace(",", ".")
    if not text:
        return None
    try:
        value = float(text)
    except ValueError as exc:
        raise NazzelError("الحجم المستهدف لازم يكون رقمًا بالم MB، مثل 50.") from exc
    if value <= 0:
        raise NazzelError("الحجم المستهدف لازم يكون أكبر من صفر.")
    return value


def saving_warning(source_bytes: int, estimated: int | None) -> str:
    if not estimated or source_bytes <= 0:
        return ""
    saving = 100 - estimated * 100 / source_bytes
    if saving < 20:
        return (f"تنبيه: التوفير المتوقع ضعيف ({saving:.0f}% فقط) لأن الملف مضغوط أصلًا بكفاءة. "
                "جرّب 360p أو حجمًا مستهدفًا أصغر أو وضع «أصغر حجم».")
    return f"التوفير المتوقع حوالي {saving:.0f}%."

def human_size(size: int) -> str:
    value = float(size)
    for unit in ("B", "KB", "MB", "GB"):
        if value < 1024 or unit == "GB":
            return f"{value:.1f} {unit}"
        value /= 1024
    return f"{value:.1f} GB"



@dataclass
class BatchCompressItem:
    source: Path
    output: Path
    source_size: int
    status: str = "pending"  # pending/running/success/failed/skipped/cancelled
    message: str = ""
    output_size: int | None = None
    elapsed_seconds: float | None = None
    quality_label: str = ""


def _natural_sort_key(path: Path) -> tuple[object, ...]:
    return tuple(
        int(part) if part.isdigit() else part.lower()
        for part in re.split(r"(\d+)", path.name)
    )


def collect_video_files(raw_paths: list[str | Path]) -> list[Path]:
    """Validate, de-duplicate and naturally sort explicitly selected videos."""
    found: dict[Path, Path] = {}
    for raw in raw_paths:
        path = validate_video_file(str(raw))
        found[path] = path
    return sorted(found.values(), key=_natural_sort_key)


def collect_folder_videos(raw_folder: str | Path, recursive: bool = False) -> list[Path]:
    """Collect supported videos inside an episodes folder."""
    folder = Path(str(raw_folder)).expanduser()
    if not folder.is_dir():
        raise NazzelError("اختر مجلد حلقات موجودًا على الجهاز.")
    iterator = folder.rglob("*") if recursive else folder.iterdir()
    candidates = [
        child
        for child in iterator
        if child.is_file()
        and child.suffix.lower() in VIDEO_EXTENSIONS
        and not child.stem.lower().endswith("_compressed")
    ]
    if not candidates:
        raise NazzelError("المجلد لا يحتوي ملفات فيديو مدعومة مباشرة بداخله.")
    return collect_video_files(candidates)


def plan_batch_outputs(sources: list[Path], output_dir: Path, preserve_base: Path | None = None) -> list[BatchCompressItem]:
    """Reserve one separate, non-overwriting output path per source."""
    output_dir = ensure_output_dir(str(output_dir))
    reserved: set[Path] = set()
    items: list[BatchCompressItem] = []
    for source in sources:
        source = validate_video_file(str(source))
        rel_parent = Path()
        if preserve_base is not None:
            try:
                rel_parent = source.resolve().parent.relative_to(preserve_base.resolve())
            except ValueError:
                rel_parent = Path()
        target_dir = output_dir / rel_parent
        target_dir.mkdir(parents=True, exist_ok=True)
        candidate = target_dir / f"{source.stem}_compressed.mp4"
        number = 2
        while candidate.resolve() in reserved or candidate.exists() or candidate.resolve() == source:
            candidate = target_dir / f"{source.stem}_compressed ({number}).mp4"
            number += 1
            if number >= 10000:
                raise NazzelError("يوجد عدد كبير جدًا من ملفات الإخراج بنفس الاسم.")
        output = candidate.resolve()
        reserved.add(output)
        items.append(
            BatchCompressItem(
                source=source,
                output=output,
                source_size=source.stat().st_size,
            )
        )
    return items


def format_batch_report(items: list[BatchCompressItem]) -> str:
    success = [item for item in items if item.status == "success"]
    failed = [item for item in items if item.status == "failed"]
    skipped = [item for item in items if item.status == "skipped"]
    cancelled = [item for item in items if item.status == "cancelled"]
    before = sum(item.source_size for item in success)
    after = sum(item.output_size or 0 for item in success)
    lines = [
        "تقرير ضغط المجموعة",
        f"النتيجة: نجح {len(success)} من {len(items)}، فشل {len(failed)}، "
        f"تخطي {len(skipped)}، إلغاء {len(cancelled)}.",
    ]
    if success:
        saved = before - after
        percent = (saved / before * 100) if before else 0
        lines.append(f"الحجم قبل: {human_size(before)}")
        lines.append(f"الحجم بعد: {human_size(after)}")
        lines.append(f"التوفير: {human_size(max(saved, 0))} ({percent:.1f}%)")
    for item in success:
        saved_pct = (100 - (item.output_size or 0) * 100 / item.source_size) if item.source_size else 0
        lines.append(f"الملف: {item.source.name}")
        lines.append(
            f"  الحجم: {human_size(item.source_size)} ← {human_size(item.output_size or 0)}، "
            f"التوفير {saved_pct:.1f}%")
        parts = (item.quality_label or "").split("/")
        if len(parts) == 4:
            lines.append(
                f"  الإعدادات: الجودة {parts[0]}، الدقة {parts[1]}، "
                f"السرعة {parts[2]}، المشفر {parts[3]}")
        elif item.quality_label:
            lines.append(f"  الإعدادات: {item.quality_label}")
        if item.elapsed_seconds is not None:
            lines.append(
                f"  الوقت: {item.elapsed_seconds / 60:.1f} دقيقة "
                f"({item.elapsed_seconds:.1f} ثانية)")
    total_time = sum(item.elapsed_seconds or 0 for item in success)
    if success:
        lines.append(f"إجمالي وقت الضغط الناجح: {total_time / 60:.1f} دقيقة.")
    for item in failed:
        lines.append(f"فشل وتخطيناه: {item.source.name} — {item.message or 'راجع السجل'}")
    for item in skipped:
        lines.append(f"لم يبدأ: {item.source.name}")
    for item in cancelled:
        lines.append(f"اتلغى أثناء ضغطه: {item.source.name}")
    lines.append("الأصول لم تُحذف ولم تُستبدل، وكل ناتج في ملف منفصل.")
    return "\n".join(lines)


def is_telegram_url(url: str) -> bool:
    try:
        host = (urlsplit(url).hostname or "").rstrip(".").lower()
    except Exception:
        return False
    return host in TELEGRAM_HOSTS or host == "web.telegram.org"


def snapshot_output_files(output_dir: Path) -> dict[Path, tuple[int, int]]:
    snapshot: dict[Path, tuple[int, int]] = {}
    try:
        children = list(output_dir.iterdir())
    except OSError:
        return snapshot
    for child in children:
        try:
            if child.is_file():
                stat = child.stat()
                snapshot[child.resolve()] = (stat.st_size, stat.st_mtime_ns)
        except OSError:
            continue
    return snapshot


def changed_download_files(
    output_dir: Path, before: dict[Path, tuple[int, int]]
) -> list[Path]:
    changed: list[Path] = []
    for path, state in snapshot_output_files(output_dir).items():
        if path.suffix.lower() not in DOWNLOAD_EXTENSIONS:
            continue
        if state[0] <= 0:
            continue
        if before.get(path) != state:
            changed.append(path)
    return sorted(changed, key=lambda item: item.stat().st_mtime_ns if item.exists() else 0)


def already_downloaded_file(lines: list[str]) -> Path | None:
    for line in reversed(lines):
        match = re.search(r"\[download\]\s+(.+?)\s+has already been downloaded", line)
        if not match:
            continue
        candidate = Path(match.group(1).strip().strip('"'))
        try:
            if candidate.is_file() and candidate.stat().st_size > 0:
                return candidate.resolve()
        except OSError:
            continue
    return None


def no_download_message(url: str, lines: list[str]) -> str:
    returned_nothing = any("returned nothing" in line.lower() for line in lines)
    if is_telegram_url(url):
        detail = "تيليجرام لم يعرض رابط فيديو قابلًا للتنزيل في صفحة المعاينة العامة"
        if returned_nothing:
            detail += " (returned nothing)"
        return (
            f"ما نزلش ملف: {detail}. السبب غالبًا أن الفيديو أكبر من حد معاينة الويب "
            "(حوالي 20MB)، أو مرفق كملف Document، أو القناة مانعة الحفظ/محمية أو خاصة. "
            "الحل الآمن: نزّل الفيديو من تطبيق تيليجرام نفسه، وبعدها اضغطه محليًا من تبويب «ضغط فيديو»؛ "
            "نزّل لن يطلب حساب تيليجرام ولن يتجاوز الحماية."
        )
    if returned_nothing:
        return (
            "ما نزلش ملف: أداة التنزيل لم تجد وسائط قابلة للتنزيل في الرابط (returned nothing). "
            "تأكد أن الرابط لمنشور عام فيه فيديو أو صوت، وليس صفحة محمية أو ملفًا مرفقًا فقط."
        )
    return (
        "ما نزلش ملف رغم أن أداة التنزيل انتهت دون رمز خطأ. "
        "تأكد أن الرابط عام وفيه وسائط قابلة للتنزيل، ثم جرّب رابط المنشور المباشر."
    )


def classify_download_result(
    code: int,
    cancelled: bool,
    url: str,
    output_dir: Path,
    before: dict[Path, tuple[int, int]],
    lines: list[str],
) -> tuple[bool, str, Path | None]:
    """Return (success, Arabic message, saved file) without false success."""
    if cancelled:
        return False, "اتلغت العملية بطلبك", None
    changed = changed_download_files(output_dir, before)
    saved = changed[-1] if changed else already_downloaded_file(lines)
    if code == 0 and saved is not None:
        return True, f"خلص التنزيل بنجاح: {saved.name} ({human_size(saved.stat().st_size)})", saved
    if code == 0:
        return False, no_download_message(url, lines), None
    if any("returned nothing" in line.lower() for line in lines):
        return False, no_download_message(url, lines), None
    return False, f"الأداة وقفت برمز {code}; راجع السجل", None


@dataclass
class DownloadBatchItem:
    url: str
    status: str = "pending"  # pending/running/success/failed/skipped/cancelled
    message: str = ""
    output: Path | None = None
    output_size: int | None = None


def parse_download_urls(text: str) -> list[DownloadBatchItem]:
    """Parse one URL per line (spaces/commas also split), de-duplicated.

    Invalid lines stay in the queue as failed items so the user sees exactly
    which link was skipped and why, instead of the whole batch refusing.
    """
    items: list[DownloadBatchItem] = []
    seen: set[str] = set()
    uncommented = "\n".join(
        line for line in (text or "").splitlines() if not line.strip().startswith("#")
    )
    for token in re.split(r"[\s,;]+", uncommented):
        raw = token.strip().strip("<>\"'")
        if not raw or raw.startswith("#"):
            continue
        try:
            url = validate_url(raw)
        except NazzelError as exc:
            key = f"invalid:{raw.lower()}"
            if key in seen:
                continue
            seen.add(key)
            items.append(DownloadBatchItem(url=raw, status="failed", message=str(exc)))
            continue
        if url in seen:
            continue
        seen.add(url)
        items.append(DownloadBatchItem(url=url))
    return items


def read_urls_file(raw_path: str | Path) -> str:
    path = Path(str(raw_path)).expanduser()
    if not path.is_file():
        raise NazzelError("اختر ملفًا نصيًا موجودًا فيه الروابط.")
    if path.stat().st_size > 1024 * 1024:
        raise NazzelError("ملف الروابط أكبر من 1MB؛ قسّمه أو الصق الروابط مباشرة.")
    return path.read_text(encoding="utf-8-sig", errors="replace")


def format_download_report(items: list[DownloadBatchItem], quality: str) -> str:
    success = [item for item in items if item.status == "success"]
    failed = [item for item in items if item.status == "failed"]
    skipped = [item for item in items if item.status == "skipped"]
    cancelled = [item for item in items if item.status == "cancelled"]
    total = sum(item.output_size or 0 for item in success)
    lines = [
        (
            f"تقرير تنزيل المجموعة ({quality}): نجح {len(success)} من {len(items)}، "
            f"فشل {len(failed)}، تخطي {len(skipped)}، إلغاء {len(cancelled)}."
        )
    ]
    if success:
        lines.append(f"الحجم الكلي للناجح {human_size(total)}.")
    for item in success:
        lines.append(f"نجح: {item.output.name if item.output else redact_url(item.url)}")
    for item in failed:
        lines.append(f"فشل وتخطيناه: {redact_url(item.url)} — {item.message or 'راجع السجل'}")
    for item in skipped:
        lines.append(f"لم يبدأ: {redact_url(item.url)}")
    for item in cancelled:
        lines.append(f"اتلغى أثناء تنزيله: {redact_url(item.url)}")
    return "\n".join(lines)


def estimate_info_size(info: dict) -> int | None:
    """Best honest size estimate from yt-dlp JSON (None when unknown)."""
    entries = info.get("entries") if isinstance(info, dict) else None
    if isinstance(entries, list) and entries:
        sizes = [estimate_info_size(e) for e in entries if isinstance(e, dict)]
        known = [x for x in sizes if x]
        return sum(known) if known and len(known) == len(sizes) else (sum(known) or None)
    for key in ("filesize", "filesize_approx"):
        value = info.get(key) if isinstance(info, dict) else None
        if isinstance(value, (int, float)) and value > 0:
            return int(value)
    requested = info.get("requested_downloads") or info.get("requested_formats") or []
    total = 0
    for fmt in requested if isinstance(requested, list) else []:
        if isinstance(fmt, dict):
            size = fmt.get("filesize") or fmt.get("filesize_approx")
            if isinstance(size, (int, float)) and size > 0:
                total += int(size)
    if total:
        return total
    duration = info.get("duration") if isinstance(info, dict) else None
    tbr = info.get("tbr") if isinstance(info, dict) else None
    if isinstance(duration, (int, float)) and isinstance(tbr, (int, float)) and duration > 0 and tbr > 0:
        return int(duration * tbr * 1000 / 8)
    return None


def budget_status(total_bytes: int | None, budget_mb: float | None, unknown: int = 0) -> str:
    if budget_mb is None or budget_mb <= 0:
        return "من غير ميزانية بيانات محددة."
    budget = budget_mb * 1024 * 1024
    if total_bytes is None:
        return f"الحجم غير مؤكد، والميزانية {budget_mb:g} MB — راجع قبل البدء."
    if total_bytes > budget:
        return f"التقدير {human_size(total_bytes)} يتجاوز ميزانية {budget_mb:g} MB."
    note = f" وفيه {unknown} رابط حجمه غير معروف" if unknown else ""
    return f"التقدير {human_size(total_bytes)} داخل ميزانية {budget_mb:g} MB{note}."


def parse_version(text: str) -> tuple[int, ...]:
    return tuple(int(x) for x in re.findall(r"\d+", text or "")[:3]) or (0,)


def latest_desktop_release(releases: list[dict]) -> dict | None:
    candidates = []
    for rel in releases if isinstance(releases, list) else []:
        tag = str(rel.get("tag_name") or "")
        if tag.startswith("desktop-v"):
            candidates.append((parse_version(tag), rel))
    return max(candidates, key=lambda x: x[0])[1] if candidates else None


def history_path() -> Path:
    return app_base_dir() / "nazzel-history.jsonl"


def append_history(kind: str, title: str, detail: str = "") -> None:
    try:
        record = {"time": time.strftime("%Y-%m-%d %H:%M"), "kind": kind, "title": title, "detail": detail}
        with history_path().open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
    except OSError:
        pass


def queue_state_path() -> Path:
    return app_base_dir() / "nazzel-queue-state.json"


def save_queue_state(state: dict) -> None:
    try:
        queue_state_path().write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
    except OSError:
        pass


def load_queue_state() -> dict:
    try:
        data = json.loads(queue_state_path().read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def search_history(query: str = "", limit: int = 200) -> list[dict]:
    try:
        lines = history_path().read_text(encoding="utf-8", errors="replace").splitlines()[-1000:]
    except OSError:
        return []
    records = []
    for line in reversed(lines):
        try:
            rec = json.loads(line)
        except ValueError:
            continue
        haystack = f"{rec.get('kind','')} {rec.get('title','')} {rec.get('detail','')}".lower()
        if not query.strip() or query.strip().lower() in haystack:
            records.append(rec)
        if len(records) >= limit:
            break
    return records


def find_duplicate_files(paths: list[Path]) -> list[Path]:
    seen: dict[tuple[str, int], Path] = {}
    duplicates: list[Path] = []
    for path in paths:
        try:
            key = (path.name.lower(), path.stat().st_size)
        except OSError:
            continue
        if key in seen:
            duplicates.append(path)
        else:
            seen[key] = path
    return duplicates


class WatchFolderTracker:
    """Detect newly finished videos in a folder without re-queueing them.

    Files already present when watching starts are the baseline and are
    never queued. A new video is ready only after its size and mtime stay
    identical across ``stable_polls`` consecutive polls, so a download that
    is still being written is not compressed half-finished. Compressed
    outputs (``_compressed``) and anything inside the output folder are
    ignored, and each path is queued at most once.
    """

    def __init__(self, folder: Path, output_dir: Path, stable_polls: int = 2) -> None:
        self.folder = folder.resolve()
        self.output_dir = output_dir.resolve()
        self.stable_polls = max(2, stable_polls)
        self.baseline: set[Path] = set(self._videos())
        self.candidates: dict[Path, tuple[int, int, int]] = {}
        self.queued: set[Path] = set()

    def _videos(self) -> dict[Path, tuple[int, int]]:
        found: dict[Path, tuple[int, int]] = {}
        try:
            children = list(self.folder.iterdir())
        except OSError:
            return found
        for child in children:
            try:
                if not child.is_file() or child.suffix.lower() not in VIDEO_EXTENSIONS:
                    continue
                if child.stem.lower().endswith("_compressed"):
                    continue
                resolved = child.resolve()
                if resolved.parent == self.output_dir:
                    continue
                stat = child.stat()
                if stat.st_size > 0:
                    found[resolved] = (stat.st_size, stat.st_mtime_ns)
            except OSError:
                continue
        return found

    def poll(self) -> list[Path]:
        current = self._videos()
        ready: list[Path] = []
        for path, state in current.items():
            if path in self.baseline or path in self.queued:
                continue
            previous = self.candidates.get(path)
            if previous is not None and previous[:2] == state:
                count = previous[2] + 1
            else:
                count = 1
            self.candidates[path] = (state[0], state[1], count)
            if count >= self.stable_polls:
                self.queued.add(path)
                ready.append(path)
        for path in list(self.candidates):
            if path not in current:
                del self.candidates[path]
        return sorted(ready, key=_natural_sort_key)


def format_eta(seconds: float | None) -> str:
    if seconds is None or seconds < 0:
        return "الوقت المتبقي غير مؤكد بعد"
    seconds = int(seconds)
    if seconds < 60:
        return f"متبقي حوالي {seconds} ثانية"
    return f"متبقي حوالي {seconds // 60} دقيقة و{seconds % 60} ثانية"


def parse_ffmpeg_speed(line: str) -> float | None:
    match = re.search(r"speed=\s*([0-9.]+)x", line)
    return float(match.group(1)) if match else None


def parse_download_percent(line: str) -> float | None:
    match = re.search(r"\[download\]\s+(\d+(?:\.\d+)?)%", line)
    return float(match.group(1)) if match else None


# ----------------------------- واجهة المستخدم -----------------------------
# هوية «نزّل»: مكتبة حلقات دافئة — ورق كريمي، شريط جانبي بترولي عميق،
# نحاسي واحد للفعل الأساسي، بطاقات بيضاء مدوّرة وشرائح اختيار واضحة.
try:
    import tkinter as tk
    from tkinter import filedialog, messagebox
    import customtkinter as ctk
except Exception:  # pragma: no cover - بيئة بلا واجهة
    tk = None  # type: ignore[assignment]
    ctk = None  # type: ignore[assignment]


class NazzelApp:
    PAPER = "#f6f1e7"
    CARD = "#fffdf8"
    CARD_EDGE = "#e7dcc8"
    SIDEBAR = "#0d2f33"
    SIDEBAR_2 = "#144047"
    INK = "#17333a"
    MUTED = "#6d7a74"
    ACCENT = "#c96f2e"
    ACCENT_HOVER = "#b25f24"
    ACCENT_SOFT = "#f7e3cf"
    TEAL = "#17705f"
    TEAL_SOFT = "#dcefe6"
    DANGER = "#b3382c"
    FIELD = "#fbf7ee"

    def __init__(self, root) -> None:
        self.root = root
        self.process: subprocess.Popen[str] | None = None
        self.events: queue.Queue[tuple[str, object]] = queue.Queue()
        self.current_output: Path | None = None
        self.source_size: int | None = None
        self.cancelled = False
        self.download_url = ""
        self.download_output_dir: Path | None = None
        self.download_before: dict[Path, tuple[int, int]] = {}
        self.download_lines: list[str] = []
        self.selected_sources: list[Path] = []
        self.batch_items: list[BatchCompressItem] = []
        self.batch_index = 0
        self.batch_active = False
        self.batch_ffmpeg: Path | None = None
        self.batch_preset = "متوازن"
        self.batch_speed = "سريع"
        self.compress_started = 0.0
        self.batch_started = 0.0
        self.last_speed: float | None = None
        self.out_seconds = 0.0
        self.paused = False
        self.paused_at = 0.0
        self.paused_total = 0.0
        self.batch_paused_total = 0.0
        self.subtitle_retried = False
        self.probe_token = 0
        self._estimate_after_id = None
        self._duration_cache: dict[tuple[str, int, int], float | None] = {}
        self.parallel_processes: list = []
        self.item_percents: dict[int, float] = {}
        self.current_encoder = 'libx264'
        self.episode_folder: Path | None = None
        self.hardware_tried = False
        self.estimated_total: int | None = None
        self.estimated_unknown = 0
        self.batch_height = "حتى 720p"
        self.batch_target: float | None = None
        self.compress_duration: float | None = None
        self.download_items: list[DownloadBatchItem] = []
        self.download_index = 0
        self.download_active = False
        self.download_quality = "حتى 720p"
        self.download_yt_dlp: Path | None = None
        self.watch_enabled = False
        self.watch_tracker: WatchFolderTracker | None = None
        self.watch_queue: list[Path] = []
        self.watch_current: Path | None = None
        self.watch_last_poll = 0.0
        self.watch_done = 0
        self.watch_failed = 0
        self.page = "download"
        self._chip_groups: dict[str, list[tuple[str, object]]] = {}

        families = set(tk.font.families(root)) if hasattr(tk, "font") else set()
        self.FONT = next(
            (f for f in ("Segoe UI", "Cairo", "Noto Kufi Arabic", "Noto Sans Arabic")
             if f in families),
            "Segoe UI",
        )

        root.title(f"{APP_NAME} {APP_VERSION}")
        screen_w = max(920, root.winfo_screenwidth() - 60)
        screen_h = max(620, root.winfo_screenheight() - 80)
        win_w = min(1160, screen_w)
        win_h = min(760, screen_h)
        root.geometry(f"{win_w}x{win_h}")
        root.minsize(min(880, screen_w), min(580, screen_h))
        root.configure(fg_color=self.PAPER)

        # Pack sidebar RIGHT first so wide widgets inside main can never push
        # it off-screen, and pack header TOP / status BOTTOM so the progress
        # bar and log box remain visible even on 125%/150% DPI laptops.
        self._build_sidebar(root)
        main = ctk.CTkFrame(root, fg_color=self.PAPER, corner_radius=0)
        main.pack(side="left", fill="both", expand=True)
        self._build_header(main)
        self._build_status(main)

        self.pages = {}
        for name in ("download", "compress", "history"):
            page = ctk.CTkScrollableFrame(
                main, fg_color=self.PAPER, corner_radius=0,
                scrollbar_button_color=self.CARD_EDGE,
                scrollbar_button_hover_color=self.ACCENT_SOFT,
            )
            page.grid_columnconfigure(0, weight=1)
            self.pages[name] = page
        self._build_download_page(self.pages["download"])
        self._build_compress_page(self.pages["compress"])
        self._build_history_page(self.pages["history"])
        self.show_page("download")
        self.refresh_tools_label()
        saved = load_queue_state()
        if saved.get("urls"):
            self.urls_box.insert("1.0", str(saved["urls"]))
            self.refresh_url_count()
            self.set_status("رجعنا قائمة الروابط المحفوظة من آخر مرة. راجعها واضغط ابدأ للاستكمال؛ التنزيل الجزئي هيكمل من مكانه.", "info")
        if saved.get("sources"):
            existing = [Path(x) for x in saved["sources"] if Path(x).is_file()]
            if existing:
                self._set_sources(existing, "قائمة محفوظة")

        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.after(100, self.poll_events)

    # ---------- أدوات بناء صغيرة ----------
    def font(self, size: int, weight: str = "normal"):
        return ctk.CTkFont(family=self.FONT, size=size, weight=weight)

    def label(self, parent, text, size=13, color=None, weight="normal", anchor="e", **kw):
        return ctk.CTkLabel(
            parent, text=rtl_text(text), font=self.font(size, weight),
            text_color=color or self.INK, anchor=anchor, justify="right", **kw,
        )

    def button(self, parent, text, command, primary=False, width=None, height=44, size=14):
        return ctk.CTkButton(
            parent, text=rtl_text(text), command=command, height=height,
            width=width or 140, corner_radius=12,
            font=self.font(size, "bold"),
            fg_color=self.ACCENT if primary else self.CARD,
            hover_color=self.ACCENT_HOVER if primary else self.ACCENT_SOFT,
            text_color="#ffffff" if primary else self.INK,
            border_width=0 if primary else 1,
            border_color=self.CARD_EDGE,
            text_color_disabled="#b9aa93",
        )

    def entry(self, parent, variable, placeholder=""):
        return ctk.CTkEntry(
            parent, textvariable=variable, height=48, corner_radius=12,
            font=self.font(13), fg_color=self.FIELD, border_color=self.CARD_EDGE,
            border_width=1, text_color=self.INK, placeholder_text=placeholder,
            placeholder_text_color=self.MUTED, justify="left",
        )

    def card(self, parent, step, title, subtitle):
        card = ctk.CTkFrame(
            parent, fg_color=self.CARD, corner_radius=20,
            border_width=1, border_color=self.CARD_EDGE,
        )
        card.grid(sticky="ew", pady=(0, 16))
        card.grid_columnconfigure(0, weight=1)
        head = ctk.CTkFrame(card, fg_color="transparent")
        head.grid(row=0, column=0, sticky="ew", padx=24, pady=(20, 4))
        head.grid_columnconfigure(0, weight=1)
        badge = ctk.CTkLabel(
            head, text=step, width=38, height=38, corner_radius=19,
            fg_color=self.ACCENT, text_color="#ffffff", font=self.font(16, "bold"),
        )
        badge.grid(row=0, column=1, rowspan=2, padx=(14, 0))
        self.label(head, title, 19, weight="bold").grid(row=0, column=0, sticky="e")
        self.label(head, subtitle, 12, self.MUTED).grid(row=1, column=0, sticky="e", pady=(2, 0))
        body = ctk.CTkFrame(card, fg_color="transparent")
        body.grid(row=1, column=0, sticky="ew", padx=24, pady=(10, 22))
        body.grid_columnconfigure(0, weight=1)
        return body

    def chips(self, parent, group, options, variable, columns=None):
        """شرائح اختيار: كل خيار زر واضح، والمختار نحاسي ممتلئ."""
        frame = ctk.CTkFrame(parent, fg_color="transparent")
        frame.grid(sticky="ew")
        cols = columns or len(options)
        for i in range(cols):
            frame.grid_columnconfigure(i, weight=1, uniform=group)
        buttons = []
        # RTL: أول خيار أقصى اليمين
        for index, option in enumerate(options):
            row, col_from_right = divmod(index, cols)
            col = cols - 1 - col_from_right
            btn = ctk.CTkButton(
                frame, text=rtl_text(option), height=44, corner_radius=12,
                font=self.font(13, "bold"),
                command=lambda o=option: self._pick_chip(group, variable, o),
            )
            btn.grid(row=row, column=col, sticky="ew",
                     padx=(0 if col == 0 else 6, 0), pady=(0, 6))
            buttons.append((option, btn))
        self._chip_groups[group] = buttons
        self._paint_chips(group, variable.get())
        return frame

    def _pick_chip(self, group, variable, option):
        variable.set(option)
        self._paint_chips(group, option)
        if group == "speed" and hasattr(self, "speed_note_label"):
            self.speed_note_label.configure(text=rtl_text(SPEED_NOTES.get(option, "")))
        if group == "parallel" and hasattr(self, "parallel_note_label"):
            self.parallel_note_label.configure(text=rtl_text(PARALLEL_NOTES.get(option, "")))

    def _paint_chips(self, group, selected):
        for option, btn in self._chip_groups.get(group, []):
            if option == selected:
                btn.configure(fg_color=self.ACCENT, hover_color=self.ACCENT_HOVER,
                              text_color="#ffffff", border_width=0)
            else:
                btn.configure(fg_color=self.FIELD, hover_color=self.ACCENT_SOFT,
                              text_color=self.INK, border_width=1,
                              border_color=self.CARD_EDGE)

    # ---------- الهيكل ----------
    def _build_sidebar(self, root):
        side = ctk.CTkFrame(root, fg_color=self.SIDEBAR, corner_radius=0, width=212)
        side.pack(side="right", fill="y")
        side.pack_propagate(False)
        side.grid_propagate(False)
        side.grid_columnconfigure(0, weight=1)
        side.grid_rowconfigure(7, weight=1)

        mark = ctk.CTkLabel(
            side, text="↓", width=52, height=52, corner_radius=16,
            fg_color=self.ACCENT, text_color="#ffffff", font=self.font(26, "bold"),
        )
        mark.grid(row=0, column=0, sticky="e", padx=20, pady=(22, 8))
        self.label(side, "نزّل", 30, "#ffffff", "bold").grid(
            row=1, column=0, sticky="e", padx=20)
        self.label(
            side, "نزّل واضغط حلقاتك\nعلى جهازك، بلا حساب", 12, "#a8c4bd",
        ).grid(row=2, column=0, sticky="e", padx=20, pady=(2, 22))

        self.nav_buttons = {}
        for row, (name, text, hint) in enumerate((
            ("download", "تنزيل الروابط", "رابط أو مجموعة كاملة"),
            ("compress", "ضغط الحلقات", "ملف أو مجلد أو تلقائي"),
            ("history", "السجل", "بحث في العمليات السابقة"),
        ), start=3):
            btn = ctk.CTkButton(
                side, text=rtl_text(text), height=50, corner_radius=14, anchor="e",
                font=self.font(15, "bold"),
                command=lambda n=name: self.show_page(n),
            )
            btn.grid(row=row, column=0, sticky="ew", padx=14, pady=(0, 10))
            self.nav_buttons[name] = btn

        foot = ctk.CTkFrame(side, fg_color=self.SIDEBAR_2, corner_radius=14)
        foot.grid(row=8, column=0, sticky="ew", padx=14, pady=(0, 16))
        self.tools_label = self.label(foot, "", 12, "#cfe3dc", "bold")
        self.tools_label.grid(row=0, column=0, sticky="ew", padx=14, pady=(12, 2))
        self.label(foot, f"الإصدار {APP_VERSION}", 11, "#8fb3aa").grid(
            row=1, column=0, sticky="e", padx=14, pady=(0, 6))
        self.update_button = self.button(foot, "فحص التحديث", self.check_update, height=38, size=12)
        self.update_button.grid(row=2, column=0, sticky="ew", padx=14, pady=(0, 12))

    def _build_header(self, main):
        head = ctk.CTkFrame(main, fg_color="transparent")
        head.pack(side="top", fill="x", padx=22, pady=(14, 6))
        head.grid_columnconfigure(0, weight=1)
        self.page_title = self.label(head, "", 24, weight="bold")
        self.page_title.grid(row=0, column=0, sticky="e")
        self.page_subtitle = self.label(head, "", 12, self.MUTED)
        self.page_subtitle.grid(row=1, column=0, sticky="e", pady=(2, 0))

    def show_page(self, name):
        self.page = name
        for page_name, page in self.pages.items():
            if page_name == name:
                page.pack(fill="both", expand=True, padx=(18, 8), pady=(2, 4))
            else:
                page.pack_forget()
        titles = {
            "download": ("تنزيل الروابط", "رابط واحد أو مجموعة كاملة بجودة واحدة، وسيب الباقي على نزّل."),
            "compress": ("ضغط الحلقات", "حلقة أو مجلد كامل أو ضغط تلقائي — الأصل لا يُمس أبدًا."),
            "history": ("السجل", "كل تنزيل وضغط سابق، قابل للبحث."),
        }
        title, subtitle = titles[name]
        self.page_title.configure(text=rtl_text(title))
        self.page_subtitle.configure(text=rtl_text(subtitle))
        for nav_name, btn in self.nav_buttons.items():
            if nav_name == name:
                btn.configure(fg_color=self.ACCENT, hover_color=self.ACCENT_HOVER,
                              text_color="#ffffff")
            else:
                btn.configure(fg_color="transparent", hover_color=self.SIDEBAR_2,
                              text_color="#d7e6e0")

    def _build_status(self, main):
        card = ctk.CTkFrame(
            main, fg_color=self.SIDEBAR, corner_radius=16,
        )
        card.pack(side="bottom", fill="x", padx=18, pady=(4, 12))
        card.grid_columnconfigure(0, weight=1)
        top = ctk.CTkFrame(card, fg_color="transparent")
        top.grid(row=0, column=0, sticky="ew", padx=18, pady=(10, 2))
        top.grid_columnconfigure(0, weight=1)
        self.progress_text = self.label(top, "جاهز", 12, "#f0b27a", "bold", anchor="w")
        self.progress_text.grid(row=0, column=0, sticky="w")
        self.label(top, "الحالة الآن", 12, "#8fb3aa", "bold").grid(row=0, column=1, sticky="e")
        self.status_label = self.label(
            card, "ابدأ من الخطوة رقم ١ في الأعلى.", 14, "#ffffff", "bold",
            wraplength=680,
        )
        self.status_label.grid(row=1, column=0, sticky="e", padx=18, pady=(0, 6))
        self.progress = ctk.CTkProgressBar(
            card, height=10, corner_radius=5, fg_color=self.SIDEBAR_2,
            progress_color=self.ACCENT, mode="determinate",
        )
        self.progress.set(0)
        self.progress.grid(row=2, column=0, sticky="ew", padx=18)
        self.label(card, "السجل والتقرير", 11, "#8fb3aa", "bold").grid(
            row=3, column=0, sticky="e", padx=18, pady=(8, 3))
        self.log = ctk.CTkTextbox(
            card, height=68, corner_radius=10, font=self.font(11),
            fg_color="#0a262a", text_color="#d7e6e0", border_width=0,
            scrollbar_button_color=self.SIDEBAR_2,
        )
        self.log.grid(row=4, column=0, sticky="ew", padx=18, pady=(0, 12))
        self.log._textbox.tag_configure("rtl", justify="right")
        self.log.configure(state="disabled")

    # ---------- الصفحات ----------
    def _build_download_page(self, page):
        body = self.card(
            page, "١", "الصق رابطًا أو مجموعة روابط",
            "رابط في كل سطر. التكرار يتشال تلقائيًا، والروابط الخاصة والدعوة تُرفض لحمايتك.",
        )
        self.urls_box = ctk.CTkTextbox(
            body, height=104, corner_radius=12, font=self.font(13),
            fg_color=self.FIELD, text_color=self.INK,
            border_width=1, border_color=self.CARD_EDGE,
            scrollbar_button_color=self.CARD_EDGE,
        )
        self.urls_box.grid(sticky="ew")
        self.urls_box.bind("<KeyRelease>", lambda _event: self.refresh_url_count())
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.grid(sticky="ew", pady=(12, 0))
        row.grid_columnconfigure(0, weight=1)
        self.url_count_label = self.label(
            row, "لسه ما فيش روابط — الصق رابطًا واحدًا أو مجموعة كاملة.",
            13, self.TEAL, "bold", anchor="w",
        )
        self.url_count_label.grid(row=0, column=0, sticky="w")
        self.button(row, "مسح", self.clear_urls, width=100, height=44).grid(row=0, column=1)
        self.button(row, "استيراد ملف نصي", self.import_urls_file, width=180, height=44).grid(
            row=0, column=2, padx=(10, 0))
        self.button(row, "لصق الروابط", self.paste_url, width=150, height=44).grid(
            row=0, column=3, padx=(10, 0))
        self.label(body, "قائمة التنزيل وحالة كل رابط", 13, weight="bold").grid(
            sticky="e", pady=(16, 8))
        self.download_list = ctk.CTkTextbox(
            body, height=86, corner_radius=12, font=self.font(12),
            fg_color=self.FIELD, text_color=self.INK,
            border_width=1, border_color=self.CARD_EDGE,
            scrollbar_button_color=self.CARD_EDGE,
        )
        self.download_list.grid(sticky="ew")
        self.download_list.configure(state="disabled")

        body = self.card(
            page, "٢", "اختر الجودة ومكان الحفظ",
            "الجودة الأقل تنزّل أسرع وتستهلك إنترنت أقل. 360p مناسبة للحلقات الطويلة.",
        )
        self.label(body, "جودة التنزيل", 13, weight="bold").grid(sticky="e", pady=(0, 8))
        self.quality_var = tk.StringVar(value="حتى 720p")
        self.chips(body, "quality", list(QUALITY_FORMATS), self.quality_var, columns=3)
        self.playlist_var = tk.BooleanVar(value=False)
        self.subtitles_var = tk.BooleanVar(value=False)
        self.thumbnail_var = tk.BooleanVar(value=False)
        self.skip_dup_var = tk.BooleanVar(value=True)
        opts = ctk.CTkFrame(body, fg_color="transparent"); opts.grid(sticky="ew", pady=(14, 0))
        for col in range(4): opts.grid_columnconfigure(col, weight=1)
        for col, (var, text) in enumerate((
            (self.skip_dup_var, "تخطي المكرر"), (self.thumbnail_var, "صورة مصغرة"),
            (self.subtitles_var, "ترجمة عربي/إنجليزي"), (self.playlist_var, "قائمة تشغيل كاملة"),
        )):
            ctk.CTkCheckBox(opts, text=rtl_text(text), variable=var, font=self.font(13, "bold"),
                            text_color=self.INK, fg_color=self.ACCENT, hover_color=self.ACCENT_HOVER,
                            border_color=self.CARD_EDGE).grid(row=0, column=col, sticky="e", padx=6)
        grid = ctk.CTkFrame(body, fg_color="transparent"); grid.grid(sticky="ew", pady=(14, 0))
        for col in range(4): grid.grid_columnconfigure(col, weight=1)
        self.playlist_range_var = tk.StringVar(); self.budget_var = tk.StringVar()
        self.series_var = tk.StringVar(); self.episode_start_var = tk.StringVar(value="1")
        for col, (label, var, ph) in enumerate((
            ("رقم بداية الحلقة", self.episode_start_var, "1"),
            ("اسم السلسلة (اختياري)", self.series_var, "اسم المسلسل"),
            ("ميزانية بيانات MB", self.budget_var, "مثال: 500"),
            ("نطاق القائمة", self.playlist_range_var, "1-10"),
        )):
            cell = ctk.CTkFrame(grid, fg_color="transparent"); cell.grid(row=0, column=col, sticky="ew", padx=5)
            cell.grid_columnconfigure(0, weight=1)
            self.label(cell, label, 12, weight="bold").grid(sticky="e", pady=(0, 6))
            self.entry(cell, var, ph).grid(sticky="ew")
        self.estimate_label = self.label(body, "اضغط «فحص الأحجام» لتقدير الحجم قبل استهلاك النت.", 12, self.TEAL, "bold")
        self.estimate_label.grid(sticky="e", pady=(12, 0))
        self.button(body, "فحص الأحجام قبل التنزيل", self.check_sizes, width=260, height=46).grid(sticky="e", pady=(10, 0))
        self.label(body, "هيتحفظ فين؟", 13, weight="bold").grid(sticky="e", pady=(14, 8))
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.grid(sticky="ew")
        row.grid_columnconfigure(0, weight=1)
        self.download_dir_var = tk.StringVar(value=self.default_output())
        self.entry(row, self.download_dir_var).grid(row=0, column=0, sticky="ew")
        self.button(
            row, "اختيار مجلد", lambda: self.choose_dir(self.download_dir_var),
            width=150, height=48,
        ).grid(row=0, column=1, padx=(12, 0))

        body = self.card(
            page, "٣", "ابدأ تنزيل المجموعة",
            "هننزّل رابطًا بعد رابط بنفس الجودة ومكان الحفظ، ولو واحد فشل هنكمل الباقي ونعرض تقريرًا.",
        )
        actions = ctk.CTkFrame(body, fg_color="transparent")
        actions.grid(sticky="ew")
        actions.grid_columnconfigure(0, weight=1)
        self.label(actions, "نزّل فقط ما تملك حق تنزيله.", 12, self.MUTED, anchor="w").grid(
            row=0, column=0, sticky="w")
        self.pause_button = self.button(actions, "إيقاف مؤقت", self.toggle_pause, width=150, height=52)
        self.pause_button.grid(row=0, column=1, padx=(12, 0)); self.pause_button.configure(state="disabled")
        self.cancel_button = self.button(actions, "إلغاء المجموعة", self.cancel, width=160, height=52)
        self.cancel_button.grid(row=0, column=2, padx=(12, 0))
        self.cancel_button.configure(state="disabled")
        self.download_button = self.button(
            actions, "ابدأ تنزيل المجموعة", self.start_download,
            primary=True, width=220, height=52, size=16,
        )
        self.download_button.grid(row=0, column=3)

    def _build_compress_page(self, page):
        body = self.card(
            page, "١", "اختر فيديو واحد أو حلقات كثيرة",
            "الأصل لا يُحذف ولا يُستبدل. كل حلقة هتطلع في ملف مضغوط منفصل.",
        )
        choices = ctk.CTkFrame(body, fg_color="transparent")
        choices.grid(sticky="ew")
        choices.grid_columnconfigure(0, weight=1)
        self.button(choices, "مسح الاختيار", self.clear_sources, width=140).grid(
            row=0, column=0, sticky="w")
        self.button(choices, "ملف واحد", self.choose_video, width=150).grid(row=0, column=1)
        self.button(choices, "عدة ملفات", self.choose_videos, width=150).grid(
            row=0, column=2, padx=(10, 0))
        self.button(
            choices, "مجلد حلقات كامل", self.choose_episode_folder,
            primary=True, width=210,
        ).grid(row=0, column=3, padx=(10, 0))
        self.recursive_var = tk.BooleanVar(value=False)
        ctk.CTkCheckBox(body, text=rtl_text("تضمين المجلدات الفرعية والحفاظ على بنيتها في المخرجات"),
            variable=self.recursive_var, font=self.font(13, "bold"), text_color=self.INK,
            fg_color=self.ACCENT, hover_color=self.ACCENT_HOVER, border_color=self.CARD_EDGE).grid(sticky="e", pady=(14, 0))
        self.source_var = tk.StringVar()
        self.selection_info = self.label(
            body,
            "لسه ما اخترتش حاجة — ابدأ بزر «مجلد حلقات كامل» لو الحلقات في مجلد واحد.",
            13, self.TEAL, "bold",
        )
        self.selection_info.grid(sticky="ew", pady=(16, 8))
        self.source_list = ctk.CTkTextbox(
            body, height=86, corner_radius=12, font=self.font(12),
            fg_color=self.FIELD, text_color=self.INK,
            border_width=1, border_color=self.CARD_EDGE,
            scrollbar_button_color=self.CARD_EDGE,
        )
        self.source_list.grid(sticky="ew")
        self.source_list.configure(state="disabled")
        self.compress_estimate_label = self.label(body, "", 12, self.TEAL, "bold")
        self.compress_estimate_label.grid(sticky="e", pady=(10, 0))

        body = self.card(
            page, "٢", "اختر جودة واحدة لكل الحلقات",
            "360p أصغر حجمًا ومناسبة للموبايل؛ 720p أوضح. الحجم المستهدف اختياري ولكل ملف.",
        )
        self.label(body, "توازن الجودة والحجم", 13, weight="bold").grid(sticky="e", pady=(0, 8))
        self.preset_var = tk.StringVar(value="متوازن")
        self.chips(body, "preset", list(CRF_PRESETS), self.preset_var, columns=4)
        self.label(body, "وضع السرعة — بيأثر أساسًا في الوقت والجودة، وتأثيره في الحجم بسيط", 13, weight="bold").grid(sticky="e", pady=(14, 8))
        self.speed_var = tk.StringVar(value="سريع")
        self.chips(body, "speed", list(SPEED_PRESETS), self.speed_var, columns=3)
        self.speed_note_label = self.label(body, SPEED_NOTES["سريع"], 12, self.MUTED, wraplength=680)
        self.speed_note_label.grid(sticky="e", pady=(8, 0))
        self.label(body, "كم حلقة تضغط في نفس الوقت؟", 13, weight="bold").grid(sticky="e", pady=(14, 8))
        self.parallel_var = tk.StringVar(value="١")
        self.chips(body, "parallel", ["١", "٢"], self.parallel_var, columns=2)
        self.parallel_note_label = self.label(body, PARALLEL_NOTES["١"], 12, self.MUTED, wraplength=680)
        self.parallel_note_label.grid(sticky="e", pady=(8, 0))
        self.label(body, "أقصى دقة", 13, weight="bold").grid(sticky="e", pady=(14, 8))
        self.height_var = tk.StringVar(value="حتى 720p")
        self.chips(body, "height", list(HEIGHT_PRESETS), self.height_var, columns=5)
        self.label(body, "حجم مستهدف MB لكل ملف (اختياري)", 13, weight="bold").grid(
            sticky="e", pady=(14, 8))
        self.target_var = tk.StringVar()
        target = self.entry(body, self.target_var, "مثال: 50")
        target.grid(sticky="ew")
        for variable in (self.preset_var, self.speed_var, self.height_var):
            variable.trace_add("write", lambda *_args: self._refresh_compress_estimate())
        self.target_var.trace_add("write", lambda *_args: self._refresh_compress_estimate(debounce=True))

        body = self.card(
            page, "٣", "اختر مكان الحفظ وابدأ",
            "هنضغط ملفًا بعد ملف، ولو واحد فشل هنكمل الباقي ونعرض تقريرًا في النهاية.",
        )
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.grid(sticky="ew")
        row.grid_columnconfigure(0, weight=1)
        self.compress_dir_var = tk.StringVar(value=self.default_output())
        self.entry(row, self.compress_dir_var).grid(row=0, column=0, sticky="ew")
        self.button(
            row, "اختيار مجلد الحفظ", lambda: self.choose_dir(self.compress_dir_var),
            width=180, height=48,
        ).grid(row=0, column=1, padx=(12, 0))
        actions = ctk.CTkFrame(body, fg_color="transparent")
        actions.grid(sticky="ew", pady=(16, 0))
        actions.grid_columnconfigure(0, weight=1)
        self.pause_button2 = self.button(actions, "إيقاف مؤقت", self.toggle_pause, width=150, height=52)
        self.pause_button2.grid(row=0, column=1); self.pause_button2.configure(state="disabled")
        self.cancel_button2 = self.button(
            actions, "إلغاء المجموعة", self.cancel, width=160, height=52)
        self.cancel_button2.grid(row=0, column=2, padx=(12, 0))
        self.cancel_button2.configure(state="disabled")
        self.compress_button = self.button(
            actions, "ابدأ الضغط", self.start_compress,
            primary=True, width=220, height=52, size=16,
        )
        self.compress_button.grid(row=0, column=3, padx=(12, 0))

        body = self.card(
            page, "٤", "ضغط تلقائي لأي حلقة جديدة",
            "أي فيديو جديد يكتمل ويستقر حجمه يضغط بجودة الخطوة ٢ لمجلد منفصل، دون لمس الأصل.",
        )
        self.label(body, "المجلد اللي هنراقبه", 13, weight="bold").grid(sticky="e", pady=(0, 8))
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.grid(sticky="ew")
        row.grid_columnconfigure(0, weight=1)
        self.watch_dir_var = tk.StringVar(value=str(Path.home() / "Downloads"))
        self.entry(row, self.watch_dir_var).grid(row=0, column=0, sticky="ew")
        self.button(
            row, "اختيار مجلد المراقبة", lambda: self.choose_dir(self.watch_dir_var),
            width=200, height=48,
        ).grid(row=0, column=1, padx=(12, 0))
        self.label(body, "المضغوط هيتحفظ فين؟ (مجلد منفصل)", 13, weight="bold").grid(
            sticky="e", pady=(14, 8))
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.grid(sticky="ew")
        row.grid_columnconfigure(0, weight=1)
        self.watch_output_var = tk.StringVar(
            value=str(Path.home() / "Downloads" / "Nazzel" / "compressed"))
        self.entry(row, self.watch_output_var).grid(row=0, column=0, sticky="ew")
        self.button(
            row, "اختيار مجلد المخرجات", lambda: self.choose_dir(self.watch_output_var),
            width=200, height=48,
        ).grid(row=0, column=1, padx=(12, 0))
        actions = ctk.CTkFrame(body, fg_color="transparent")
        actions.grid(sticky="ew", pady=(16, 0))
        actions.grid_columnconfigure(0, weight=1)
        self.watch_status_label = self.label(
            actions, "المراقبة متوقفة. الملفات الموجودة أصلًا لن تُضغط، الجديد فقط.",
            13, self.MUTED, "bold", anchor="w",
        )
        self.watch_status_label.grid(row=0, column=0, sticky="w")
        self.watch_button = self.button(
            actions, "تشغيل المراقبة", self.toggle_watch,
            primary=True, width=220, height=52, size=16,
        )
        self.watch_button.grid(row=0, column=1, padx=(12, 0))

    def _build_history_page(self, page):
        body = self.card(page, "١", "ابحث في سجل العمليات", "تنزيل وضغط سابق على هذا الجهاز فقط، من غير روابط كاملة.")
        row = ctk.CTkFrame(body, fg_color="transparent"); row.grid(sticky="ew"); row.grid_columnconfigure(0, weight=1)
        self.history_query_var = tk.StringVar()
        self.entry(row, self.history_query_var, "ابحث باسم حلقة أو نوع عملية").grid(row=0, column=0, sticky="ew")
        self.button(row, "بحث", self.refresh_history, width=130, height=48).grid(row=0, column=1, padx=(12, 0))
        self.history_list = ctk.CTkTextbox(body, height=340, corner_radius=12, font=self.font(13),
            fg_color=self.FIELD, text_color=self.INK, border_width=1, border_color=self.CARD_EDGE)
        self.history_list.grid(sticky="ew", pady=(16, 0))
        self.history_list._textbox.tag_configure("rtl", justify="right")
        self.history_list.configure(state="disabled")
        self.refresh_history()

    def refresh_history(self):
        records = search_history(self.history_query_var.get() if hasattr(self, "history_query_var") else "")
        self.history_list.configure(state="normal"); self.history_list.delete("1.0", "end")
        if not records:
            self.history_list.insert("end", rtl_text("لا توجد عمليات مطابقة بعد."), "rtl")
        for rec in records:
            self.history_list.insert("end", rtl_text(f"{rec.get('time','')} • {rec.get('kind','')} • {rec.get('title','')} — {rec.get('detail','')}") + "\n", "rtl")
        self.history_list.configure(state="disabled")

    def check_update(self):
        self.set_status("جاري فحص أحدث إصدار Desktop على GitHub…", "working")
        def work():
            try:
                req = urllib.request.Request("https://api.github.com/repos/HossamAldeenHassan/Nazzel-/releases?per_page=30", headers={"Accept": "application/vnd.github+json", "User-Agent": "NazzelDesktop"})
                with urllib.request.urlopen(req, timeout=20) as resp:
                    releases = json.loads(resp.read().decode("utf-8"))
                latest = latest_desktop_release(releases)
                self.events.put(("update", latest))
            except Exception as exc:
                self.events.put(("update_error", str(exc)))
        threading.Thread(target=work, daemon=True).start()

    def check_sizes(self):
        items = [i for i in parse_download_urls(self.urls_box.get("1.0", "end")) if i.status == "pending"]
        yt = find_tool("yt-dlp")
        if not items or yt is None:
            messagebox.showinfo(APP_NAME, "الصق روابط صالحة الأول وتأكد أن yt-dlp جاهز.")
            return
        self.estimate_label.configure(text=rtl_text("جاري فحص الأحجام… الفحص نفسه يستهلك نت بسيط."))
        quality = self.quality_var.get(); playlist = self.playlist_var.get(); prange = self.playlist_range_var.get().strip()
        def work():
            runtime = find_js_runtime()
            total = 0; unknown = 0
            for item in items:
                try:
                    cmd = build_size_check_command(yt, item.url, quality, playlist, prange, runtime)
                    out = subprocess.run(cmd, capture_output=True, text=True, timeout=90,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                    size = estimate_info_size(json.loads(out.stdout)) if out.returncode == 0 else None
                except Exception:
                    size = None
                if size: total += size
                else: unknown += 1
            self.events.put(("estimate", (total or None, unknown)))
        threading.Thread(target=work, daemon=True).start()

    # ---------- منطق الواجهة ----------
    @staticmethod
    def default_output() -> str:
        return str(Path.home() / "Downloads" / "Nazzel")

    def refresh_tools_label(self) -> None:
        yt = "جاهز ✓" if find_tool("yt-dlp") else "ناقص ✗"
        ff = "جاهز ✓" if find_tool("ffmpeg") else "ناقص ✗"
        runtime = find_js_runtime()
        if runtime is not None:
            js = f"JS runtime جاهز ✓ ({runtime.name} {runtime.version_text})"
        else:
            js = ("JS runtime ناقص ✗\n"
                  "بعض صيغ يوتيوب قد لا تظهر.\n"
                  "ثبّت Deno أو Node 22+، أو ضع\n"
                  "deno.exe في مجلد tools.")
        self.tools_label.configure(text=rtl_text(f"yt-dlp {yt}\nFFmpeg {ff}\n{js}"))

    def paste_url(self) -> None:
        try:
            text = self.root.clipboard_get().strip()
        except tk.TclError:
            text = ""
        if not text:
            messagebox.showinfo(APP_NAME, "الحافظة فارغة. انسخ رابطًا أو مجموعة روابط أولًا ثم اضغط لصق.")
            return
        existing = self.urls_box.get("1.0", "end").strip()
        self.urls_box.delete("1.0", "end")
        self.urls_box.insert("1.0", (existing + "\n" + text).strip() if existing else text)
        self.refresh_url_count()
        self.set_status("اتلصقت الروابط. راجع الجودة ومكان الحفظ، ثم اضغط «ابدأ تنزيل المجموعة».", "info")

    def clear_urls(self) -> None:
        self.urls_box.delete("1.0", "end")
        self.download_items = []
        self.refresh_url_count()
        self.refresh_download_list()
        self.set_status("اتمسحت الروابط. الصق رابطًا أو مجموعة أو استورد ملفًا نصيًا.", "info")

    def import_urls_file(self) -> None:
        chosen = filedialog.askopenfilename(
            title="اختر ملفًا نصيًا فيه الروابط",
            filetypes=[("ملفات نصية", "*.txt *.md *.csv"), ("كل الملفات", "*.*")],
        )
        if not chosen:
            return
        try:
            text = read_urls_file(chosen)
        except Exception as exc:
            messagebox.showerror(APP_NAME, str(exc))
            return
        existing = self.urls_box.get("1.0", "end").strip()
        self.urls_box.delete("1.0", "end")
        self.urls_box.insert("1.0", (existing + "\n" + text).strip() if existing else text)
        self.refresh_url_count()
        self.set_status(f"استوردنا الروابط من {Path(chosen).name}. راجع الجودة ثم ابدأ المجموعة.", "info")

    def refresh_url_count(self) -> None:
        items = parse_download_urls(self.urls_box.get("1.0", "end"))
        valid = sum(1 for item in items if item.status == "pending")
        invalid = len(items) - valid
        if not items:
            text = "لسه ما فيش روابط — الصق رابطًا واحدًا أو مجموعة كاملة."
        else:
            text = f"{valid} رابط جاهز للتنزيل بعد إزالة التكرار"
            if invalid:
                text += f" • {invalid} رابط غير صالح هيتخطى ويظهر سببه في القائمة"
        self.url_count_label.configure(text=rtl_text(text))
        if not self.download_active:
            self.download_items = items
            self.refresh_download_list()

    def refresh_download_list(self) -> None:
        labels = {
            "pending": "في الانتظار",
            "running": "جاري التنزيل…",
            "success": "نجح ✓",
            "failed": "فشل وتخطيناه ✗",
            "skipped": "لم يبدأ",
            "cancelled": "اتلغى",
        }
        self.download_list.configure(state="normal")
        self.download_list.delete("1.0", "end")
        if not self.download_items:
            self.download_list.insert("end", rtl_text("القائمة فاضية — الصق الروابط في الخطوة ١ وهتظهر هنا بحالتها."))
        for index, item in enumerate(self.download_items, 1):
            detail = ""
            if item.status == "success" and item.output is not None:
                detail = f" — {item.output.name} ({human_size(item.output_size or 0)})"
            elif item.message and item.status in {"failed", "skipped", "cancelled"}:
                detail = f" — {item.message}"
            self.download_list.insert(
                "end", rtl_text(f"{index}. [{labels.get(item.status, item.status)}] {redact_url(item.url)}{detail}") + "\n")
        self.download_list.configure(state="disabled")

    def choose_dir(self, variable) -> None:
        chosen = filedialog.askdirectory(initialdir=variable.get() or str(Path.home()))
        if chosen:
            variable.set(chosen)

    def _refresh_compress_estimate(self, debounce: bool = False) -> None:
        """Recalculate immediately after any estimate-affecting change.

        Typing a target is debounced briefly; every run increments the
        token, so a slower stale calculation can never overwrite the
        estimate for the settings currently on screen."""
        if not getattr(self, "selected_sources", None):
            return
        if self._estimate_after_id is not None:
            try:
                self.root.after_cancel(self._estimate_after_id)
            except Exception:
                pass
            self._estimate_after_id = None
        if debounce:
            self.probe_token += 1  # invalidate any in-flight result now
            self._estimate_after_id = self.root.after(
                350, lambda: self._schedule_compress_estimate(list(self.selected_sources)))
            return
        self._schedule_compress_estimate(list(self.selected_sources))

    def _schedule_compress_estimate(self, sources: list[Path]) -> None:
        self._estimate_after_id = None
        self.probe_token += 1
        token = self.probe_token
        height_label = self.height_var.get()
        preset_label = self.preset_var.get()
        speed_label = self.speed_var.get()
        try:
            target_mb = parse_target_mb(self.target_var.get())
        except NazzelError as exc:
            if hasattr(self, "compress_estimate_label"):
                self.compress_estimate_label.configure(text=rtl_text(str(exc)))
            return
        if hasattr(self, "compress_estimate_label"):
            self.compress_estimate_label.configure(text=rtl_text(
                f"جاري حساب الحجم المتوقع… ({preset_label} • {height_label} • {speed_label}"
                + (f" • مستهدف {target_mb:g} MB لكل ملف" if target_mb else "") + ")"))
        def work():
            ffprobe = find_tool("ffprobe")
            estimates = []
            for src in sources:
                if token != self.probe_token:
                    return
                try:
                    stat = src.stat()
                    cache_key = (str(src), stat.st_size, stat.st_mtime_ns)
                    if cache_key not in self._duration_cache:
                        self._duration_cache[cache_key] = probe_duration_seconds(ffprobe, src)
                    dur = self._duration_cache[cache_key]
                    est = estimate_compress_bytes(
                        stat.st_size, dur, height_label, preset_label, speed_label, target_mb)
                    if est:
                        estimates.append((stat.st_size, est, dur or 0))
                except OSError:
                    continue
            if token == self.probe_token:
                self.events.put(("compress_estimate", (token, estimates)))
        threading.Thread(target=work, daemon=True).start()

    def _set_sources(self, sources: list[Path], description: str) -> None:
        self.selected_sources = sources
        self.source_var.set(str(sources[0]) if sources else "")
        total = sum(source.stat().st_size for source in sources)
        self.source_list.configure(state="normal")
        self.source_list.delete("1.0", "end")
        for index, source in enumerate(sources, 1):
            self.source_list.insert(
                "end", rtl_text(f"{index}. {source.name}  —  {human_size(source.stat().st_size)}") + "\n")
        self.source_list.configure(state="disabled")
        if sources:
            duplicates = find_duplicate_files(sources)
            self.selection_info.configure(
                text=rtl_text(f"تم اختيار {len(sources)} ملف ({description}) • الحجم الكلي {human_size(total)}" + (f" • تنبيه: {len(duplicates)} مكرر بالاسم والحجم" if duplicates else "")),
                text_color=self.TEAL,
            )
            self.compress_button.configure(
                text=rtl_text(f"ابدأ ضغط {len(sources)} ملف" if len(sources) > 1 else "ابدأ ضغط الملف")
            )
            self.set_status(
                f"اخترت {len(sources)} ملف. دلوقتي اختر الجودة في الخطوة ٢ ومكان الحفظ في الخطوة ٣.",
                "info",
            )
            self._schedule_compress_estimate(sources)
        else:
            self.probe_token += 1
            self.selection_info.configure(
                text=rtl_text("لسه ما اخترتش حاجة — ابدأ بزر «مجلد حلقات كامل» لو الحلقات في مجلد واحد."),
                text_color=self.TEAL,
            )
            if hasattr(self, "compress_estimate_label"):
                self.compress_estimate_label.configure(text="")
            self.compress_button.configure(text=rtl_text("ابدأ الضغط"))

    def choose_video(self) -> None:
        chosen = filedialog.askopenfilename(
            title="اختر فيديو واحدًا",
            filetypes=[("ملفات فيديو", "*.mp4 *.mkv *.mov *.webm *.avi *.m4v *.wmv"), ("كل الملفات", "*.*")],
        )
        if chosen:
            try:
                self._set_sources(collect_video_files([chosen]), "ملف واحد")
            except Exception as exc:
                messagebox.showerror(APP_NAME, str(exc))

    def choose_videos(self) -> None:
        chosen = filedialog.askopenfilenames(
            title="اختر عدة فيديوهات أو حلقات",
            filetypes=[("ملفات فيديو", "*.mp4 *.mkv *.mov *.webm *.avi *.m4v *.wmv"), ("كل الملفات", "*.*")],
        )
        if chosen:
            try:
                self._set_sources(collect_video_files(list(chosen)), "اختيار متعدد")
            except Exception as exc:
                messagebox.showerror(APP_NAME, str(exc))

    def choose_episode_folder(self) -> None:
        chosen = filedialog.askdirectory(title="اختر مجلد الحلقات")
        if chosen:
            try:
                self._set_sources(collect_folder_videos(chosen, recursive=self.recursive_var.get()), "مجلد حلقات")
                self.episode_folder = Path(chosen)
            except Exception as exc:
                messagebox.showerror(APP_NAME, str(exc))

    def clear_sources(self) -> None:
        self._set_sources([], "")
        self.set_status("اتمسح الاختيار. اختر ملفًا أو عدة ملفات أو مجلد حلقات من الخطوة ١.", "info")

    def set_status(self, message: str, kind: str = "info") -> None:
        colors = {
            "info": "#ffffff",
            "success": "#8fe3c0",
            "error": "#ffb4a2",
            "working": "#f0b27a",
        }
        self.status_label.configure(text=rtl_text(message), text_color=colors.get(kind, "#ffffff"))

    def _set_progress(self, percent: float | None) -> None:
        self.progress.stop()
        if percent is None:
            self.progress.configure(mode="indeterminate")
            self.progress.start()
        else:
            self.progress.configure(mode="determinate")
            self.progress.set(max(0.0, min(100.0, percent)) / 100)

    def set_running(self, running: bool) -> None:
        state = "disabled" if running else "normal"
        self.download_button.configure(state=state)
        self.compress_button.configure(state=state)
        cancel_state = "normal" if running else "disabled"
        self.cancel_button.configure(state=cancel_state)
        self.cancel_button2.configure(state=cancel_state)
        if hasattr(self, "pause_button"):
            self.pause_button.configure(state=cancel_state, text="استكمال" if self.paused else "إيقاف مؤقت")
            self.pause_button2.configure(state=cancel_state, text="استكمال" if self.paused else "إيقاف مؤقت")
        if not running:
            self.progress.stop()

    def log_line(self, text: str) -> None:
        clean = re.sub(r"https?://\S+", lambda m: redact_url(m.group(0)), text).strip()
        if not clean:
            return
        self.log.configure(state="normal")
        self.log.insert("end", rtl_text(clean) + "\n", "rtl")
        lines = int(self.log.index("end-1c").split(".")[0])
        if lines > 300:
            self.log.delete("1.0", f"{lines - 300}.0")
        self.log.see("end")
        self.log.configure(state="disabled")

    def start_download(self) -> None:
        try:
            yt_dlp = find_tool("yt-dlp")
            if yt_dlp is None:
                raise NazzelError("yt-dlp غير موجود. شغّل install-tools.ps1 بجانب البرنامج ثم افتحه من جديد.")
            items = parse_download_urls(self.urls_box.get("1.0", "end"))
            if not items:
                raise NazzelError("الصق رابطًا واحدًا على الأقل، أو استورد ملفًا نصيًا فيه الروابط.")
            if not any(item.status == "pending" for item in items):
                raise NazzelError("كل الروابط غير صالحة؛ راجع القائمة في الخطوة ١ وصححها.")
            output_dir = ensure_output_dir(self.download_dir_var.get())
            if self.quality_var.get() == "صوت MP3 فقط" and find_tool("ffmpeg") is None:
                raise NazzelError("تحويل الصوت إلى MP3 يحتاج FFmpeg. شغّل install-tools.ps1 أولًا.")
        except Exception as exc:
            self.set_status(str(exc), "error")
            messagebox.showerror(APP_NAME, str(exc))
            return
        budget_text = self.budget_var.get().strip()
        if budget_text:
            try: budget = float(budget_text)
            except ValueError: budget = None
            if budget and self.estimated_total and self.estimated_total > budget * 1024 * 1024:
                if not messagebox.askyesno(APP_NAME, budget_status(self.estimated_total, budget, self.estimated_unknown) + "\nتكمل رغم التجاوز؟"):
                    return
        save_queue_state({"urls": self.urls_box.get("1.0", "end").strip(),
                          "sources": [str(x) for x in self.selected_sources]})
        self.download_items = items
        self.download_index = 0
        self.download_active = True
        self.download_quality = self.quality_var.get()
        self.subtitle_retried = False
        self.download_yt_dlp = yt_dlp
        self.download_output_dir = output_dir
        self.cancelled = False
        self.current_output = None
        self.source_size = None
        self.refresh_download_list()
        self.set_running(True)
        self._set_progress(0)
        valid = sum(1 for item in items if item.status == "pending")
        self.log_line(
            f"بدأ تنزيل مجموعة: {valid} رابط صالح من {len(items)}، جودة {self.download_quality}، "
            f"الحفظ في {output_dir}. الفاشل هيتخطى ونكمل الباقي."
        )
        self._start_next_download_item()

    def _finish_download_batch(self) -> None:
        self.download_active = False
        self.set_running(False)
        self.refresh_tools_label()
        self.refresh_download_list()
        report = format_download_report(self.download_items, self.download_quality)
        success = sum(1 for item in self.download_items if item.status == "success")
        failed = sum(1 for item in self.download_items if item.status == "failed")
        self._set_progress(100 if success else 0)
        self.progress_text.configure(text=f"خلص {success} من {len(self.download_items)}")
        self.set_status(
            f"خلصت مجموعة التنزيل: نجح {success} من {len(self.download_items)}"
            + (f"، وفشل {failed} وتخطيناهم. التقرير الكامل تحت." if failed else ". التقرير الكامل تحت."),
            "success" if success and not failed else "error" if not success else "info",
        )
        for line in report.splitlines():
            self.log_line(line)
        append_history("تنزيل", f"مجموعة {len(self.download_items)} رابط", report.splitlines()[0] if report else "")
        messagebox.showinfo(APP_NAME, "\n".join(rtl_text(line) for line in report.splitlines()))
        self.cancelled = False
        self._maybe_start_watch_queue()

    def _start_next_download_item(self) -> None:
        while self.download_index < len(self.download_items):
            item = self.download_items[self.download_index]
            if item.status == "failed":
                self.log_line(f"فشل وتخطيناه: {redact_url(item.url)} — {item.message}")
                self.download_index += 1
                continue
            item.status = "running"
            self.refresh_download_list()
            try:
                assert self.download_yt_dlp is not None
                assert self.download_output_dir is not None
                try: start_no = max(1, int(self.episode_start_var.get() or "1"))
                except ValueError: start_no = 1
                request = DownloadRequest(
                    url=item.url,
                    output_dir=self.download_output_dir,
                    quality=self.download_quality,
                    playlist=self.playlist_var.get(),
                    playlist_items=self.playlist_range_var.get().strip(),
                    subtitles=self.subtitles_var.get(),
                    thumbnail=self.thumbnail_var.get(),
                    skip_duplicates=self.skip_dup_var.get(),
                    episode_series=self.series_var.get().strip(),
                    episode_number=start_no + self.download_index,
                )
                command = build_download_command(
                    request, self.download_yt_dlp, find_tool("ffmpeg"),
                    js_runtime=find_js_runtime(),
                )
            except Exception as exc:
                item.status = "failed"
                item.message = str(exc)
                self.log_line(f"فشل وتخطيناه: {redact_url(item.url)} — {exc}")
                self.download_index += 1
                self.refresh_download_list()
                continue
            self.download_url = item.url
            self.download_before = snapshot_output_files(self.download_output_dir)
            self.download_lines = []
            total = len(self.download_items)
            overall = self.download_index / total * 100
            self._set_progress(overall)
            self.progress_text.configure(
                text=f"رابط {self.download_index + 1} من {total} • الإجمالي {overall:.0f}%")
            self.set_status(
                f"جاري تنزيل رابط {self.download_index + 1} من {total} "
                f"({self.download_quality}) من {redact_url(item.url)}",
                "working",
            )
            self.log_line(f"[{self.download_index + 1}/{total}] بدأ التنزيل من {redact_url(item.url)}")
            self.process = None
            self.run_command(command, "download", f"جاري تنزيل رابط {self.download_index + 1} من {total}")
            return
        self._finish_download_batch()

    # ---------- الضغط التلقائي بمراقبة مجلد ----------
    def toggle_watch(self) -> None:
        if self.watch_enabled:
            self.watch_enabled = False
            self.watch_tracker = None
            self.watch_queue = []
            self.watch_button.configure(text="تشغيل المراقبة")
            self.watch_status_label.configure(
                text="المراقبة متوقفة. أي ضغط شغال دلوقتي هيكمل، ومفيش ملفات جديدة هتتاخد.",
                text_color=self.MUTED,
            )
            self.log_line("اتوقفت مراقبة المجلد بطلبك.")
            return
        try:
            ffmpeg = find_tool("ffmpeg")
            if ffmpeg is None:
                raise NazzelError("FFmpeg غير موجود. شغّل install-tools.ps1 بجانب البرنامج ثم افتحه من جديد.")
            folder = Path(self.watch_dir_var.get().strip()).expanduser()
            if not folder.is_dir():
                raise NazzelError("اختر مجلد مراقبة موجودًا، مثل مجلد تنزيلات تيليجرام.")
            output_dir = ensure_output_dir(self.watch_output_var.get())
            if output_dir == folder.resolve():
                raise NazzelError("مجلد المخرجات لازم يكون منفصلًا عن مجلد المراقبة حتى لا نعيد ضغط النتائج.")
            target_text = self.target_var.get().strip()
            if target_text and float(target_text) <= 0:
                raise NazzelError("الحجم المستهدف في الخطوة ٢ لازم يكون أكبر من صفر، أو اتركه فارغًا.")
        except Exception as exc:
            self.set_status(str(exc), "error")
            messagebox.showerror(APP_NAME, str(exc))
            return
        self.watch_enabled = True
        self.watch_tracker = WatchFolderTracker(folder, output_dir)
        self.watch_queue = []
        self.watch_done = 0
        self.watch_failed = 0
        self.watch_last_poll = 0.0
        self.watch_button.configure(text="إيقاف المراقبة")
        self.watch_status_label.configure(
            text=f"المراقبة شغالة على {folder} — الجديد المكتمل فقط، بجودة الخطوة ٢.",
            text_color=self.TEAL,
        )
        self.set_status(
            "المراقبة شغالة. أي حلقة جديدة تكتمل في المجلد هتضغط تلقائيًا للمخرجات المنفصلة.",
            "success",
        )
        self.log_line(
            f"بدأت مراقبة {folder} ← {output_dir}. الملفات الموجودة أصلًا لن تُضغط، "
            "والجديد ينتظر استقرار حجمه قبل الضغط."
        )

    def _poll_watch_folder(self) -> None:
        if not self.watch_enabled or self.watch_tracker is None:
            return
        now = time.monotonic()
        if now - self.watch_last_poll < 2.0:
            return
        self.watch_last_poll = now
        for path in self.watch_tracker.poll():
            if path not in self.watch_queue and path != self.watch_current:
                self.watch_queue.append(path)
                self.log_line(f"اكتشفنا فيديو جديد مكتمل: {path.name} ({human_size(path.stat().st_size)}) — في قائمة الضغط التلقائي.")
                self.watch_status_label.configure(
                    text=f"المراقبة شغالة • في الانتظار {len(self.watch_queue)} • خلص {self.watch_done} • فشل {self.watch_failed}",
                    text_color=self.TEAL,
                )
                self.set_status(f"حلقة جديدة جاهزة للضغط التلقائي: {path.name}", "info")
        self._maybe_start_watch_queue()

    def _maybe_start_watch_queue(self) -> None:
        if (
            not self.watch_queue
            or self.watch_current is not None
            or self.download_active
            or self.batch_active
            or (self.process is not None and self.process.poll() is None)
        ):
            return
        source = self.watch_queue.pop(0)
        try:
            ffmpeg = find_tool("ffmpeg")
            if ffmpeg is None:
                raise NazzelError("FFmpeg غير موجود.")
            output_dir = ensure_output_dir(self.watch_output_var.get())
            self.batch_items = plan_batch_outputs([source], output_dir)
            target_text = self.target_var.get().strip()
            self.batch_index = 0
            self.batch_active = True
            self.batch_ffmpeg = ffmpeg
            self.batch_preset = self.preset_var.get()
            self.batch_speed = self.speed_var.get()
            self.current_encoder = (detect_hardware_encoder(ffmpeg) or "libx264") if self.batch_speed != "أصغر حجم" else "libx264"
            self.hardware_tried = self.current_encoder != "libx264"
            self.batch_started = time.monotonic()
            self.batch_height = self.height_var.get()
            self.batch_target = float(target_text) if target_text else None
            self.watch_current = source
            self.cancelled = False
        except Exception as exc:
            self.watch_failed += 1
            self.log_line(f"فشل الضغط التلقائي وتخطيناه: {source.name} — {exc}")
            self.watch_status_label.configure(
                text=f"المراقبة شغالة • في الانتظار {len(self.watch_queue)} • خلص {self.watch_done} • فشل {self.watch_failed}",
                text_color=self.TEAL,
            )
            self.root.after(300, self._maybe_start_watch_queue)
            return
        self.set_running(True)
        self.log_line(f"بدأ الضغط التلقائي: {source.name} بجودة {self.batch_preset} ودقة {self.batch_height}. الأصل لن يُمس.")
        self._start_next_batch_item()

    def start_compress(self) -> None:
        try:
            ffmpeg = find_tool("ffmpeg")
            if ffmpeg is None:
                raise NazzelError("FFmpeg غير موجود. شغّل install-tools.ps1 بجانب البرنامج ثم افتحه من جديد.")
            sources = self.selected_sources
            if not sources and self.source_var.get().strip():
                sources = collect_video_files([self.source_var.get()])
            if not sources:
                raise NazzelError(
                    "لسه ما اخترتش فيديو. من الخطوة ١ اختر «ملف واحد» أو «عدة ملفات» أو «مجلد حلقات كامل»."
                )
            sources = collect_video_files(sources)
            save_queue_state({"urls": self.urls_box.get("1.0", "end").strip(),
                              "sources": [str(x) for x in sources]})
            target_text = self.target_var.get().strip()
            target = float(target_text) if target_text else None
            if target is not None and target <= 0:
                raise NazzelError("الحجم المستهدف لازم يكون أكبر من صفر، أو اتركه فارغًا.")
            output_dir = ensure_output_dir(self.compress_dir_var.get())
            self.batch_items = plan_batch_outputs(sources, output_dir, preserve_base=self.episode_folder if self.recursive_var.get() else None)
            self.batch_index = 0
            self.batch_active = True
            self.batch_ffmpeg = ffmpeg
            self.batch_preset = self.preset_var.get()
            self.batch_speed = self.speed_var.get()
            self.current_encoder = "libx264"
            self.hardware_tried = False
            self.batch_started = time.monotonic()
            self.batch_paused_total = 0.0
            self.paused_total = 0.0
            self.batch_height = self.height_var.get()
            self.batch_target = target
            self.cancelled = False
        except Exception as exc:
            self.batch_active = False
            self.set_status(str(exc), "error")
            messagebox.showerror(APP_NAME, str(exc))
            return
        self.set_running(True)
        self._set_progress(0)
        self.progress_text.configure(text=rtl_text(f"٠ من {len(self.batch_items)}"))
        if self.batch_speed != "أصغر حجم" and str(ffmpeg) not in _HARDWARE_CACHE:
            self.set_status("جاري فحص كارت الشاشة (NVENC/QSV/AMF) في الخلفية…", "working")
            def probe_and_begin():
                enc = detect_hardware_encoder(ffmpeg) or "libx264"
                self.events.put(("encoder_ready", enc))
            threading.Thread(target=probe_and_begin, daemon=True).start()
            return
        if self.batch_speed != "أصغر حجم":
            self.current_encoder = _HARDWARE_CACHE.get(str(ffmpeg)) or "libx264"
            self.hardware_tried = self.current_encoder != "libx264"
        self._begin_compress_after_probe()

    def _begin_compress_after_probe(self) -> None:
        self.log_line(
            f"بدأ ضغط مجموعة: {len(self.batch_items)} ملف، جودة {self.batch_preset}، سرعة {self.batch_speed}، مشفر {self.current_encoder}، "
            f"دقة {self.batch_height}. الأصول لن تُمس."
        )
        if self.parallel_var.get() == "٢" and len(self.batch_items) > 1:
            self.log_line("توازي ٢: حلقتين في نفس الوقت بحد آمن، وسيبها تشتغل وارجع للتقرير.")
            threading.Thread(target=self._parallel_compress_worker, daemon=True).start()
            return
        self._start_next_batch_item()

    def _parallel_compress_worker(self) -> None:
        import concurrent.futures
        self.parallel_processes = []
        self.item_percents = {}
        def run_one(index_item):
            index, item = index_item
            if self.cancelled:
                item.status = "skipped"; item.message = "لم يبدأ بسبب الإلغاء"; return
            item.status = "running"
            try:
                assert self.batch_ffmpeg is not None
                duration = probe_duration_seconds(find_tool("ffprobe"), item.source)
                request = CompressRequest(source=item.source, output_dir=item.output.parent,
                    preset=self.batch_preset, max_height_label=self.batch_height,
                    target_mb=self.batch_target, speed=self.batch_speed, encoder=self.current_encoder)
                command, _ = build_compress_command(request, self.batch_ffmpeg, duration, planned_output=item.output)
                t_start = time.monotonic()
                proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                    text=True, encoding="utf-8", errors="replace",
                    creationflags=ffmpeg_creationflags())
                self.parallel_processes.append(proc)
                assert proc.stdout is not None
                for line in proc.stdout:
                    if line.startswith("out_time_ms=") and duration:
                        try:
                            pct = min(100.0, int(line.split("=",1)[1]) / 1_000_000 / duration * 100)
                            self.item_percents[index] = pct
                            done = sum(1 for i in self.batch_items if i.status in {"success","failed","skipped","cancelled"})
                            overall = (done + sum(self.item_percents.values())/100) / len(self.batch_items) * 100
                            elapsed = max(0.0, time.monotonic() - self.batch_started - self.batch_paused_total)
                            eta = elapsed * (100-overall)/overall if overall > 2 else None
                            self.events.put(("parallel_progress", (overall, elapsed, eta)))
                        except (ValueError, ZeroDivisionError):
                            pass
                    elif line.startswith("speed="):
                        self.last_speed = parse_ffmpeg_speed(line)
                code = proc.wait()
                item.elapsed_seconds = time.monotonic() - t_start
                item.quality_label = f"{self.batch_preset}/{self.batch_height}/{self.batch_speed}/{self.current_encoder}"
                if self.cancelled:
                    item.status = "cancelled"; item.message = "اتلغى بطلبك"
                    remove_file_quietly(item.output)
                elif code == 0 and item.output.exists() and item.output.stat().st_size > 0:
                    item.status = "success"; item.output_size = item.output.stat().st_size; item.message = "تم"
                elif self.current_encoder != "libx264":
                    # hardware fallback once, software veryfast
                    remove_file_quietly(item.output)
                    request = CompressRequest(source=item.source, output_dir=item.output.parent,
                        preset=self.batch_preset, max_height_label=self.batch_height,
                        target_mb=self.batch_target, speed="سريع", encoder="libx264")
                    command, _ = build_compress_command(request, self.batch_ffmpeg, duration, planned_output=item.output)
                    proc2 = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                        creationflags=ffmpeg_creationflags())
                    self.parallel_processes.append(proc2)
                    code2 = proc2.wait()
                    item.elapsed_seconds = time.monotonic() - t_start
                    item.quality_label = f"{self.batch_preset}/{self.batch_height}/سريع/libx264"
                    if code2 == 0 and item.output.exists() and item.output.stat().st_size > 0:
                        item.status = "success"; item.output_size = item.output.stat().st_size; item.message = "تم بمعالج بعد فشل كارت الشاشة"
                    else:
                        item.status = "failed"; item.message = f"FFmpeg وقف برمز {code2}"
                else:
                    item.status = "failed"; item.message = f"FFmpeg وقف برمز {code}"
            except Exception as exc:
                item.status = "failed"; item.message = str(exc)
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(run_one, enumerate(self.batch_items)))
        self.parallel_processes = []
        self.events.put(("parallel_done", None))

    def _finish_batch(self) -> None:
        if self.watch_current is not None:
            item = self.batch_items[0] if self.batch_items else None
            source = self.watch_current
            self.watch_current = None
            self.batch_active = False
            self.set_running(False)
            self.refresh_tools_label()
            if item is not None and item.status == "success":
                self.watch_done += 1
                message = (
                    f"خلص الضغط التلقائي: {source.name} "
                    f"({human_size(item.source_size)} ← {human_size(item.output_size or 0)}) "
                    f"في {item.output.name}. الأصل زي ما هو."
                )
                self.set_status(message, "success")
                self.log_line(message)
            else:
                self.watch_failed += 1
                reason = item.message if item is not None else "راجع السجل"
                message = f"ما خلصش الضغط التلقائي لـ{source.name}: {reason}. الأصل زي ما هو ومش هنعيد المحاولة تلقائيًا."
                self.set_status(message, "error")
                self.log_line(message)
            self._set_progress(100 if item is not None and item.status == "success" else 0)
            self.progress_text.configure(
                text=f"تلقائي: خلص {self.watch_done} • فشل {self.watch_failed}")
            if self.watch_enabled:
                self.watch_status_label.configure(
                    text=f"المراقبة شغالة • في الانتظار {len(self.watch_queue)} • خلص {self.watch_done} • فشل {self.watch_failed}",
                    text_color=self.TEAL,
                )
            self.cancelled = False
            self.root.after(300, self._maybe_start_watch_queue)
            return
        self.batch_active = False
        self.set_running(False)
        self.refresh_tools_label()
        report = format_batch_report(self.batch_items)
        success = sum(1 for item in self.batch_items if item.status == "success")
        failed = sum(1 for item in self.batch_items if item.status == "failed")
        self._set_progress(100 if success else 0)
        self.progress_text.configure(text=f"خلص {success} من {len(self.batch_items)}")
        self.set_status(
            f"خلصت المجموعة: نجح {success} من {len(self.batch_items)}"
            + (f"، وفشل {failed} وتخطيناهم. التقرير الكامل تحت." if failed else ". التقرير الكامل تحت."),
            "success" if success and not failed else "error" if not success else "info",
        )
        for line in report.splitlines():
            self.log_line(line)
        append_history("ضغط", f"مجموعة {len(self.batch_items)} ملف", report.splitlines()[0] if report else "")
        messagebox.showinfo(APP_NAME, "\n".join(rtl_text(line) for line in report.splitlines()))
        self.cancelled = False
        self._maybe_start_watch_queue()

    def _start_next_batch_item(self) -> None:
        while self.batch_index < len(self.batch_items):
            item = self.batch_items[self.batch_index]
            item.status = "running"
            try:
                assert self.batch_ffmpeg is not None
                duration = probe_duration_seconds(find_tool("ffprobe"), item.source)
                if self.batch_target is not None and not duration:
                    raise NazzelError("مدة الفيديو غير معروفة، فلا يمكن حساب الحجم المستهدف لهذا الملف.")
                request = CompressRequest(
                    source=item.source,
                    output_dir=item.output.parent,
                    preset=self.batch_preset,
                    max_height_label=self.batch_height,
                    target_mb=self.batch_target,
                    speed=self.batch_speed,
                    encoder=self.current_encoder,
                )
                command, output = build_compress_command(
                    request, self.batch_ffmpeg, duration, planned_output=item.output
                )
            except Exception as exc:
                item.status = "failed"
                item.message = str(exc)
                self.log_line(f"فشل وتخطيناه: {item.source.name} — {exc}")
                self.batch_index += 1
                continue
            self.current_output = output
            self.compress_started = time.monotonic()
            self.paused_total = 0.0
            self.source_size = item.source_size
            self.compress_duration = duration
            total = len(self.batch_items)
            overall = self.batch_index / total * 100
            self._set_progress(overall)
            self.progress_text.configure(text=f"ملف {self.batch_index + 1} من {total} • الإجمالي {overall:.0f}%")
            self.set_status(
                f"جاري ضغط ملف {self.batch_index + 1} من {total}: {item.source.name} "
                f"({human_size(item.source_size)})",
                "working",
            )
            self.log_line(
                f"[{self.batch_index + 1}/{total}] بدأ ضغط {item.source.name} "
                f"({human_size(item.source_size)}) ← {item.output.name}"
            )
            self.process = None
            self.run_command(command, "compress", f"جاري ضغط {item.source.name}")
            return
        self._finish_batch()

    def run_command(self, command: list[str], kind: str, message: str) -> None:
        if self.process is not None and self.process.poll() is None:
            messagebox.showinfo(APP_NAME, "في عملية شغالة بالفعل. استناها تخلص أو اضغط إلغاء.")
            return
        self.process = None
        self.set_running(True)
        if kind == "download" and not self.download_active:
            self._set_progress(None)
            self.progress_text.configure(text="جاري التنزيل…")
            self.set_status(message, "working")
            self.log_line(message)
        threading.Thread(target=self._worker, args=(command, kind), daemon=True).start()

    def _worker(self, command: list[str], kind: str) -> None:
        try:
            self.process = subprocess.Popen(
                command,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                creationflags=ffmpeg_creationflags() if kind == "compress" else getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            assert self.process.stdout is not None
            for line in self.process.stdout:
                self.events.put(("line", (kind, line.rstrip())))
            code = self.process.wait()
            self.events.put(("done", (kind, code)))
        except Exception as exc:
            self.events.put(("error", str(exc)))
        finally:
            self.process = None

    def poll_events(self) -> None:
        try:
            while True:
                event, payload = self.events.get_nowait()
                if event == "line":
                    kind, line = payload  # type: ignore[misc]
                    self.handle_line(kind, line)
                elif event == "done":
                    kind, code = payload  # type: ignore[misc]
                    self.handle_done(kind, code)
                elif event == "parallel_progress":
                    overall, elapsed, eta = payload
                    self._set_progress(overall)
                    speed_text = f" • سرعة {self.last_speed:.2f}x" if self.last_speed else ""
                    self.progress_text.configure(text=f"إجمالي {overall:.0f}%")
                    self.set_status(f"ضغط متوازي ٢: {overall:.0f}% • منقضي {elapsed/60:.1f} دقيقة • {format_eta(eta)}{speed_text}", "working")
                elif event == "parallel_done":
                    self._finish_batch()
                elif event == "encoder_ready":
                    self.current_encoder = str(payload)
                    self.hardware_tried = self.current_encoder != "libx264"
                    self._begin_compress_after_probe()
                elif event == "compress_estimate":
                    token, estimates = payload
                    if token == self.probe_token and estimates and hasattr(self, "compress_estimate_label"):
                        before = sum(a for a, _, _ in estimates); after = sum(b for _, b, _ in estimates)
                        total_duration = sum(d for _, _, d in estimates)
                        low = int(after * 0.85); high = int(after * 1.45)
                        time_range = estimate_time_range_seconds(total_duration, self.speed_var.get())
                        time_text = (f" الوقت المتوقع تقريبًا {format_minutes_range(*time_range)}."
                                     if time_range else "")
                        warn = (" تنبيه: وضع أصغر حجم بطيء جدًا على اللابتوب؛ جرّب سريع لو الوقت أهم."
                                if self.speed_var.get() == "أصغر حجم" else "")
                        self.compress_estimate_label.configure(
                            text=rtl_text(
                                f"تقدير قبل البدء ({self.preset_var.get()} • {self.height_var.get()} • {self.speed_var.get()}): "
                                f"{human_size(before)} ← غالبًا بين {human_size(low)} و{human_size(high)} "
                                f"(الأقرب حوالي {human_size(after)}). "
                                + saving_warning(before, after) + time_text + warn +
                                " الناتج الفعلي يختلف حسب حركة المشاهد وFPS وكودك المصدر والمشفر."))
                elif event == "estimate":
                    total, unknown = payload
                    self.estimated_total = total; self.estimated_unknown = unknown
                    budget = float(self.budget_var.get()) if self.budget_var.get().strip().replace(".", "", 1).isdigit() else None
                    self.estimate_label.configure(text=budget_status(total, budget, unknown) + " التقدير تقريبي وقد يختلف.")
                    self.set_status(self.estimate_label.cget("text"), "info")
                elif event == "update":
                    latest = payload
                    if not latest:
                        self.set_status("ما لقيناش إصدار Desktop منشور على GitHub.", "error")
                    elif parse_version(str(latest.get("tag_name"))) > parse_version(APP_VERSION):
                        url = str(latest.get("html_url") or "")
                        self.set_status(f"في إصدار أحدث: {latest.get('tag_name')}. هيتفتح في المتصفح.", "success")
                        if url.startswith("https://github.com/HossamAldeenHassan/Nazzel-/releases"):
                            webbrowser.open(url)
                    else:
                        self.set_status(f"عندك أحدث إصدار Desktop ({APP_VERSION}).", "success")
                elif event == "update_error":
                    self.set_status(f"تعذر فحص التحديث: {payload}", "error")
                elif event == "error":
                    if self.download_active and self.download_index < len(self.download_items):
                        item = self.download_items[self.download_index]
                        item.status = "failed"
                        item.message = f"تعذر تشغيل yt-dlp: {payload}"
                        self.log_line(f"فشل وتخطيناه: {redact_url(item.url)} — {item.message}")
                        self.download_index += 1
                        self.process = None
                        self.refresh_download_list()
                        self._start_next_download_item()
                    elif self.batch_active and self.batch_index < len(self.batch_items):
                        item = self.batch_items[self.batch_index]
                        item.status = "failed"
                        item.message = f"تعذر تشغيل FFmpeg: {payload}"
                        self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
                        self.batch_index += 1
                        self.process = None
                        self._start_next_batch_item()
                    else:
                        self.set_running(False)
                        self._set_progress(0)
                        self.progress_text.configure(text="حدث خطأ")
                        self.set_status(f"تعذر تشغيل الأداة: {payload}", "error")
                        messagebox.showerror(APP_NAME, str(payload))
        except queue.Empty:
            pass
        self._poll_watch_folder()
        self.root.after(100, self.poll_events)

    def handle_line(self, kind: str, line: str) -> None:
        if kind == "download":
            self.download_lines.append(line)
            if len(self.download_lines) > 500:
                self.download_lines = self.download_lines[-500:]
            percent = parse_download_percent(line)
            if percent is not None:
                if self.download_active and self.download_items:
                    total = len(self.download_items)
                    overall = (self.download_index + percent / 100) / total * 100
                    self._set_progress(overall)
                    self.progress_text.configure(
                        text=f"رابط {self.download_index + 1} من {total} • الإجمالي {overall:.0f}%")
                    self.set_status(
                        f"جاري تنزيل رابط {self.download_index + 1} من {total}… {percent:.1f}%",
                        "working",
                    )
                else:
                    self._set_progress(percent)
                    self.progress_text.configure(text=f"{percent:.0f}%")
                    self.set_status(f"جاري التنزيل… {percent:.1f}%", "working")
            self.log_line(line)
        else:
            if line.startswith("out_time_ms=") and getattr(self, "compress_duration", None):
                try:
                    seconds = int(line.split("=", 1)[1]) / 1_000_000
                    percent = min(100.0, seconds / float(self.compress_duration) * 100)
                    total = max(len(self.batch_items), 1)
                    overall = (self.batch_index + percent / 100) / total * 100
                    item = self.batch_items[self.batch_index] if self.batch_items else None
                    self._set_progress(overall)
                    self.progress_text.configure(
                        text=f"ملف {self.batch_index + 1} من {total} • الإجمالي {overall:.0f}%"
                    )
                    elapsed = max(0.0, (time.monotonic() - self.compress_started - self.paused_total) if self.compress_started else 0)
                    eta = (elapsed * (100 - percent) / percent) if percent > 2 and elapsed > 0 else None
                    speed_text = f" • سرعة {self.last_speed:.2f}x" if self.last_speed else ""
                    total_elapsed = max(0.0, (time.monotonic() - self.batch_started - self.batch_paused_total) if self.batch_started else elapsed)
                    self.set_status(
                        f"جاري ضغط ملف {self.batch_index + 1} من {total}: "
                        f"{item.source.name if item else ''} — {percent:.0f}% • منقضي {format_eta(elapsed).replace('متبقي حوالي ','')} • {format_eta(eta)}{speed_text} • وضع {self.batch_speed} ({self.current_encoder}) • إجمالي منقضي {total_elapsed/60:.1f} دقيقة",
                        "working",
                    )
                except (ValueError, ZeroDivisionError):
                    pass
            elif line.startswith("speed="):
                self.last_speed = parse_ffmpeg_speed(line)
            elif not line.startswith(("frame=", "fps=", "stream_", "bitrate=", "total_size=", "out_time", "dup_frames=", "drop_frames=", "speed=", "progress=")):
                self.log_line(line)

    def handle_done(self, kind: str, code: int) -> None:
        was_cancelled = bool(getattr(self, "cancelled", False))
        self.process = None
        if kind == "compress" and self.batch_active:
            item = self.batch_items[self.batch_index]
            if was_cancelled:
                item.status = "cancelled"
                item.message = "اتلغى بطلبك"
                if remove_file_quietly(item.output):
                    self.log_line(f"اتمسح الملف الجزئي: {item.output.name}")
                for remaining in self.batch_items[self.batch_index + 1:]:
                    if remaining.status == "pending":
                        remaining.status = "skipped"
                        remaining.message = "لم يبدأ بسبب الإلغاء"
                self.log_line(f"اتلغت المجموعة أثناء ضغط {item.source.name}")
                self._finish_batch()
                return
            if code == 0 and item.output.exists() and item.output.stat().st_size > 0:
                item.status = "success"
                item.output_size = item.output.stat().st_size
                item.elapsed_seconds = time.monotonic() - self.compress_started if self.compress_started else None
                item.quality_label = f"{self.batch_preset}/{self.batch_height}/{self.batch_speed}/{self.current_encoder}"
                item.message = "تم"
                self.log_line(
                    f"نجح [{self.batch_index + 1}/{len(self.batch_items)}] {item.source.name}: "
                    f"{human_size(item.source_size)} ← {human_size(item.output_size)} • {item.output.name}"
                )
            elif code == 0:
                item.status = "failed"
                item.message = "FFmpeg انتهى دون رمز خطأ لكن لم ينتج ملفًا"
                self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
            elif self.hardware_tried and self.current_encoder != "libx264":
                self.log_line(f"مشفر كارت الشاشة {self.current_encoder} فشل، بنعيد المحاولة تلقائيًا بالمعالج veryfast…")
                self.current_encoder = "libx264"; self.hardware_tried = False
                try:
                    if item.output.exists(): item.output.unlink()
                except OSError: pass
                item.status = "pending"
                self._start_next_batch_item()
                return
            else:
                item.status = "failed"
                item.message = f"FFmpeg وقف برمز {code}"
                self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
            self.batch_index += 1
            self._start_next_batch_item()
            return

        if kind == "download" and self.download_active:
            item = self.download_items[self.download_index]
            if was_cancelled:
                item.status = "cancelled"
                item.message = "اتلغى بطلبك"
                for remaining in self.download_items[self.download_index + 1:]:
                    if remaining.status == "pending":
                        remaining.status = "skipped"
                        remaining.message = "لم يبدأ بسبب الإلغاء"
                self.log_line(f"اتلغت مجموعة التنزيل أثناء {redact_url(item.url)}")
                self.refresh_download_list()
                self._finish_download_batch()
                return
            output_dir = self.download_output_dir or Path(self.download_dir_var.get()).expanduser()
            success, message, saved = classify_download_result(
                code, was_cancelled, item.url, output_dir,
                self.download_before, self.download_lines,
            )
            if success and saved is not None:
                item.status = "success"
                item.output = saved
                item.output_size = saved.stat().st_size
                item.message = "تم"
                self.log_line(
                    f"نجح [{self.download_index + 1}/{len(self.download_items)}] "
                    f"{saved.name} ({human_size(item.output_size)})"
                )
            elif is_subtitle_rate_limit(self.download_lines) and self.subtitles_var.get() and not self.subtitle_retried:
                self.subtitle_retried = True
                self.log_line("اتخطينا الترجمة بسبب حظر مؤقت 429 من الموقع، وبنكمّل تنزيل الفيديو وحده…")
                try:
                    assert self.download_yt_dlp is not None
                    assert self.download_output_dir is not None
                    try: start_no = max(1, int(self.episode_start_var.get() or "1"))
                    except ValueError: start_no = 1
                    retry_req = DownloadRequest(
                        url=item.url, output_dir=self.download_output_dir, quality=self.download_quality,
                        playlist=self.playlist_var.get(), playlist_items=self.playlist_range_var.get().strip(),
                        subtitles=False, thumbnail=self.thumbnail_var.get(),
                        skip_duplicates=self.skip_dup_var.get(), episode_series=self.series_var.get().strip(),
                        episode_number=start_no + self.download_index,
                    )
                    retry_cmd = build_download_command(
                        retry_req, self.download_yt_dlp, find_tool("ffmpeg"),
                        js_runtime=find_js_runtime(),
                    )
                    self.download_lines = []
                    self.run_command(retry_cmd, "download", f"إعادة تنزيل رابط {self.download_index + 1} من غير ترجمة")
                    return
                except Exception as exc:
                    item.status = "failed"
                    item.message = f"فشل بعد تخطي الترجمة: {exc}"
                    self.log_line(f"فشل وتخطيناه: {redact_url(item.url)} — {item.message}")
            else:
                item.status = "failed"
                item.message = message
                self.log_line(f"فشل وتخطيناه: {redact_url(item.url)} — {message}")
            self.subtitle_retried = False
            self.download_index += 1
            self.refresh_download_list()
            self._start_next_download_item()
            return

        self.set_running(False)
        self.refresh_tools_label()
        if was_cancelled:
            self._set_progress(0)
            self.progress_text.configure(text="اتلغت")
            self.set_status("اتلغت العملية بطلبك.", "info")
            self.log_line("اتلغت العملية بطلبك")
        elif kind == "compress":
            self._set_progress(0)
            self.set_status("انتهى الضغط دون مجموعة نشطة؛ راجع السجل.", "error")
        else:
            output_dir = self.download_output_dir or Path(self.download_dir_var.get()).expanduser()
            success, message, saved = classify_download_result(
                code,
                was_cancelled,
                self.download_url,
                output_dir,
                self.download_before,
                self.download_lines,
            )
            self._set_progress(100 if success else 0)
            self.progress_text.configure(text="خلص" if success else "ما نزلش ملف")
            self.set_status(message, "success" if success else "error")
            self.log_line(message)
            if success and saved is not None:
                self.log_line(f"تم الحفظ في {saved}")
        self.cancelled = False

    @staticmethod
    def _suspend(proc, pause: bool) -> bool:
        try:
            if os.name == "nt":
                import ctypes
                handle = ctypes.windll.kernel32.OpenProcess(0x0800, False, proc.pid)
                if not handle:
                    return False
                func = ctypes.windll.ntdll.NtSuspendProcess if pause else ctypes.windll.ntdll.NtResumeProcess
                result = func(handle)
                ctypes.windll.kernel32.CloseHandle(handle)
                return result == 0
            proc.send_signal(signal.SIGSTOP if pause else signal.SIGCONT)
            return True
        except Exception:
            return False

    def toggle_pause(self) -> None:
        procs = [p for p in ([self.process] + self.parallel_processes) if p is not None and p.poll() is None]
        if not procs:
            self.set_status("مفيش عملية شغالة دلوقتي للإيقاف المؤقت.", "info")
            return
        target = not self.paused
        ok = all(self._suspend(proc, target) for proc in procs)
        if not ok:
            self.set_status("تعذر الإيقاف المؤقت على هذا الجهاز؛ الإلغاء متاح.", "error")
            return
        self.paused = target
        now = time.monotonic()
        if target:
            self.paused_at = now
        elif self.paused_at:
            delta = now - self.paused_at
            self.paused_total += delta
            self.batch_paused_total += delta
            self.paused_at = 0.0
        self.set_status("اتوقفت مؤقتًا — اضغط «استكمال» لما تجهز. الملف الجزئي محفوظ مكانه." if target else "استكملنا الشغل.", "info")
        self.set_running(True)

    def cancel(self) -> None:
        active = self.batch_active or self.download_active or (self.process is not None and self.process.poll() is None) or bool(self.parallel_processes)
        if not active:
            self.set_status("مفيش عملية شغالة للإلغاء.", "info")
            return
        if not messagebox.askyesno(APP_NAME, "تلغي المجموعة كلها؟ اللي خلص هيفضل، والملف الجزئي الحالي هيتمسح، والباقي مش هيبدأ."):
            return
        self.cancelled = True
        if self.paused:
            self.toggle_pause()
        procs = [p for p in ([self.process] + self.parallel_processes) if p is not None and p.poll() is None]
        for proc in procs:
            try:
                proc.terminate()
            except Exception:
                pass
        # delete partial compress output clearly
        if self.current_output is not None and self.batch_active:
            try:
                if self.current_output.exists():
                    self.current_output.unlink()
                    self.log_line(f"اتمسح الملف الجزئي: {self.current_output.name}")
            except OSError:
                self.log_line("الملف الجزئي لسه مقفول وهيتمسح عند إغلاق الأداة أو يدويًا.")
        self.progress_text.configure(text="جاري الإلغاء…")
        self.set_status("جاري إلغاء المجموعة وقتل العملية بأمان…", "working")

    def on_close(self) -> None:
        if self.watch_enabled and self.process is None:
            if not messagebox.askyesno(
                APP_NAME,
                "المراقبة والضغط التلقائي شغالين وهيقفوا لو قفلت البرنامج. تقفل؟",
            ):
                return
        if self.process is not None:
            if not messagebox.askyesno(APP_NAME, "في عملية شغالة. تقفل وتلغيها؟"):
                return
            self.cancel()
        self.root.destroy()


def main() -> int:
    if tk is None or ctk is None:
        print("واجهة Tkinter/CustomTkinter غير متاحة في نسخة Python دي.", file=sys.stderr)
        return 2
    ctk.set_appearance_mode("light")
    ctk.set_default_color_theme("green")
    root = ctk.CTk()
    NazzelApp(root)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
