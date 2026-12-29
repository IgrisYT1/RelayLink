# RelayLink

A Minecraft Java Fabric multiplayer mod (`1.21.11` through `26.4.1`) with a **built-in free cloud relay (`e4mc`, MIT)** plus **Direct / LAN** connections, support for **up to 100 players**, custom invitation system, built-in friends manager, automatic reconnect & recovery, and granular host permissions — **zero server setup required**.

> See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`LICENSE`](LICENSE).

## Developer & Links

- **Owner / Developer:** IgrisGaming
- **GitHub:** [https://github.com/IgrisYT1](https://github.com/IgrisYT1)
- **YouTube:** [https://youtube.com/@igrisyt](https://youtube.com/@igrisyt)
- **Instagram:** [https://www.instagram.com/igrisyt1](https://www.instagram.com/igrisyt1)

## Key Features

- **Built-in Free Cloud Relay + Multi-Route Lowest-Ping Direct**
  - Works out of the box over the internet at \$0 cost (powered by bundled Krypton-safe MIT `e4mc` on `1.21.11`–`26.3`, plus Direct/LAN/IPv6 on all versions)
  - Multi-route `RL-` invites automatically pack **LAN IPv4**, **global IPv6** (peer-to-peer with zero relay hop on IPv6 ISPs), **public / router-mapped TCP IPv4** (RFC 6887 PCP / NAT-PMP / UPnP IGD SOAP with SSDP filtering, lease-0 fallback, and cleanup on stop), and the **Cloud Relay** fallback
  - On join (**Lowest Ping** mode), guests race all direct endpoints in parallel with an early-finish **120 ms grace window**, picking the lowest-RTT route automatically and probing SRV-aware cloud relay RTT in the background
  - Built-in `e4mc` latency optimizations via `compat/e4mc` mixins: non-blocking coalesced async `DialtoneChannel` writes (eliminates per-packet `.join()` EventLoop stalls), **2 MB** QUIC UDP `SO_RCVBUF`/`SO_SNDBUF` buffers, reused `HttpClient` with 4s timeout, **RTT-sorted cached `relaymap.json`**, safe `DialtoneServerChannel` teardown, and an opt-in **Fast P2P** toggle (allows direct IPs in Dialtone tickets for faster hole-punching)
  - Plain vanilla **Open to LAN** stays local — only worlds hosted through **RelayLink** go online
  - Raw cloud relay chat spam is suppressed so players only see clean **RelayLink** UI and `RL-...` invite codes
  - Connection modes: **Cloud Relay + Direct** (default), **Cloud Relay Only**, or **Direct / LAN Only**
- **Custom 5-Tab UI (`RelayLink`)**
  - Dark-slate themed panel with live status badge (`CLOUD`, `DIRECT`, `CONNECTING`, `OFFLINE`), player counter (`X / 100`), live direct-route & RTT readout, and mod icon (`assets/relaylink/icon.png`)
  - Compact square **RelayLink** pixel-art medallion icon button (with hover glow, tooltip, and live-updating red `!` badge when join requests are pending) on the Title & Pause screens
  - Tabs: **Host**, **Invites**, **Join**, **Friends**, **Settings**
- **Optional Password Protection (HMAC-SHA256)**
  - Hosts can protect offline-mode/cracked worlds with a persistent password toggled on the **Host** tab (masked with **Show/Hide**) or via `/relaylink password`
  - Uses salted HMAC-SHA256 challenge-response (`PasswordAuthGate` / `PasswordHandshake`) with **both IP and username rate limiting** — plaintext passwords are never sent over the network
  - Guests enter the optional host password on the **Join** tab (also masked with **Show/Hide**)
- **Pause-Free Hosting**
  - Keeps the integrated server ticking while the host's game menu is paused (`IntegratedServerPauseMixin`) so connected guests never freeze
- **Up to 100 Players**
  - Dynamically overrides Minecraft's hardcoded 8-player integrated server cap up to **100** via `IntegratedServerMaxPlayersMixin`
  - Configurable reserved slots for `Trusted`, `Moderator`, `Co-Host`, and `Owner` roles
- **Own Invitation System**
  - `RL-` invite codes encoding cloud relay and up to 4 direct endpoints (`LAN`, `IPv6`, `Public/Mapped IPv4`), extractable straight from Discord/WhatsApp messages
  - Single-use, multi-use (`5`, `10`, `25`, `∞`), expiring (`15m`, `1h`, `24h`, `Never`), role-granting, and friend-locked invitations
  - Instant per-invite revoke, Rotate Primary, and Revoke All
- **Friend System**
  - Persistent friend directory with `Pending`, `Friend`, `Trusted`, `Blocked` statuses, favorite stars, join counts, and last-seen timestamps
  - One-click friend-locked invite copy, trust/block, kick/ban, and role cycling
- **Reconnect & Recovery**
  - Exponential backoff `ReconnectPolicy` for both cloud relay sessions and unexpected guest disconnects (including non-blocking parallel RTT route racing and clean login-screen state resets)
  - HMAC-derived rejoin keys let dropped players bypass consumed single-use invites seamlessly
  - `DisconnectedScreen` countdown with **Reconnect Now** and **Cancel Auto** buttons
- **Dedicated-Server-Style Host Controls & Live Monitor**
  - **Settings** tab now has two clean pages (**Access & Cap** | **Server & Network**)
  - Live **View Distance (`4–16`)**, **Simulation Distance (`4–12`)**, **Packet Compression (`128/256/512/1024 B / Off`)**, **Default Gamemode**, **PvP**, **Auto-Save**, **Online/Offline Mode** (Mojang auth check), **Whitelist (Friends)**, **Hotspot Keep-Alive (60s)**, and **Offline Skin Fixer**
  - Live **TPS / MSPT** monitor on the **Host** tab, `/relaylink route`, and `/relaylink doctor`, plus per-player live **ping (`ms`)** next to online friends in the **Friends** tab
- **Packet, Stability & Offline Skin Upgrades**
  - Clean MIT-compatible Netty optimizations (`NetworkTuningMixin`): `TCP_NODELAY`, `SO_KEEPALIVE`, `PooledByteBufAllocator.DEFAULT`, balanced `64–256 KB` write-buffer watermarks, and configurable compression threshold (`ServerCompressionMixin`)
  - **Hotspot Keep-Alive Boost** (`KeepAliveTimeoutMixin`) extends server keep-alive timeout from `15s` → `60s` so players on unstable mobile hotspots don't drop during brief spikes
  - **Offline Skin Fixer** (`SkinFixer` + `SkinProfileMixin`) reuses `UuidFixer` to fetch real signed Mojang skins asynchronously with 24h TTL caching and atomic disk writes
  - **Auto Version Mismatch Notice** reports the host's exact Minecraft + RelayLink version if a guest fails to join due to missing/mismatched mod versions
- **Networking & Utility Helpers**
  - Hardened `StunClient`, `PortMapper` (RFC 6887 PCP / NAT-PMP / UPnP SOAP TCP & UDP mapping + cleanup), and `DirectCandidate` helpers
  - Async `UuidFixer` & `SkinFixer` with persistent TTL caching, overrides (`config/relaylink-uuid-overrides.json`), and debounced atomic disk writes
  - Async `RelayLinkDoctor` diagnostics for relay status, active route/RTT, TPS/MSPT, host controls, password state, CGNAT/IPv4/IPv6 detection, and UUID/skin cache stats
- **Host Permissions & Commands**
  - Role hierarchy: `Owner` > `Co-Host` > `Moderator` > `Trusted` > `Member` > `Guest` > `Banned`
  - Persistent ban list, knock rate limiting, friends-only mode, auto-accept toggles, **Fast P2P** toggle, Join-tab quick **Ban**, and `/relaylink` commands:
    - `/relaylink accept <name>` | `deny <name>` | `trust <name>`
    - `/relaylink kick <name>` | `ban <name>` | `unban <name>`
    - `/relaylink role <name> <role>` | `cap <2-100>`
    - `/relaylink password on | off | clear | status | set <password>`
    - `/relaylink route` | `doctor` | `uuid <name>` | `clearcache`
    - `/relaylink reconnect` | `stop`

## Supported Minecraft Versions (Fabric)

| Target Build | Minecraft Range | Java | Built-in Free Cloud Relay (`e4mc`) | Loom Mode |
| --- | --- | --- | --- | --- |
| `1.21.11` | `1.21.11` | `>=21` | Yes (`6.2.3-fabric`, Krypton-safe) | `fabric-loom-remap` |
| `26.1.2` | `>=26.1 <=26.1.2` | `>=25` | Yes (`6.2.3-fabric-modern`, Krypton-safe) | `fabric-loom` (unobfuscated) |
| `26.2` | `26.2` | `>=25` | Yes (`6.2.3-fabric-modern`, Krypton-safe) | `fabric-loom` (unobfuscated) |
| `26.3` | `26.3` | `>=25` | Yes (`6.2.3-fabric-modern`, Krypton-safe) | `fabric-loom` (unobfuscated) |
| `26.4.1` | `>=26.4 <=26.4.1` | `>=25` | Direct / LAN (no `e4mc` 26.4.1 build yet) | `fabric-loom` (unobfuscated) |

## Project Layout

```text
relaylink/
├── protocol/        # Pure Java 21 shared core (BrandConfig, InviteCode, Proof, HostGate, InviteManager, FriendEntry, HostPermissions, ReconnectPolicy, PasswordAuthGate, PasswordHandshake)
├── src/main/        # Shared Fabric mod code, networking/util helpers, mixins, icon, and 5-tab UI
├── compat/          # Tiny per-era shims (v1_21, v26, v26_1, v26_2, v26_3, v26_4, e4mc, no_e4mc)
├── versions/        # Per-version Gradle profiles (1.21.11.properties .. 26.4.1.properties)
├── build-all.sh     # Builds all 5 Fabric versions into dist/
├── LICENSE
└── THIRD_PARTY_NOTICES.md
```

## Building from Source

Build all 5 Minecraft versions into `dist/`:
```bash
./build-all.sh
```

Or build a single version:
```bash
./gradlew -Pmc=1.21.11 copyDist   # Java 21+ (requires JDK 21 or 25 to build)
./gradlew -Pmc=26.1.2 copyDist    # JDK 25 required
./gradlew -Pmc=26.2 copyDist      # JDK 25 required
./gradlew -Pmc=26.3 copyDist      # JDK 25 required
./gradlew -Pmc=26.4.1 copyDist    # JDK 25 required
```

## Security Notice

While hosting a singleplayer world, Minecraft's integrated server runs with Mojang account authentication disabled (`setUsesAuthentication(false)`). RelayLink mitigates unauthorized joins with HMAC-SHA256 challenge-response proofs, single-use/expiring invites, friend locks, rate limiting, and host approval — always approve only players you expect.
