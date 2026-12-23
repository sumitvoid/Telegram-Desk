<div align="center">
  <img src="docs/icon.png" width="112" height="112" alt="Telegram Desk" />
  <h1>Telegram Desk</h1>
  <p><strong>Unofficial Telegram for Android (13.4.6 / 7421)</strong> with native Telegram Desktop <code>tdata</code> login, universal archive scanning, SpamBot status rings, and Clear Chats.</p>
  <p>
    <a href="https://github.com/sumitvoid/Telegram-Desk/actions">
      <img src="https://img.shields.io/github/actions/workflow/status/sumitvoid/Telegram-Desk/build.yml?label=APK%20Build&logo=githubactions" alt="Build Status" />
    </a>
    <img src="https://img.shields.io/badge/Version-13.4.6%20(7421)-18181B" alt="Version 13.4.6" />
    <img src="https://img.shields.io/badge/ABI-arm64--v8a-2ECC71" alt="arm64-v8a" />
    <img src="https://img.shields.io/badge/License-GPLv2-blue" alt="GPLv2" />
  </p>
</div>

---

## Notice

**Telegram Desk** is an **unofficial** fork based on the open-source [TelegramMessenger/Telegram-Android](https://github.com/TelegramMessenger/Telegram-Android) (`13.4.6`, version code `7421`).

- Package name: `org.telegram.desk` *(installs alongside official Play Store Telegram without conflicting)*
- App name: `Telegram Desk`
- Default icon: Obsidian-black (`#18181B` → `#050507`) adaptive & legacy launcher icons

---

## Features

- **Native Telegram Login UI** — Official phone-number login experience preserved, with a top-right **Settings gear icon** opening a native Telegram popup menu:
  - **Login via TData** — Pick any `tdata` folder via Android's file manager (`ACTION_OPEN_DOCUMENT_TREE`) to log straight in without an OTP.
  - **Scan TData** — Pick an archive file to scan and inspect accounts live.
- **Universal `tdata` Format Support** — Pure-Java `TdataImporter` decrypting `key_datas` / `D877F783D5D3EF8Cs` using TDF MD5 verification, RFC 2898 PBKDF2-HMAC-SHA512 (raw `byte[]`), and AES-256-IGE. Supports both standard `QByteArray`-framed `lskMtpAuthorization (0x4B)` blocks (32-bit & 64-bit user IDs) and unframed legacy payloads.
- **Universal Archive Scanner (`libarchive`)** — Powered by [`me.zhanghai.android.libarchive:library:1.1.6`](https://github.com/zhanghai/libarchive-android) supporting **`.zip`**, **`.rar` (RAR2/3/4 and RAR5)**, **`.7z`**, **`.tar`**, **`.tar.gz`**, **`.tar.xz`**, **`.tar.bz2`**, **`.cab`**, and more.
- **Unified `TData Scanner` UI**:
  - Seamless home-style header with **`TData Scanner`**, live `X active • Y inactive` and `X / Y scanning` stats, and a **live search bar** (filter by name, `@username`, or phone number).
  - Smooth **one-by-one** account streaming with a bottom-right blue loader FAB while scanning.
  - **Instagram-story-style circular status ring** around each profile picture:
    - 🟢 **Green** (`#2ECC71`) — Clean
    - 🟡 **Yellow** (`#FBC02D`) — Temp Limit
    - 🔴 **Red** (`#E53935`) — Spam
    - ⚪ **White** (`#FFFFFF`) — Frozen
  - Circular avatar (real photo → stripped thumbnail → initials fallback), display name + Premium star, `@username` (or formatted phone number), and country flag + calling code pill from Telegram's built-in `assets/countries.txt`.
- **Single-Tap Login & Clear Chats**:
  - **Tap** any account card to log directly into that account.
  - **Long-press** to select one or more accounts, then tap the top-right settings gear → **Clear Chats** to leave all channels/supergroups, leave & delete basic groups, and delete/revoke private & bot chats.
- **Smooth & Reliable** — All decryption, archive extraction, network verification, SpamBot checks, chat clearing, and native cleanup run off the UI thread and off `Utilities.globalQueue` on dedicated low-priority background threads with explicit timeouts.

---

## Download Prebuilt APK

Every push to `main` (and manual **workflow_dispatch**) builds the APK on GitHub Actions and publishes it as an artifact:

1. Open the [**Actions**](https://github.com/sumitvoid/Telegram-Desk/actions) tab.
2. Select the latest successful **Build Telegram Desk APK** workflow run.
3. Download **`Telegram-Desk-APK`** from the **Artifacts** section.

---

## Building from Source

### Requirements
- JDK 17
- Android SDK 36 (`platforms;android-36`, `build-tools;36.0.0`)
- Android NDK `27.2.12479018`
- CMake `3.22.1`, Ninja, `ccache`

### Commands

```bash
git clone --recursive https://github.com/sumitvoid/Telegram-Desk.git
cd Telegram-Desk
./gradlew :TMessagesProj_App:assembleAfatDebug --no-daemon -PtargetAbis=arm64-v8a
```

The APK is output to:

```text
TMessagesProj_App/build/outputs/apk/afat/debug/app.apk
```

### Build Speed Optimizations
- Defaults to **`arm64-v8a`** (override via `-PtargetAbis=arm64-v8a,armeabi-v7a` or the `workflow_dispatch` input).
- Debug/CI builds enable **`TELEGRAM_FAST_BUILD=ON`** in `CMakeLists.txt` (disables `-flto=full` and `-g`, sets `ndk.debugSymbolLevel = 'NONE'`).
- Wired up with **`ccache`**, GitHub Actions cache, and `org.gradle.caching=true` (~10m repeat CI builds).

---

## Upstream & License

Based on [TelegramMessenger/Telegram-Android](https://github.com/TelegramMessenger/Telegram-Android) and licensed under **GNU GPL v2 or later** — see [LICENSE](LICENSE).

> **Note for developers:** Like upstream Telegram Android, this repository includes dummy reproducible-build keys (`release.keystore`, `google-services.json`, and default `BuildVars.java` values). Replace them with your own credentials before distributing publicly.
