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
APP_VERSION = "0.1.1"
VIDEO_EXTENSIONS = {".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v", ".wmv", ".flv", ".mpg", ".mpeg", ".3gp"}
MAX_DOWNLOAD = "4G"
TELEGRAM_HOSTS = {"t.me", "www.t.me", "telegram.me", "www.telegram.me"}
DOWNLOAD_EXTENSIONS = VIDEO_EXTENSIONS | {".mp3", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".flac"}

QUALITY_FORMATS = {
    "أفضل جودة": "bv*+ba/b",
    "حتى 1080p": "bv*[height<=1080]+ba/b[height<=1080]/b",
    "حتى 720p": "bv*[height<=720]+ba/b[height<=720]/b",
    "حتى 480p": "bv*[height<=480]+ba/b[height<=480]/b",
    "صوت MP3 فقط": "ba/b",
}
CRF_PRESETS = {"جودة عالية": 20, "متوازن": 24, "حجم أصغر": 28, "أصغر حجم": 32}
HEIGHT_PRESETS = {"الدقة الأصلية": None, "حتى 1080p": 1080, "حتى 720p": 720, "حتى 480p": 480}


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
    req: CompressRequest, ffmpeg: Path, duration_seconds: float | None
) -> tuple[list[str], Path]:
    source = validate_video_file(str(req.source))
    output_dir = ensure_output_dir(str(req.output_dir))
    if req.preset not in CRF_PRESETS or req.max_height_label not in HEIGHT_PRESETS:
        raise NazzelError("اختيار الضغط أو الدقة غير معروف.")
    output = unique_path(output_dir / f"{source.stem}_compressed.mp4")
    if output.resolve() == source:
        raise NazzelError("ملف الإخراج لا يمكن أن يكون هو الملف الأصلي.")

    command = [str(ffmpeg), "-hide_banner", "-nostdin", "-n", "-i", str(source)]
    max_height = HEIGHT_PRESETS[req.max_height_label]
    if max_height:
        command += ["-vf", f"scale=-2:min(ih\\,{max_height})"]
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

        root.title(f"{APP_NAME} {APP_VERSION}")
        root.geometry("920x700")
        root.minsize(760, 560)
        self._style()

        header = ttk.Frame(root, padding=(22, 18, 22, 8))
        header.pack(fill="x")
        ttk.Label(header, text="نزّل", style="Hero.TLabel").pack(anchor="e")
        ttk.Label(
            header,
            text="تنزيل وضغط فيديو محليًا على جهازك — بلا حساب وبلا سيرفر",
            style="Sub.TLabel",
        ).pack(anchor="e")

        self.tools_label = ttk.Label(header, text="", style="Tools.TLabel")
        self.tools_label.pack(anchor="e", pady=(6, 0))
        self.refresh_tools_label()

        notebook = ttk.Notebook(root)
        notebook.pack(fill="both", expand=True, padx=18, pady=10)
        self.download_tab = ttk.Frame(notebook, padding=18)
        self.compress_tab = ttk.Frame(notebook, padding=18)
        notebook.add(self.download_tab, text="تنزيل")
        notebook.add(self.compress_tab, text="ضغط فيديو")
        self._build_download_tab()
        self._build_compress_tab()

        status = ttk.Frame(root, padding=(18, 4, 18, 14))
        status.pack(fill="x")
        self.progress = ttk.Progressbar(status, maximum=100)
        self.progress.pack(fill="x")
        self.status_label = ttk.Label(status, text="جاهز", style="Sub.TLabel")
        self.status_label.pack(anchor="e", pady=(6, 2))
        self.log = tk.Text(status, height=7, wrap="word", font=("Segoe UI", 10))
        self.log.pack(fill="both", expand=False)
        self.log.configure(state="disabled")

        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.after(100, self.poll_events)

    def _style(self) -> None:
        style = ttk.Style(self.root)
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        bg, card, ink, accent = "#0d2b2e", "#123a3e", "#f4efe6", "#d99058"
        self.root.configure(bg=bg)
        style.configure(".", background=bg, foreground=ink, font=("Segoe UI", 11))
        style.configure("TFrame", background=bg)
        style.configure("TLabel", background=bg, foreground=ink)
        style.configure("Hero.TLabel", font=("Segoe UI", 30, "bold"), foreground=accent)
        style.configure("Sub.TLabel", foreground="#c9d8d5")
        style.configure("Tools.TLabel", foreground="#9fd8c9", font=("Segoe UI", 10))
        style.configure("TNotebook", background=bg, borderwidth=0)
        style.configure("TNotebook.Tab", padding=(22, 9), font=("Segoe UI", 12, "bold"))
        style.configure("TButton", padding=(16, 9), font=("Segoe UI", 11, "bold"))
        style.configure("Accent.TButton", background=accent, foreground="#172126")
        style.configure("TEntry", fieldbackground=card, foreground=ink, padding=8)
        style.configure("TCombobox", fieldbackground=card, foreground=ink, padding=6)

    @staticmethod
    def default_output() -> str:
        return str(Path.home() / "Downloads" / "Nazzel")

    def refresh_tools_label(self) -> None:
        yt = "موجود" if find_tool("yt-dlp") else "غير موجود"
        ff = "موجود" if find_tool("ffmpeg") else "غير موجود"
        self.tools_label.configure(
            text=f"الأدوات المحلية: yt-dlp {yt} • FFmpeg {ff} — عند النقص شغّل install-tools.ps1"
        )

    def _row(self, parent, label: str) -> ttk.Frame:
        ttk.Label(parent, text=label).pack(anchor="e", pady=(10, 4))
        row = ttk.Frame(parent)
        row.pack(fill="x")
        return row

    def _build_download_tab(self) -> None:
        tab = self.download_tab
        ttk.Label(tab, text="الصق الرابط، اختر الجودة، ثم نزّل. نزّل ما تملك حق تنزيله فقط.").pack(anchor="e")
        row = self._row(tab, "رابط الفيديو أو الصوت")
        self.url_var = tk.StringVar()
        ttk.Entry(row, textvariable=self.url_var).pack(side="left", fill="x", expand=True)
        ttk.Button(row, text="لصق", command=self.paste_url).pack(side="right", padx=(8, 0))

        row = self._row(tab, "مجلد الحفظ")
        self.download_dir_var = tk.StringVar(value=self.default_output())
        ttk.Entry(row, textvariable=self.download_dir_var).pack(side="left", fill="x", expand=True)
        ttk.Button(row, text="اختيار", command=lambda: self.choose_dir(self.download_dir_var)).pack(
            side="right", padx=(8, 0)
        )

        row = self._row(tab, "الجودة")
        self.quality_var = tk.StringVar(value="حتى 720p")
        ttk.Combobox(row, textvariable=self.quality_var, values=list(QUALITY_FORMATS), state="readonly").pack(
            side="right", fill="x", expand=True
        )

        actions = ttk.Frame(tab)
        actions.pack(fill="x", pady=22)
        self.download_button = ttk.Button(actions, text="ابدأ التنزيل", style="Accent.TButton", command=self.start_download)
        self.download_button.pack(side="right")
        self.cancel_button = ttk.Button(actions, text="إلغاء", command=self.cancel, state="disabled")
        self.cancel_button.pack(side="right", padx=(0, 10))

    def _build_compress_tab(self) -> None:
        tab = self.compress_tab
        ttk.Label(tab, text="اختر فيديو من جهازك. الضغط محلي، والأصل لا يُحذف ولا يُستبدل.").pack(anchor="e")
        row = self._row(tab, "ملف الفيديو")
        self.source_var = tk.StringVar()
        ttk.Entry(row, textvariable=self.source_var).pack(side="left", fill="x", expand=True)
        ttk.Button(row, text="اختيار ملف", command=self.choose_video).pack(side="right", padx=(8, 0))
        self.source_info = ttk.Label(tab, text="", style="Sub.TLabel")
        self.source_info.pack(anchor="e", pady=(4, 0))

        row = self._row(tab, "مجلد الحفظ")
        self.compress_dir_var = tk.StringVar(value=self.default_output())
        ttk.Entry(row, textvariable=self.compress_dir_var).pack(side="left", fill="x", expand=True)
        ttk.Button(row, text="اختيار", command=lambda: self.choose_dir(self.compress_dir_var)).pack(
            side="right", padx=(8, 0)
        )

        choices = ttk.Frame(tab)
        choices.pack(fill="x", pady=(12, 0))
        ttk.Label(choices, text="الجودة").pack(side="right")
        self.preset_var = tk.StringVar(value="متوازن")
        ttk.Combobox(choices, textvariable=self.preset_var, values=list(CRF_PRESETS), state="readonly", width=16).pack(
            side="right", padx=(8, 18)
        )
        ttk.Label(choices, text="الدقة").pack(side="right")
        self.height_var = tk.StringVar(value="حتى 720p")
        ttk.Combobox(choices, textvariable=self.height_var, values=list(HEIGHT_PRESETS), state="readonly", width=16).pack(
            side="right", padx=(8, 18)
        )
        ttk.Label(choices, text="حجم مستهدف MB (اختياري)").pack(side="right")
        self.target_var = tk.StringVar()
        ttk.Entry(choices, textvariable=self.target_var, width=10).pack(side="right", padx=(8, 0))

        actions = ttk.Frame(tab)
        actions.pack(fill="x", pady=22)
        self.compress_button = ttk.Button(actions, text="ابدأ الضغط", style="Accent.TButton", command=self.start_compress)
        self.compress_button.pack(side="right")
        self.cancel_button2 = ttk.Button(actions, text="إلغاء", command=self.cancel, state="disabled")
        self.cancel_button2.pack(side="right", padx=(0, 10))

    def paste_url(self) -> None:
        try:
            self.url_var.set(self.root.clipboard_get().strip())
        except tk.TclError:
            messagebox.showinfo(APP_NAME, "الحافظة فارغة.")

    def choose_dir(self, variable: "tk.StringVar") -> None:
        chosen = filedialog.askdirectory(initialdir=variable.get() or str(Path.home()))
        if chosen:
            variable.set(chosen)

    def choose_video(self) -> None:
        chosen = filedialog.askopenfilename(
            title="اختر فيديو",
            filetypes=[("ملفات فيديو", "*.mp4 *.mkv *.mov *.webm *.avi *.m4v *.wmv"), ("كل الملفات", "*.*")],
        )
        if chosen:
            self.source_var.set(chosen)
            path = Path(chosen)
            self.source_info.configure(text=f"الحجم الأصلي: {human_size(path.stat().st_size)}")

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
            source = validate_video_file(self.source_var.get())
            target_text = self.target_var.get().strip()
            target = float(target_text) if target_text else None
            duration = probe_duration_seconds(find_tool("ffprobe"), source) if target else None
            request = CompressRequest(
                source=source,
                output_dir=ensure_output_dir(self.compress_dir_var.get()),
                preset=self.preset_var.get(),
                max_height_label=self.height_var.get(),
                target_mb=target,
            )
            command, output = build_compress_command(request, ffmpeg, duration)
            self.current_output = output
            self.source_size = source.stat().st_size
            self.compress_duration = duration or probe_duration_seconds(find_tool("ffprobe"), source)
            self.cancelled = False
        except Exception as exc:
            messagebox.showerror(APP_NAME, str(exc))
            return
        self.run_command(command, "compress", f"بدأ ضغط {source.name} ({human_size(self.source_size or 0)})")

    def run_command(self, command: list[str], kind: str, message: str) -> None:
        if self.process is not None:
            messagebox.showinfo(APP_NAME, "في عملية شغالة بالفعل.")
            return
        self.set_running(True)
        self.progress.configure(mode="indeterminate")
        self.progress.start(12)
        self.status_label.configure(text=message)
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
                    self.set_running(False)
                    self.status_label.configure(text="تعذر تشغيل الأداة")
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
                self.status_label.configure(text=f"جاري التنزيل… {percent:.1f}%")
            self.log_line(line)
        else:
            if line.startswith("out_time_ms=") and getattr(self, "compress_duration", None):
                try:
                    seconds = int(line.split("=", 1)[1]) / 1_000_000
                    percent = min(100.0, seconds / float(self.compress_duration) * 100)
                    self.progress.stop()
                    self.progress.configure(mode="determinate", value=percent)
                    self.status_label.configure(text=f"جاري الضغط… {percent:.1f}%")
                except (ValueError, ZeroDivisionError):
                    pass
            elif not line.startswith(("frame=", "fps=", "stream_", "bitrate=", "total_size=", "out_time", "dup_frames=", "drop_frames=", "speed=", "progress=")):
                self.log_line(line)

    def handle_done(self, kind: str, code: int) -> None:
        self.set_running(False)
        self.refresh_tools_label()
        was_cancelled = bool(getattr(self, "cancelled", False))
        if was_cancelled:
            self.progress.configure(mode="determinate", value=0)
            self.status_label.configure(text="اتلغت العملية")
            self.log_line("اتلغت العملية بطلبك")
        elif kind == "compress":
            if code == 0 and self.current_output and self.current_output.exists() and self.current_output.stat().st_size > 0:
                self.progress.configure(mode="determinate", value=100)
                new_size = self.current_output.stat().st_size
                old = human_size(self.source_size or 0)
                self.status_label.configure(
                    text=f"خلص الضغط: {old} ← {human_size(new_size)} • {self.current_output}"
                )
                self.log_line(f"تم الحفظ في {self.current_output}")
            elif code == 0:
                self.progress.configure(mode="determinate", value=0)
                message = "ما اتعملش ملف مضغوط رغم انتهاء FFmpeg دون رمز خطأ؛ راجع السجل وجرّب مجلد حفظ آخر."
                self.status_label.configure(text=message)
                self.log_line(message)
            else:
                self.progress.configure(mode="determinate", value=0)
                self.status_label.configure(text=f"الأداة وقفت برمز {code}; راجع السجل")
                self.log_line(f"انتهت الأداة برمز {code}")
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
            self.status_label.configure(text=message)
            self.log_line(message)
            if success and saved is not None:
                self.log_line(f"تم الحفظ في {saved}")
        self.cancelled = False

    def cancel(self) -> None:
        if self.process is not None:
            self.cancelled = True
            self.process.terminate()
            self.status_label.configure(text="جاري الإلغاء…")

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
