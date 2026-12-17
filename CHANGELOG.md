# Changelog

## 2.1.0 · First Public Release · 2026-12-17

- Keep `com.example.videoanalyzer`, increment version code from 8 to 9 and retain the release signing identity.
- Package the supplied VA artwork as launcher, round, adaptive, themed and notification assets. Keep the full-resolution master and deterministic icon tool.
- Show a full SRT URL for copy actions. Distinguish relay input and output, IPv4-only fields, connection failures, media probing and pre-display states.
- Keep the same video view during release-mode rotation. Split wide windows and keep controls scrollable on short screens. Stack relay switches and experiment actions where needed.
- Label CPU usage as 100% per core. Use elapsed intervals for rates. Space quality sampling with a fixed delay to avoid bursts after scheduler stalls.
- Exclude informational native media logs from release builds and remove routine endpoint logs. Map native compile paths to relative names.
- Bundle notices, pinned native sources and relinking instructions. Add a standalone public source snapshot, bilingual guides and host-side checks.

## 2.0.1

Preserve the live demuxer across incomplete initial video discovery. Bound startup after input arrives. Bind eligible SRT UDP sockets to the selected Wi-Fi network. Add opt-in diagnostic tooling for debug builds.

## 2.0.0

Add one-to-many forwarding, Caller mode, peer statistics and relay experiment files.

## 1.5.x

Introduce network and media charts, experiment sessions, CSV export and Wi-Fi address helpers.

## 1.0.0

Direct LibSRT reception, FFmpeg H.264 CPU decoding, SurfaceView presentation and AAC playback via AudioTrack.
