#!/usr/bin/env python3
"""Nazzel Desktop - local Arabic downloader and video compressor.

Windows-first, no account and no server. External tools (yt-dlp and FFmpeg)
are discovered beside the executable in ``tools/`` first, then on PATH.
All user input reaches those tools as separate argv items; no shell is used.
"""

from __future__ import annotations

import ipaddress
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit

APP_NAME = "نزّل Desktop"
APP_VERSION = "0.1.2"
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


def build_download_command(req: DownloadRequest, yt_dlp: Path, ffmpeg: Path | None) -> list[str]:
    url = validate_url(req.url)
    if req.quality not in QUALITY_FORMATS:
        raise NazzelError("اختيار الجودة غير معروف.")
    output_dir = ensure_output_dir(str(req.output_dir))
    command = [
        str(yt_dlp),
        "--ignore-config",
        "--no-playlist",
        "--restrict-filenames",
        "--max-filesize", MAX_DOWNLOAD,
        "--newline",
        "--progress",
        "--format", QUALITY_FORMATS[req.quality],
        "--output", str(output_dir / "%(title).180B [%(id)s].%(ext)s"),
    ]
    if ffmpeg is not None:
        command += ["--ffmpeg-location", str(ffmpeg.parent)]
    if req.quality == "صوت MP3 فقط":
        if ffmpeg is None:
            raise NazzelError("تحويل الصوت إلى MP3 يحتاج FFmpeg. شغّل install-tools.ps1 أولًا.")
        command += ["--extract-audio", "--audio-format", "mp3", "--audio-quality", "0"]
    else:
        command += ["--merge-output-format", "mp4/mkv"]
    command += ["--", url]
    return command


@dataclass(frozen=True)
class CompressRequest:
    source: Path
    output_dir: Path
    preset: str
    max_height_label: str
    target_mb: float | None = None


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


def build_compress_command(
    req: CompressRequest,
    ffmpeg: Path,
    duration_seconds: float | None,
    planned_output: Path | None = None,
) -> tuple[list[str], Path]:
    source = validate_video_file(str(req.source))
    output_dir = ensure_output_dir(str(req.output_dir))
    if req.preset not in CRF_PRESETS or req.max_height_label not in HEIGHT_PRESETS:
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
    command += ["-map", "0:v:0", "-map", "0:a?", "-c:v", "libx264", "-preset", "medium"]

    if req.target_mb is not None:
        if req.target_mb <= 0:
            raise NazzelError("الحجم المستهدف لازم يكون أكبر من صفر.")
        if not duration_seconds or duration_seconds <= 0:
            raise NazzelError("لا يمكن حساب الحجم المستهدف لأن مدة الفيديو غير معروفة؛ اختر جودة بدلًا منه.")
        total_kbps = (req.target_mb * 8 * 1024) / duration_seconds
        video_kbps = max(100, int(total_kbps - 128))
        command += ["-b:v", f"{video_kbps}k", "-maxrate", f"{video_kbps}k",
                    "-bufsize", f"{video_kbps * 2}k"]
    else:
        command += ["-crf", str(CRF_PRESETS[req.preset])]

    command += [
        "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart",
        "-progress", "pipe:1", "-nostats", "--", str(output),
    ]
    return command, output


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


def collect_folder_videos(raw_folder: str | Path) -> list[Path]:
    """Collect supported videos directly inside an episodes folder."""
    folder = Path(str(raw_folder)).expanduser()
    if not folder.is_dir():
        raise NazzelError("اختر مجلد حلقات موجودًا على الجهاز.")
    candidates = [
        child
        for child in folder.iterdir()
        if child.is_file()
        and child.suffix.lower() in VIDEO_EXTENSIONS
        and not child.stem.lower().endswith("_compressed")
    ]
    if not candidates:
        raise NazzelError("المجلد لا يحتوي ملفات فيديو مدعومة مباشرة بداخله.")
    return collect_video_files(candidates)


