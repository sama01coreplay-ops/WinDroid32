# WinDroid32 upstream base

This fork's identity and the exact upstream points it builds on. Update this
file whenever a new upstream merge is taken.

| Piece | Value |
|---|---|
| App | **WinDroid32** — `io.github.sama01coreplayops.windroid32`, version 0.1.0 (code 1) |
| Final repo | `sama01coreplay-ops/WinDroid32` |
| Build mirror | `sama01coreplay-ops2/WinDroid32` |
| Code base | `WindySha/WinDroid` `main` @ `e7816b101f03fefb8fce4865400556ccb3766add` (2026-12-30) |
| Kernel reference | `everettjf/PocketNT` @ `e275be1d36e4d42ff2e310bbe7e10d11` (the WinDroid kernel derives from PocketNT's; PocketNT's Windows 11 mode is not part of WinDroid32 v1) |
| Leaked pack reference | `windows.w10p` from WindySha/WinDroid Release `v0.7.6`, 672,366,957 bytes, SHA-256 `699642fe3120616318868dd790d2729b856e0faeaf6e6513431a5ec1a80624f9` (kept outside the repo; reference only, never redistributed) |
| Build environment | GitHub Codespace `windroid32-build-*` on the ops2 fork (see `scripts/codespace-setup.sh`), Actions for release builds |

## Own signing

Releases are signed with this project's own key (`ANDROID_KEYSTORE` secret),
with `WINDROID_LINEAGE=none` — no upstream signing lineage is carried over.

## Third-party pieces vendored or used as tools

| Piece | License | Use |
|---|---|---|
| `tools/ffu2img.py` (t0x0/random) | MIT (`tools/LICENSE-ffu2img.txt`) | FFU → raw img conversion on the build machine |
| phnt headers (winsiderss/phnt) | MIT | NT API structures for kernel/diagnostic builds — vendored when M1 lands |
| hivex (libguestfs) | LGPL-2.1 | Offline registry hive patching on the build machine (system package, not shipped) |

Historical upstream code, docs and release notes keep their original
attribution (WindySha/WinDroid, GPL-3.0 — see `LICENSE`).
