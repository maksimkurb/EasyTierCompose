English | [Русский](README.ru.md)

# EasyTier Compose

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-android-green.svg)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.10-purple.svg)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-BOM%202026.02-blue.svg)](https://developer.android.com/jetpack/compose)

An Android client for [EasyTier](https://github.com/EasyTier/EasyTier), the decentralized mesh VPN written in Rust.
It is a single-activity Jetpack Compose app that wraps the EasyTier core through JNI and adds native profile
management, network orchestration and two ways of attaching the virtual network to the system (TUN modes).

## Features

- **Pure Compose UI** — Material 3 with an adaptive layout (NavigationBar on phones, NavigationRail on tablets)
- **Two TUN modes** — `VPN_SERVICE` (no root, system VPN consent) and `ROOT_TUN` (root process with a real `easytier0` interface)
- **JNI facade** — app code never touches native symbols directly; everything goes through `core.EasyTierJni`
- **DataStore persistence** — multiple profiles plus the selected one, with automatic recovery from corrupted data
- **Full configuration editor** — sectioned form covering all EasyTier core fields (General / Network & Peers / Routing / IPv6 /
  Port Forwards / VPN Portal / Secure Mode / STUN & Whitelists / Flags — General / P2P / KCP / QUIC); the generated
  structured TOML is validated by the native `parseConfig`
- **Configuration import** — import a TOML file, a TOML URL, or an EasyTier configuration share link
  (`https://easytier.cn/comp_cfg?...`); imported profiles remember the source URL and are re-read automatically
  before connecting when the saved copy is older than 30 minutes (can be switched off per profile), or on demand
  from the editor. A failed refresh is silent: the saved configuration is used.
- **Web-managed profiles (config server)** — *Profiles → Connect to config server* creates a profile for an
  EasyTier-web dashboard. The core's own config-server client connects, heartbeats and applies the network
  configuration the dashboard delivers; the app only drives its lifecycle and attaches the TUN. Connect shows
  each step under the status card (connecting to the config server and downloading the configuration, waiting
  for the configuration or for approval, applying it, creating the VPN); tapping the card again cancels at once.
  Every received configuration is cached on the device, and a running configuration is re-read every 30 seconds
  so server-side changes reach the cache too. When the server is unreachable or refuses the device for about
  12 seconds (40 seconds when it accepts the device but has not sent a configuration yet), the cached
  configuration is started; a configuration that arrives later replaces it. Without a cache the app keeps
  waiting (e.g. for an administrator's approval) until you disconnect. The dashboard shows the server state —
  including a rejected TLS certificate, a rejected token or invite and a blocked device, with the server's
  message — whether the running configuration is live or cached, and the last sync time. A network deleted by
  the server turns the VPN off until the server sends a new one. Root TUN mode is not available for these
  profiles (the client runs in the app process); use VPN Service or No TUN. When the server blocks the device or
  deletes its network, the cached configuration is deleted too.
- **QR scanning** — *Profiles → Scan QR code* reads a config-server invite (such as EasyPlane's
  `wss://host/<token>`), a share link or a TOML link. An `https://` link with a path is ambiguous, so the app asks.
  The camera is used only while scanning and frames are processed on the device.
- **Magic DNS** — EasyTier's built-in DNS (`100.100.100.101`) in both TUN modes; `ROOT_TUN` additionally switches the system DNS through the root shell
- **Peers screen** — runtime peers with virtual IP, latency, tunnel protocol, packet loss, NAT type and cost (direct / relay)
- **Global overrides** — TUN device name, `no_tun` and SOCKS5 (port and listen address) shared by all profiles
- **Hostname auto-fill** — falls back to the Android device name when a profile leaves it blank (same as the core's `get_hostname`)
- **Coroutine orchestration** — `SupervisorJob + Mutex` serializes the runtime state machine and avoids races
- **Localized** — English and Russian (plus Chinese); per-app language on Android 13+

## Screenshots

<table>
  <tr>
    <td width="50%" align="center"><b>Dashboard</b></td>
    <td width="50%" align="center"><b>Profiles</b></td>
  </tr>
  <tr>
    <td><img src="docs/dashboard.png" alt="Dashboard"></td>
    <td><img src="docs/profiles.png" alt="Profiles"></td>
  </tr>
  <tr>
    <td align="center"><b>Peers</b></td>
    <td align="center"><b>Settings</b></td>
  </tr>
  <tr>
    <td><img src="docs/peers.png" alt="Peers"></td>
    <td><img src="docs/settings.png" alt="Settings"></td>
  </tr>
</table>

## TUN modes

| | `VPN_SERVICE` | `ROOT_TUN` |
|---|---|---|
| Implementation | `VpnService.Builder` | `/dev/net/tun` + netlink |
| Permission | system VPN consent dialog | root (libsu `RootService` IPC) |
| Foreground service | `specialUse` | no (runs inside the root process) |
| Magic DNS | supported (`100.100.100.101`) | supported (plus `settings put global dns1` to switch the system DNS) |
| Device name | Android VPN (virtual) | `easytier0` (real interface) |

A third option, `NO_TUN`, runs the core without a TUN device (for SOCKS5 / port-forward only setups).
`ROOT_TUN` needs a rooted device and a root grant for the app. Details are in [AGENTS.md](AGENTS.md).

## Install

### F-Droid repository

Add this repository to F-Droid (or Droidify, Neo Store, ...):

```
https://maksimkurb.github.io/EasyTierCompose/fdroid/repo
```

Verify the repository signing-key fingerprint before trusting it. The fingerprint is generated by CI on every
publish and shown in the job summary and in the published
[`repo-info.md`](https://maksimkurb.github.io/EasyTierCompose/fdroid/repo-info.md):

```
SHA-256: <filled in by CI, see repo-info.md>
```

Direct link (replace the placeholder with the fingerprint):
`https://maksimkurb.github.io/EasyTierCompose/fdroid/repo?fingerprint=<FINGERPRINT>`

### APK

Signed per-ABI APKs and their SHA-256 sums are attached to each
[GitHub release](https://github.com/maksimkurb/EasyTierCompose/releases).
The APK signing key is different from the F-Droid repository key, so an app installed from one
source cannot be updated from the other without reinstalling.

## Building from source

### Prerequisites

| Tool | Notes |
|---|---|
| JDK 21 | Gradle's daemon JVM is pinned to 21 (`gradle/gradle-daemon-jvm.properties`; downloaded by the foojay resolver if missing) |
| Android SDK | platform 37, build-tools 37.0.0; accept the licenses (`sdkmanager --licenses`) |
| Android NDK `30.0.16248370` and CMake `4.1.2` | installed by AGP on demand once the licenses are accepted |
| Rust 1.95 (via [rustup](https://rustup.rs)) | version pinned by `EasyTier-Core/rust-toolchain.toml` |
| `cargo-ndk` | `cargo install cargo-ndk --locked` |
| `protoc` | Protocol Buffers compiler, from your package manager |
| git | the EasyTier core is a submodule |

Install the Rust pieces once (the build never installs anything for you, it only checks and tells you what is missing):

```bash
rustup toolchain install 1.95 --profile minimal \
  -t aarch64-linux-android -t armv7-linux-androideabi -t x86_64-linux-android
cargo install cargo-ndk --locked
```

### Build

```bash
git clone --recurse-submodules https://github.com/maksimkurb/EasyTierCompose.git
cd EasyTierCompose
# already cloned without submodules?
git submodule update --init --recursive

./gradlew :app:assembleDebug      # debug APKs (one per ABI)
./gradlew :app:assembleRelease    # release APKs (signed if credentials are configured, see below)
./gradlew :app:testDebugUnitTest  # unit tests
```

The first build compiles the EasyTier core with `cargo-ndk` for `arm64-v8a`, `armeabi-v7a` and `x86_64`
(this takes a while, see the table below). The result goes to `app/build/generated/rustJniLibs/<abi>/` and is wired into
the APK automatically. It is incremental: nothing is rebuilt unless the submodule commit, the core sources, the ABI list,
the NDK or the patch list change.

| Gradle property | Meaning |
|---|---|
| `-PrustAbis=arm64-v8a,x86_64` | build only some ABIs (faster local iteration; default: all three) |
| `-PskipRustBuild -PrustJniLibsDir=<dir>` | skip Cargo and package an already built `<dir>/<abi>/libeasytier_android_jni.so` (used by CI) |
| `-PrustPatches=<file>[,<file>]` | also apply optional patches from [`patches/`](patches/README.md) to the core during the build (the required ones in `patches/required.txt`, such as verified TLS for the config server, are always applied) |

`./gradlew :app:buildRustJniLibs` builds only the native libraries.

Release signing: copy `keystore.properties.example` to `keystore.properties` (git-ignored) or set
`KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Without credentials the release APKs are left unsigned.

Publishing (CI, signing keys, F-Droid repository): [docs/RELEASING.md](docs/RELEASING.md).

## Privacy

- The app contains **no telemetry, analytics, crash reporting, ads or Google services**.
- The only network requests made by the app code itself are for profile configuration links: the user-triggered
  **Import from link** on the Profiles screen, **Refresh from link** in a profile editor, and — only when you
  connect — an automatic re-read of that same HTTP(S) URL for profiles imported from a link that still have
  *Auto-refresh* switched on (at most once per 30 minutes, only when the saved copy is stale). The request is a
  plain HTTP(S) `GET` of exactly that URL; no other data is sent, and a failure falls back to the saved copy.
  EasyTier configuration share links are decoded locally and make no request.
- **Web-managed profiles** connect only to the config-server endpoint you typed in. There is no default or
  built-in server. While such a profile is connected, the EasyTier core's config-server client sends the standard
  protocol messages to that server: the endpoint's user token, a random per-install machine ID, the device
  hostname (the profile's hostname, auto-filled from the Android device name when blank), the app/core version,
  the device OS description and the IDs of the network instances it runs. The server answers with the network
  configurations, which are applied by the core. Beyond that, the config-server client contacts nothing else:
  there is no sync in the background while the profile is stopped, and the app has no server-side account
  handling of its own. (Traffic to the network's peers and to STUN servers is described below.)
- The last configuration received from a config server is cached in the app's private storage and replayed
  locally when the server is unreachable. Like any profile it may contain network secrets; it is never logged,
  and only the server host (never the token or the configuration body) is written to the app log. The profiles
  and the global settings are excluded from Android backups and device-to-device transfer.
- The EasyTier core is a VPN: it talks to the peers you configure. In addition, to detect the NAT type and its public
  address (needed for NAT traversal / hole punching) it contacts **public STUN servers** by default, which see your public
  IP address and the UDP/TCP port used:

  | Kind | Default servers (EasyTier-Core `81487c3`, `easytier-core/src/config/mod.rs`) |
  |---|---|
  | UDP | `stun.easytier.cn` (a DNS `TXT` lookup that returns a server list), `stun.miwifi.com`, `stun.chat.bilibili.com`, `stun.hitv.com` |
  | UDP, IPv6 | `stun-v6.easytier.cn` (DNS `TXT` lookup) |
  | TCP | `stun.hot-chilli.net`, `stun.fitauto.ru`, `fwa.lifesizecloud.com`, `global.turn.twilio.com`, `turn.cloudflare.com`, `stun.voip.blackberry.com`, `stun.radiojar.com` |

  You can supply your own servers in a profile (*Editor → STUN & Whitelists*); a non-empty list replaces the defaults.
  An optional build-time patch that removes the defaults entirely is described in [patches/README.md](patches/README.md)
  (it degrades NAT traversal).
- If you configure peers with `http(s)://`, `txt://` or `srv://` URIs, the core queries those hosts to discover endpoints.
- The core may also use UPnP/NAT-PMP on your local gateway (can be turned off with *Disable UPnP*).
- Profiles, including network secrets, are stored only in the app's private storage on the device.

## Project layout

```
app/src/main/java/cc/ptoe/easytier/compose/
├── MainActivity.kt              # single activity, manual dependency injection
├── core/                        # JNI facade + runtime coordinator + config generation
├── data/                        # models + DataStore persistence
├── transport/                   # TUN abstraction and the two implementations (vpn/, root/)
└── ui/                          # Compose UI, ViewModel, theme
buildSrc/                        # Gradle task that builds the Rust core (cargo-ndk)
EasyTier-Core/                   # git submodule: https://github.com/EasyTier/EasyTier
patches/                         # core patches applied at build time (required.txt: always; others: opt-in)
```

Development conventions and architecture notes for contributors and AI agents: [AGENTS.md](AGENTS.md).

## License

This project is released under the [GNU General Public License v3](LICENSE).

```
EasyTier Compose
Copyright (C) 2026 EasyTier Compose Contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
```

The bundled EasyTier core (`EasyTier-Core/` submodule, from <https://github.com/EasyTier/EasyTier>) is licensed under
[LGPL-3.0](EasyTier-Core/LICENSE); redistributing or modifying code inside that submodule must follow the LGPL-3.0 terms.

## Credits

- [EasyTier](https://github.com/EasyTier/EasyTier) — the decentralized VPN core this app wraps
- [libsu](https://github.com/topjohnwu/libsu) by topjohnwu — root shell and `RootService` IPC (Apache-2.0)
