# Patches for EasyTier-Core

The Gradle task `buildRustJniLibs` applies patches from this directory to the
`EasyTier-Core` submodule before `cargo ndk`, and reverts them afterwards, so the
submodule stays clean. Nothing is ever committed inside the submodule.

There are two kinds of patches:

* **Required** patches, listed in [`required.txt`](required.txt), are applied by
  **every** build: local builds, CI (`build-native.yml`), releases (`release.yml`)
  and therefore the F-Droid repository, which republishes the release APKs. The
  build fails if `required.txt` is missing. CI also checks that every required patch
  appears on the `patches=` line of `BUILD-INFO.txt`.
* **Optional** patches are applied only when you ask for them by file name:

  ```bash
  ./gradlew :app:assembleRelease -PrustPatches=0001-no-default-stun-servers.patch
  ```

  Several can be listed, separated by commas.

Order: required patches in `required.txt` order, then optional ones in the order given
(duplicates are dropped). The resulting list and the contents of every `*.patch` file
are task inputs, so changing either rebuilds the native library. If a build is
interrupted while patches are applied, the next build stops with a message;
restore the submodule with `git -C EasyTier-Core checkout -- .`.

| Patch | Kind | Effect |
|---|---|---|
| `0002-config-server-verified-tls.patch` | required | Verified TLS for the config-server connection, https discovery downgrade guard, token kept out of logs. See below. |
| `0003-config-server-client-status.patch` | required (applies on top of 0002) | `EasyTierJNI.configServerClientStatus()` status JSON. See below. |
| `0001-no-default-stun-servers.patch` | optional | Empties the compiled-in default STUN server lists (UDP, TCP, IPv6). The core then contacts no STUN server unless the profile lists some. NAT traversal is degraded, see below. |

## 0002-config-server-verified-tls.patch

Upstream, every `wss://` client connection accepts any server certificate. That
includes the config-server connection, which carries the access token (the last
URL path segment) and the pushed network configuration (network secret, keys).
EasyTier's own `wss` listeners present a fresh self-signed certificate, so
verification cannot be switched on for every connection. The patch:

* **Config-server connection only** (the first dial and the redial for the
  web-secure tunnel): `wss://` verifies the certificate chain against the bundled
  Mozilla root store (`webpki-roots`, via `tokio_websockets::Connector`) and the
  URL's host name, or its IP address for IP literals. There is no `localhost`
  fallback. Expired, self-signed, privately issued and wrong-host certificates are
  refused with `TLS certificate verification failed: ...`. User-installed Android
  CAs are not trusted (the root store is compiled in).
* **Peer-to-peer `wss://` is unchanged**: it still accepts the self-signed
  certificates of EasyTier listeners.
* **`https://` config-server URLs** (HTTP endpoint discovery): every hop must be
  `https://` (which is verified) and the final target must be `wss://` (verified as
  above). A redirect, query parameter or body line naming `http`, `txt`, `srv`,
  `ws`, `tcp`, `udp`, `quic`, `wg`, ... is refused. Other config-server schemes
  (`tcp://`, `udp://`, `ws://`, ...) resolve and connect as before, without TLS.
* **No token in logs or errors**: the "connected to config server" log line prints
  `scheme://host:port/<redacted>`; the tunnel handed to the core reports a redacted
  `remote_addr` (it is Debug-printed by tracing, which goes to logcat); dial errors
  have the URL and token removed; `ConfigServerEndpoint`'s Debug output is redacted.

No `Cargo.toml` / `Cargo.lock` change (the build uses `--locked`).

## 0003-config-server-client-status.patch

Adds `EasyTierJNI.configServerClientStatus(): String?` (Kotlin facade:
`EasyTierJni.configServerClientStatus()`, which also returns null when the native
library lacks the symbol). It returns `null` when no config-server client is
running, otherwise:

```json
{
  "connected": true,
  "secure": true,
  "encrypted": true,
  "last_heartbeat_ok_ms": 1764500000000,
  "last_error": null
}
```

| Field | Type | Meaning |
|---|---|---|
| `connected` | bool | Transport to the server is up. Set as soon as a dial succeeds, before any heartbeat (same as `isConfigServerClientConnected()`). |
| `secure` | bool | The current transport is TLS with a verified certificate chain and host name (a `wss://` target, possibly reached through `https://` discovery). `false` when not connected. |
| `encrypted` | bool | The current RPC session uses the web-secure (Noise) channel. `false` on the legacy channel and when not connected. |
| `last_heartbeat_ok_ms` | long or null | Unix epoch milliseconds of the last heartbeat the server accepted. Kept across reconnects. |
| `last_error` | string or null | Last failure: dial error (DNS, TCP, `TLS certificate verification failed: ...`, refused https discovery downgrade), web-secure handshake failure, `config-server heartbeat failed: <server message>` (e.g. unknown token, device blocked, invite expired/exhausted/revoked), `connection to config server closed`. The token is removed; at most 512 bytes. Cleared by the next accepted heartbeat. |

Typical readings: connected with no `last_heartbeat_ok_ms` and a `last_error` = the
server rejects the device; connected with recent heartbeats and no config = pending
approval; not connected with a TLS error = certificate rejected.

## 0001-no-default-stun-servers.patch: effect on NAT traversal

STUN is how the core learns (a) its NAT type and (b) its public ip:port as seen from
the internet. Without it:

* NAT type stays `Unknown`; the mapped address is never discovered.
* Two peers that are **both behind NAT** (the common mobile case) lose UDP/TCP hole
  punching and are relayed through a reachable node. This works, but with higher
  latency and the relay node's bandwidth.
* Peers that are directly reachable (public IP, port-forwarded listener, same LAN,
  `tcp://`/`udp://` peer with a public address) still connect directly.
* Peer discovery and the data path do not use STUN, so connectivity itself is unaffected.

If you want NAT traversal *and* no default third-party servers, keep the patch off
and list your own STUN servers in the profile (Editor, "STUN & Whitelists").
The app omits empty lists, so an empty list in the profile means "use the core defaults".

## Writing a patch

Patches are plain `git diff` output relative to the pinned submodule commit (a
required patch may build on the required patches before it). A free-text header
before the first `diff --git` line is ignored by `git apply`. Check that the whole
set still applies:

```bash
cd EasyTier-Core
for p in $(sed 's/#.*//' ../patches/required.txt) 0001-no-default-stun-servers.patch; do
  git apply --check ../patches/$p && git apply ../patches/$p || break
done
git checkout -- .   # restore
```
