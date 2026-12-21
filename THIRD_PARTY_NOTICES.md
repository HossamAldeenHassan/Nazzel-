# Third-party notices

Nazzel uses yt-dlp through youtubedl-android and bundles FFmpeg in the full variant.
Those components keep their own licences and notices. Before publishing a public
release, include the exact licence texts supplied by the resolved dependency
versions and verify FFmpeg build configuration and corresponding-source duties.
The app updates yt-dlp from the upstream stable channel before the first
network extraction/download (the library bundles an old yt-dlp), then
checks weekly when automatic tool updates are enabled in Settings. That
downloads executable tool code from the yt-dlp release channel; disable
automatic updates in Settings if you do not trust that channel, and note
the first-update migration still runs once so TikTok extraction can work.

Local video compression uses AndroidX Media3 Transformer/Effect/Common
1.11.1 (Apache License 2.0) with the device MediaCodec H.264/AAC encoders.
