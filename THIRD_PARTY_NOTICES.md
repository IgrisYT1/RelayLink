# Third-Party Notices

## Bundled Dependency: Fabric API
- Project: Fabric API (`https://github.com/FabricMC/fabric`)
- License: Apache License 2.0
- Bundled unchanged inside the compiled Fabric mod JAR via Fabric Loom `include`.
- Full license text: `https://www.apache.org/licenses/LICENSE-2.0`

## Bundled Dependency: e4mc (Minecraft 1.21.11 – 26.3)
- Project: e4mc (`https://github.com/vgskye/e4mc-minecraft-architectury`)
- Copyright (c) 2024 Skye
- License: MIT License (full text in `META-INF/licenses/e4mc-MIT.txt`)
- Provides the built-in zero-config free cloud relay so players can host and join worldwide with zero server setup.
- Bundled with `ServerLoginPacketListenerImplMixin` removed from `e4mc.mixins.json` for Krypton compatibility (RelayLink handles offline-mode login verification itself via `LoginGate`).
- Runtime latency & stability enhancements (non-blocking coalesced Dialtone writes, 4 MB QUIC UDP buffers, cached median-of-3 RTT-sorted relay map, safe teardown, and opt-in Fast P2P ticket mode) are applied cleanly via RelayLink's `compat/e4mc` mixins without modifying the upstream JAR code.