def plan_batch_outputs(sources: list[Path], output_dir: Path) -> list[BatchCompressItem]:
    """Reserve one separate, non-overwriting output path per source."""
    output_dir = ensure_output_dir(str(output_dir))
    reserved: set[Path] = set()
    items: list[BatchCompressItem] = []
    for source in sources:
        source = validate_video_file(str(source))
        candidate = output_dir / f"{source.stem}_compressed.mp4"
        number = 2
        while candidate.resolve() in reserved or candidate.exists() or candidate.resolve() == source:
            candidate = output_dir / f"{source.stem}_compressed ({number}).mp4"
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
        (
            f"تقرير ضغط المجموعة: نجح {len(success)} من {len(items)}، "
            f"فشل {len(failed)}، تخطي {len(skipped)}، إلغاء {len(cancelled)}."
        )
    ]
    if success:
        saved = before - after
        percent = (saved / before * 100) if before else 0
        lines.append(
            f"حجم الناجح قبل {human_size(before)} ← بعد {human_size(after)} "
            f"(توفير {human_size(max(saved, 0))}، {percent:.1f}%)."
        )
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


def parse_download_percent(line: str) -> float | None:
    match = re.search(r"\[download\]\s+(\d+(?:\.\d+)?)%", line)
    return float(match.group(1)) if match else None


# ----------------------------- واجهة المستخدم -----------------------------
try:
    import tkinter as tk
    from tkinter import filedialog, messagebox, ttk
except Exception:  # pragma: no cover - بيئة بلا واجهة
    tk = None  # type: ignore[assignment]


