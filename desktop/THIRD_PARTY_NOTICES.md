# Third-party notices — Nazzel Desktop

Nazzel Desktop itself is not declared open source here because the repository has no project LICENSE chosen by Hossam.

External tools are downloaded separately by `install-tools.ps1`; they are not committed to this repository:

- **yt-dlp** — official Windows executable, pinned in the installer script. Project: https://github.com/yt-dlp/yt-dlp . Review its licence and release notes before redistribution.
- **FFmpeg essentials build from gyan.dev** — static 64-bit Windows build, stated by its publisher as GPLv3. FFmpeg's download page points Windows users to gyan.dev and BtbN builds. The installer copies the build's `LICENSE` and `README.txt` into `tools/` as `FFMPEG-LICENSE.txt` and `FFMPEG-README.txt`. Corresponding-source and redistribution obligations must be satisfied before any public bundled release.
- **CustomTkinter 5.2.2** — MIT licence, bundled into the executable for the modern rounded UI. Project: https://github.com/TomSchimansky/CustomTkinter
- **PyInstaller 6.22.3** — build-time only. Review its licence and bootloader exception before redistribution.

Do not publish a bundled Release until Hossam has tested the Windows artifact and the FFmpeg corresponding-source/licence package has been reviewed.