class NazzelApp:
    # هوية نزّل: بترولي عميق + كريمي + نحاسي، خطوات واضحة من اليمين.
    BG = "#0b2427"
    SURFACE = "#12363a"
    SURFACE_2 = "#173f43"
    INK = "#f7f1e5"
    MUTED = "#c7d8d3"
    ACCENT = "#e09a5a"
    ACCENT_DARK = "#241a12"
    TEAL = "#7fd1bd"
    DANGER = "#ffb4a2"
    BORDER = "#2b555a"
    FONT = "Segoe UI"

    def __init__(self, root: "tk.Tk") -> None:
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
        self.batch_height = "حتى 720p"
        self.batch_target: float | None = None
        self.compress_duration: float | None = None

        root.title(f"{APP_NAME} {APP_VERSION}")
        root.geometry("1120x900")
        root.minsize(940, 720)
        root.configure(bg=self.BG)
        self._style()

        header = tk.Frame(root, bg=self.BG)
        header.pack(fill="x", padx=24, pady=(8, 2))
        mark = tk.Canvas(header, width=50, height=50, bg=self.BG, highlightthickness=0)
        mark.pack(side="right")
        mark.create_rectangle(2, 2, 48, 48, fill=self.ACCENT, outline="")
        mark.create_line(25, 11, 25, 31, fill=self.ACCENT_DARK, width=6, capstyle="round")
        mark.create_line(15, 23, 25, 33, 35, 23, fill=self.ACCENT_DARK, width=6, capstyle="round", joinstyle="round")
        mark.create_line(14, 40, 36, 40, fill=self.ACCENT_DARK, width=5, capstyle="round")
        title_box = tk.Frame(header, bg=self.BG)
        title_box.pack(side="right", padx=(0, 14))
        tk.Label(
            title_box, text="نزّل", bg=self.BG, fg=self.INK,
            font=(self.FONT, 26, "bold"), anchor="e",
        ).pack(anchor="e")
        tk.Label(
            title_box,
            text="نزّل من رابط، أو اضغط فيديو وحلقات على جهازك — بلا حساب وبلا سيرفر",
            bg=self.BG, fg=self.MUTED, font=(self.FONT, 11), anchor="e",
        ).pack(anchor="e")
        meta = tk.Frame(header, bg=self.BG)
        meta.pack(side="left", anchor="n")
        tk.Label(
            meta, text=f"الإصدار {APP_VERSION}", bg=self.SURFACE, fg=self.TEAL,
            font=(self.FONT, 10, "bold"), padx=12, pady=5,
        ).pack(anchor="w")
        self.tools_label = tk.Label(
            meta, text="", bg=self.BG, fg=self.MUTED,
            font=(self.FONT, 9), anchor="w", justify="left",
        )
        self.tools_label.pack(anchor="w", pady=(6, 0))
        self.refresh_tools_label()

        notebook = ttk.Notebook(root)
        notebook.pack(fill="both", expand=True, padx=24, pady=(4, 8))
        self.download_tab = tk.Frame(notebook, bg=self.BG)
        self.compress_tab = tk.Frame(notebook, bg=self.BG)
        # Tk يرتب التبويبات من اليسار؛ نضيف الضغط أولًا ليظهر التنزيل أقصى اليمين في RTL.
        notebook.add(self.compress_tab, text="  ٢  ضغط فيديو أو حلقات  ")
        notebook.add(self.download_tab, text="  ١  تنزيل من رابط  ")
        notebook.select(self.download_tab)
        self.notebook = notebook
        self.download_inner, self.download_canvas = self._scrollable_tab(self.download_tab)
        self.compress_inner, self.compress_canvas = self._scrollable_tab(self.compress_tab)
        root.bind_all("<MouseWheel>", self._on_mousewheel)
        root.bind_all("<Button-4>", self._on_mousewheel)
        root.bind_all("<Button-5>", self._on_mousewheel)
        self._build_download_tab()
        self._build_compress_tab()

        status_card = tk.Frame(
            root, bg=self.SURFACE, highlightbackground=self.BORDER, highlightthickness=1
        )
        status_card.pack(fill="x", padx=24, pady=(0, 12))
        status_head = tk.Frame(status_card, bg=self.SURFACE)
        status_head.pack(fill="x", padx=16, pady=(6, 0))
        tk.Label(
            status_head, text="الحالة الآن", bg=self.SURFACE, fg=self.TEAL,
            font=(self.FONT, 11, "bold"),
        ).pack(side="right")
        self.progress_text = tk.Label(
            status_head, text="جاهز", bg=self.SURFACE, fg=self.MUTED,
            font=(self.FONT, 10, "bold"),
        )
        self.progress_text.pack(side="left")
        self.status_label = tk.Label(
            status_card, text="اختر تبويبًا من فوق وابدأ بالخطوة رقم ١.",
            bg=self.SURFACE, fg=self.INK, font=(self.FONT, 12, "bold"),
            anchor="e", justify="right", wraplength=1020,
        )
        self.status_label.pack(fill="x", padx=16, pady=(0, 6))
        self.progress = ttk.Progressbar(status_card, maximum=100)
        self.progress.pack(fill="x", padx=16)
        tk.Label(
            status_card, text="السجل والتقرير", bg=self.SURFACE, fg=self.MUTED,
            font=(self.FONT, 9, "bold"), anchor="e",
        ).pack(fill="x", padx=16, pady=(8, 2))
        self.log = tk.Text(
            status_card, height=1, wrap="word", font=(self.FONT, 10),
            bg="#0e2d30", fg=self.INK, insertbackground=self.INK,
            relief="flat", padx=10, pady=8,
        )
        self.log.pack(fill="x", padx=16, pady=(0, 6))
        self.log.configure(state="disabled")

        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.after(100, self.poll_events)

    def _style(self) -> None:
        style = ttk.Style(self.root)
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        style.configure(".", background=self.BG, foreground=self.INK, font=(self.FONT, 11))
        style.configure("TNotebook", background=self.BG, borderwidth=0, tabmargins=(0, 0, 0, 0))
        style.configure(
            "TNotebook.Tab", background=self.SURFACE, foreground=self.MUTED,
            padding=(26, 10), font=(self.FONT, 13, "bold"), borderwidth=0,
        )
        style.map(
            "TNotebook.Tab",
            background=[("selected", self.ACCENT)],
            foreground=[("selected", self.ACCENT_DARK)],
        )
        style.configure(
            "TCombobox", fieldbackground="#0e2d30", background=self.SURFACE_2,
            foreground=self.INK, arrowcolor=self.ACCENT, padding=8,
            font=(self.FONT, 11),
        )
        style.map("TCombobox", fieldbackground=[("readonly", "#0e2d30")], foreground=[("readonly", self.INK)])
        style.configure(
            "Horizontal.TProgressbar", background=self.ACCENT,
            troughcolor="#0e2d30", bordercolor=self.BORDER, thickness=14,
        )

    @staticmethod
    def default_output() -> str:
        return str(Path.home() / "Downloads" / "Nazzel")

    def refresh_tools_label(self) -> None:
        yt = "جاهز" if find_tool("yt-dlp") else "ناقص"
        ff = "جاهز" if find_tool("ffmpeg") else "ناقص"
        self.tools_label.configure(text=f"yt-dlp: {yt}  •  FFmpeg: {ff}")

    def _card(self, parent, step: str, title: str, subtitle: str) -> "tk.Frame":
        card = tk.Frame(
            parent, bg=self.SURFACE, highlightbackground=self.BORDER, highlightthickness=1
        )
        card.pack(fill="x", pady=(0, 8))
        head = tk.Frame(card, bg=self.SURFACE)
        head.pack(fill="x", padx=16, pady=(7, 1))
        tk.Label(
            head, text=step, bg=self.ACCENT, fg=self.ACCENT_DARK,
            font=(self.FONT, 13, "bold"), width=3, pady=3,
        ).pack(side="right")
        titles = tk.Frame(head, bg=self.SURFACE)
        titles.pack(side="right", padx=(0, 12), fill="x", expand=True)
        tk.Label(
            titles, text=title, bg=self.SURFACE, fg=self.INK,
            font=(self.FONT, 14, "bold"), anchor="e",
        ).pack(anchor="e")
        tk.Label(
            titles, text=subtitle, bg=self.SURFACE, fg=self.MUTED,
            font=(self.FONT, 10), anchor="e", justify="right", wraplength=900,
        ).pack(anchor="e")
        body = tk.Frame(card, bg=self.SURFACE)
        body.pack(fill="x", padx=16, pady=(2, 8))
        return body

    def _field_label(self, parent, text: str) -> None:
        tk.Label(
            parent, text=text, bg=self.SURFACE, fg=self.INK,
            font=(self.FONT, 11, "bold"), anchor="e",
        ).pack(fill="x", pady=(4, 5))

    def _hint(self, parent, text: str) -> None:
        tk.Label(
            parent, text=text, bg=self.SURFACE, fg=self.MUTED,
            font=(self.FONT, 9), anchor="e", justify="right", wraplength=980,
        ).pack(fill="x", pady=(6, 0))

    def _button(self, parent, text: str, command, primary: bool = False, width: int | None = None):
        button = tk.Button(
            parent, text=text, command=command,
            bg=self.ACCENT if primary else self.SURFACE_2,
            fg=self.ACCENT_DARK if primary else self.INK,
            activebackground="#eda76f" if primary else "#205057",
            activeforeground=self.ACCENT_DARK if primary else self.INK,
            disabledforeground="#8aa39e",
            font=(self.FONT, 12 if primary else 11, "bold"),
            relief="flat", bd=0, padx=18, pady=7, cursor="hand2",
            width=width,
        )
        return button

    def _entry(self, parent, variable) -> "tk.Entry":
        return tk.Entry(
            parent, textvariable=variable, bg="#0e2d30", fg=self.INK,
            insertbackground=self.INK, relief="flat", font=(self.FONT, 11),
            justify="left",
        )

    def _scrollable_tab(self, tab):
        canvas = tk.Canvas(tab, bg=self.BG, highlightthickness=0, bd=0)
        scrollbar = ttk.Scrollbar(tab, orient="vertical", command=canvas.yview)
        canvas.configure(yscrollcommand=scrollbar.set)
        scrollbar.pack(side="left", fill="y")
        canvas.pack(side="right", fill="both", expand=True)
        inner = tk.Frame(canvas, bg=self.BG)
        window = canvas.create_window((0, 0), window=inner, anchor="nw")
        inner.bind(
            "<Configure>",
            lambda _event: canvas.configure(scrollregion=canvas.bbox("all")),
        )
        canvas.bind(
            "<Configure>",
            lambda event: canvas.itemconfigure(window, width=event.width),
        )
        return inner, canvas

    def _on_mousewheel(self, event) -> None:
        try:
            selected = self.notebook.select()
        except Exception:
            return
        canvas = self.download_canvas if selected == str(self.download_tab) else self.compress_canvas
        if getattr(event, "num", None) == 4:
            delta = -1
        elif getattr(event, "num", None) == 5:
            delta = 1
        else:
            delta = -1 if event.delta > 0 else 1
        canvas.yview_scroll(delta, "units")


    def _build_download_tab(self) -> None:
        inner = self.download_inner
        inner.configure(padx=2, pady=8)

        body = self._card(
            inner, "١", "الصق رابط الفيديو",
            "يوتيوب أو منشور تيليجرام عام. الروابط الخاصة والدعوة تُرفض لحمايتك.",
        )
        row = tk.Frame(body, bg=self.SURFACE)
        row.pack(fill="x")
        self.url_var = tk.StringVar()
        self._entry(row, self.url_var).pack(side="left", fill="x", expand=True, ipady=9)
        self._button(row, "لصق الرابط", self.paste_url).pack(side="right", padx=(10, 0))

        body = self._card(
            inner, "٢", "اختر مكان الحفظ والجودة",
            "الجودة الأقل تنزّل أسرع وتستهلك إنترنت أقل. 360p مناسبة للحلقات الطويلة.",
        )
        columns = tk.Frame(body, bg=self.SURFACE)
        columns.pack(fill="x")
        save_box = tk.Frame(columns, bg=self.SURFACE)
        save_box.pack(side="right", fill="x", expand=True, padx=(14, 0))
        self._field_label(save_box, "هيتحفظ فين؟")
        row = tk.Frame(save_box, bg=self.SURFACE)
        row.pack(fill="x")
        self.download_dir_var = tk.StringVar(value=self.default_output())
        self._entry(row, self.download_dir_var).pack(side="left", fill="x", expand=True, ipady=8)
        self._button(row, "اختيار مجلد", lambda: self.choose_dir(self.download_dir_var)).pack(
            side="right", padx=(8, 0)
        )
        quality_box = tk.Frame(columns, bg=self.SURFACE, width=300)
        quality_box.pack(side="left", fill="x")
        self._field_label(quality_box, "جودة التنزيل")
        self.quality_var = tk.StringVar(value="حتى 720p")
        ttk.Combobox(
            quality_box, textvariable=self.quality_var,
            values=list(QUALITY_FORMATS), state="readonly", width=24,
        ).pack(fill="x", ipady=5)

        body = self._card(
            inner, "٣", "ابدأ التنزيل",
            "هتشوف التقدم تحت. لو تيليجرام لم يعرض ملفًا، هنقول السبب والحل بدل نجاح كاذب.",
        )
        actions = tk.Frame(body, bg=self.SURFACE)
        actions.pack(fill="x")
        self.download_button = self._button(actions, "ابدأ التنزيل الآن", self.start_download, primary=True)
        self.download_button.pack(side="right")
        self.cancel_button = self._button(actions, "إلغاء", self.cancel)
        self.cancel_button.pack(side="right", padx=(0, 10))
        self.cancel_button.configure(state="disabled")
        tk.Label(
            actions, text="نزّل فقط ما تملك حق تنزيله.",
            bg=self.SURFACE, fg=self.MUTED, font=(self.FONT, 10),
        ).pack(side="left")

    def _build_compress_tab(self) -> None:
        inner = self.compress_inner
        inner.configure(padx=2, pady=8)

        body = self._card(
            inner, "١", "اختر فيديو واحد أو حلقات كثيرة",
            "الأصل لا يُحذف ولا يُستبدل. كل حلقة هتطلع في ملف مضغوط منفصل.",
        )
        choices = tk.Frame(body, bg=self.SURFACE)
        choices.pack(fill="x")
        self._button(choices, "ملف واحد", self.choose_video).pack(side="right")
        self._button(choices, "عدة ملفات", self.choose_videos).pack(side="right", padx=(0, 10))
        self._button(choices, "مجلد حلقات كامل", self.choose_episode_folder, primary=True).pack(
            side="right", padx=(0, 10)
        )
        self._button(choices, "مسح الاختيار", self.clear_sources).pack(side="left")
        self.source_var = tk.StringVar()
        self.selection_info = tk.Label(
            body,
            text="لسه ما اخترتش حاجة — ابدأ بزر «مجلد حلقات كامل» لو الحلقات في مجلد واحد.",
            bg="#0e2d30", fg=self.TEAL, font=(self.FONT, 11, "bold"),
            anchor="e", justify="right", padx=12, pady=9,
        )
        self.selection_info.pack(fill="x", pady=(12, 6))
        self.source_list = tk.Listbox(
            body, height=2, bg="#0e2d30", fg=self.INK,
            selectbackground=self.ACCENT, selectforeground=self.ACCENT_DARK,
            relief="flat", font=(self.FONT, 10), activestyle="none",
        )
        self.source_list.pack(fill="x")

        body = self._card(
            inner, "٢", "اختر جودة واحدة لكل الحلقات",
            "360p أصغر حجمًا ومناسبة للموبايل؛ 720p أوضح. الحجم المستهدف اختياري ولكل ملف.",
        )
        columns = tk.Frame(body, bg=self.SURFACE)
        columns.pack(fill="x")
        preset_box = tk.Frame(columns, bg=self.SURFACE)
        preset_box.pack(side="right", fill="x", expand=True, padx=(12, 0))
        self._field_label(preset_box, "توازن الجودة والحجم")
        self.preset_var = tk.StringVar(value="متوازن")
        ttk.Combobox(
            preset_box, textvariable=self.preset_var,
            values=list(CRF_PRESETS), state="readonly",
        ).pack(fill="x", ipady=5)
        height_box = tk.Frame(columns, bg=self.SURFACE)
        height_box.pack(side="right", fill="x", expand=True, padx=(12, 0))
        self._field_label(height_box, "أقصى دقة")
        self.height_var = tk.StringVar(value="حتى 720p")
        ttk.Combobox(
            height_box, textvariable=self.height_var,
            values=list(HEIGHT_PRESETS), state="readonly",
        ).pack(fill="x", ipady=5)
        target_box = tk.Frame(columns, bg=self.SURFACE)
        target_box.pack(side="left", fill="x", expand=True)
        self._field_label(target_box, "حجم مستهدف MB لكل ملف (اختياري)")
        self.target_var = tk.StringVar()
        self._entry(target_box, self.target_var).pack(fill="x", ipady=8)

        body = self._card(
            inner, "٣", "اختر مكان الحفظ وابدأ",
            "هنضغط ملفًا بعد ملف، ولو واحد فشل هنكمل الباقي ونعرض تقريرًا في النهاية.",
        )
        row = tk.Frame(body, bg=self.SURFACE)
        row.pack(fill="x")
        self.compress_dir_var = tk.StringVar(value=self.default_output())
        self._entry(row, self.compress_dir_var).pack(side="left", fill="x", expand=True, ipady=8)
        self._button(row, "اختيار مجلد الحفظ", lambda: self.choose_dir(self.compress_dir_var)).pack(
            side="right", padx=(8, 0)
        )
        actions = tk.Frame(body, bg=self.SURFACE)
        actions.pack(fill="x", pady=(12, 0))
        self.compress_button = self._button(actions, "ابدأ الضغط", self.start_compress, primary=True)
        self.compress_button.pack(side="right")
        self.cancel_button2 = self._button(actions, "إلغاء المجموعة", self.cancel)
        self.cancel_button2.pack(side="right", padx=(0, 10))
        self.cancel_button2.configure(state="disabled")

    def paste_url(self) -> None:
        try:
            self.url_var.set(self.root.clipboard_get().strip())
            self.set_status("اتلصق الرابط. راجع الجودة ومكان الحفظ، ثم اضغط «ابدأ التنزيل الآن».", "info")
        except tk.TclError:
            messagebox.showinfo(APP_NAME, "الحافظة فارغة. انسخ رابط الفيديو أولًا ثم اضغط لصق.")

    def choose_dir(self, variable: "tk.StringVar") -> None:
        chosen = filedialog.askdirectory(initialdir=variable.get() or str(Path.home()))
        if chosen:
            variable.set(chosen)

    def _set_sources(self, sources: list[Path], description: str) -> None:
        self.selected_sources = sources
        self.source_var.set(str(sources[0]) if sources else "")
        self.source_list.delete(0, "end")
        total = 0
        for index, source in enumerate(sources, 1):
            size = source.stat().st_size
            total += size
            self.source_list.insert("end", f"{index}. {source.name}  —  {human_size(size)}")
        if sources:
            self.selection_info.configure(
                text=f"تم اختيار {len(sources)} ملف ({description}) • الحجم الكلي {human_size(total)}",
                fg=self.TEAL,
            )
            self.compress_button.configure(
                text=f"ابدأ ضغط {len(sources)} ملف" if len(sources) > 1 else "ابدأ ضغط الملف"
            )
            self.set_status(
                f"اخترت {len(sources)} ملف. دلوقتي اختر الجودة في الخطوة ٢ ومكان الحفظ في الخطوة ٣.",
                "info",
            )
        else:
            self.selection_info.configure(
                text="لسه ما اخترتش حاجة — ابدأ بزر «مجلد حلقات كامل» لو الحلقات في مجلد واحد.",
                fg=self.TEAL,
            )
            self.compress_button.configure(text="ابدأ الضغط")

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
                self._set_sources(collect_folder_videos(chosen), "مجلد حلقات")
            except Exception as exc:
                messagebox.showerror(APP_NAME, str(exc))

    def clear_sources(self) -> None:
        self._set_sources([], "")
        self.set_status("اتمسح الاختيار. اختر ملفًا أو عدة ملفات أو مجلد حلقات من الخطوة ١.", "info")

    def set_status(self, message: str, kind: str = "info") -> None:
        colors = {
            "info": self.INK,
            "success": self.TEAL,
            "error": self.DANGER,
            "working": self.ACCENT,
        }
        self.status_label.configure(text=message, fg=colors.get(kind, self.INK))

    def set_running(self, running: bool) -> None:
        state = "disabled" if running else "normal"
        self.download_button.configure(state=state)
        self.compress_button.configure(state=state)
        cancel_state = "normal" if running else "disabled"
        self.cancel_button.configure(state=cancel_state)
        self.cancel_button2.configure(state=cancel_state)
        if not running:
            self.progress.stop()

    def log_line(self, text: str) -> None:
        clean = re.sub(r"https?://\S+", lambda m: redact_url(m.group(0)), text).strip()
        if not clean:
            return
        self.log.configure(state="normal")
        self.log.insert("end", clean + "\n")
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
            request = DownloadRequest(
                url=validate_url(self.url_var.get()),
                output_dir=ensure_output_dir(self.download_dir_var.get()),
                quality=self.quality_var.get(),
            )
            command = build_download_command(request, yt_dlp, find_tool("ffmpeg"))
        except Exception as exc:
            self.set_status(str(exc), "error")
            messagebox.showerror(APP_NAME, str(exc))
            return
        self.current_output = None
        self.source_size = None
        self.cancelled = False
        self.download_url = request.url
        self.download_output_dir = request.output_dir
        self.download_before = snapshot_output_files(request.output_dir)
        self.download_lines = []
        self.run_command(command, "download", f"بدأ التنزيل من {redact_url(request.url)}")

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
            # إعادة تحقق قبل البدء لو ملف اتنقل أو اتحذف بعد الاختيار.
            sources = collect_video_files(sources)
            target_text = self.target_var.get().strip()
            target = float(target_text) if target_text else None
            if target is not None and target <= 0:
                raise NazzelError("الحجم المستهدف لازم يكون أكبر من صفر، أو اتركه فارغًا.")
            output_dir = ensure_output_dir(self.compress_dir_var.get())
            self.batch_items = plan_batch_outputs(sources, output_dir)
            self.batch_index = 0
            self.batch_active = True
            self.batch_ffmpeg = ffmpeg
            self.batch_preset = self.preset_var.get()
            self.batch_height = self.height_var.get()
            self.batch_target = target
            self.cancelled = False
        except Exception as exc:
            self.batch_active = False
            self.set_status(str(exc), "error")
            messagebox.showerror(APP_NAME, str(exc))
            return
        self.set_running(True)
        self.progress.stop()
        self.progress.configure(mode="determinate", value=0)
        self.progress_text.configure(text=f"٠ من {len(self.batch_items)}")
        self.log_line(
            f"بدأ ضغط مجموعة: {len(self.batch_items)} ملف، جودة {self.batch_preset}، "
            f"دقة {self.batch_height}. الأصول لن تُمس."
        )
        self._start_next_batch_item()

    def _finish_batch(self) -> None:
        self.batch_active = False
        self.set_running(False)
        self.refresh_tools_label()
        report = format_batch_report(self.batch_items)
        success = sum(1 for item in self.batch_items if item.status == "success")
        failed = sum(1 for item in self.batch_items if item.status == "failed")
        self.progress.stop()
        self.progress.configure(mode="determinate", value=100 if success else 0)
        self.progress_text.configure(text=f"خلص {success} من {len(self.batch_items)}")
        self.set_status(
            f"خلصت المجموعة: نجح {success} من {len(self.batch_items)}"
            + (f"، وفشل {failed} وتخطيناهم. التقرير الكامل تحت." if failed else ". التقرير الكامل تحت."),
            "success" if success and not failed else "error" if not success else "info",
        )
        for line in report.splitlines():
            self.log_line(line)
        messagebox.showinfo(APP_NAME, report)
        self.cancelled = False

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
            self.source_size = item.source_size
            self.compress_duration = duration
            total = len(self.batch_items)
            overall = self.batch_index / total * 100
            self.progress.stop()
            self.progress.configure(mode="determinate", value=overall)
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
        if kind == "download":
            self.progress.configure(mode="indeterminate")
            self.progress.start(12)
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
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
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
                elif event == "error":
                    if self.batch_active and self.batch_index < len(self.batch_items):
                        item = self.batch_items[self.batch_index]
                        item.status = "failed"
                        item.message = f"تعذر تشغيل FFmpeg: {payload}"
                        self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
                        self.batch_index += 1
                        self.process = None
                        self._start_next_batch_item()
                    else:
                        self.set_running(False)
                        self.progress.stop()
                        self.progress.configure(mode="determinate", value=0)
                        self.progress_text.configure(text="حدث خطأ")
                        self.set_status(f"تعذر تشغيل الأداة: {payload}", "error")
                        messagebox.showerror(APP_NAME, str(payload))
        except queue.Empty:
            pass
        self.root.after(100, self.poll_events)

    def handle_line(self, kind: str, line: str) -> None:
        if kind == "download":
            self.download_lines.append(line)
            if len(self.download_lines) > 500:
                self.download_lines = self.download_lines[-500:]
            percent = parse_download_percent(line)
            if percent is not None:
                self.progress.stop()
                self.progress.configure(mode="determinate", value=percent)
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
                    self.progress.stop()
                    self.progress.configure(mode="determinate", value=overall)
                    self.progress_text.configure(
                        text=f"ملف {self.batch_index + 1} من {total} • الإجمالي {overall:.0f}%"
                    )
                    self.set_status(
                        f"جاري ضغط ملف {self.batch_index + 1} من {total}: "
                        f"{item.source.name if item else ''} — {percent:.0f}%",
                        "working",
                    )
                except (ValueError, ZeroDivisionError):
                    pass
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
                item.message = "تم"
                self.log_line(
                    f"نجح [{self.batch_index + 1}/{len(self.batch_items)}] {item.source.name}: "
                    f"{human_size(item.source_size)} ← {human_size(item.output_size)} • {item.output.name}"
                )
            elif code == 0:
                item.status = "failed"
                item.message = "FFmpeg انتهى دون رمز خطأ لكن لم ينتج ملفًا"
                self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
            else:
                item.status = "failed"
                item.message = f"FFmpeg وقف برمز {code}"
                self.log_line(f"فشل وتخطيناه: {item.source.name} — {item.message}")
            self.batch_index += 1
            self._start_next_batch_item()
            return

        self.set_running(False)
        self.refresh_tools_label()
        self.progress.stop()
        if was_cancelled:
            self.progress.configure(mode="determinate", value=0)
            self.progress_text.configure(text="اتلغت")
            self.set_status("اتلغت العملية بطلبك.", "info")
            self.log_line("اتلغت العملية بطلبك")
        elif kind == "compress":
            # مسار احتياطي لو وصل حدث ضغط خارج مجموعة.
            self.progress.configure(mode="determinate", value=0)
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
            self.progress.configure(mode="determinate", value=100 if success else 0)
            self.progress_text.configure(text="خلص" if success else "ما نزلش ملف")
            self.set_status(message, "success" if success else "error")
            self.log_line(message)
            if success and saved is not None:
                self.log_line(f"تم الحفظ في {saved}")
        self.cancelled = False

    def cancel(self) -> None:
        if self.process is not None and self.process.poll() is None:
            self.cancelled = True
            self.process.terminate()
            self.progress_text.configure(text="جاري الإلغاء…")
            self.set_status("جاري إلغاء العملية الحالية…", "working")
        elif self.batch_active:
            self.cancelled = True
            self.set_status("جاري إلغاء المجموعة…", "working")


    def on_close(self) -> None:
        if self.process is not None:
            if not messagebox.askyesno(APP_NAME, "في عملية شغالة. تقفل وتلغيها؟"):
                return
            self.cancel()
        self.root.destroy()


def main() -> int:
    if tk is None:
        print("Tkinter غير متاح في نسخة Python دي.", file=sys.stderr)
        return 2
    root = tk.Tk()
    NazzelApp(root)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
