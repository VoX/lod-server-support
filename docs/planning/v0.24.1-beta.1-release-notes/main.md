### Bug Fixes

- **Server lag with anti-xray** — Sending terrain that is loaded around players no longer stalls servers that hide ores: Paper, Folia and their forks with anti-xray on, and Fabric or NeoForge with an anti-xray mod. A Folia region could freeze for seconds after one teleport.
- **Chunk saves are never skipped** — If anything inside the mod fails while the server saves a chunk, the save still goes through (Fabric, NeoForge, Sponge).
- **Distant Horizons 3.4 servers** — With Voxy on a server that runs Distant Horizons 3.4 (and not this mod), distant terrain arrives again. The first time you join such a server the mod asks you to rejoin once.

### Changed

- **A time limit on sending loaded chunks** — Terrain that is loaded on the server is sent within 3 ms per tick, shared by all players (on Folia, per region thread). When many players arrive at once it can fill in a little later around players, more so with anti-xray; nothing is left out. `/lsslod diag` shows `Loaded serves: time_limited=` when the limit acts, and the JVM flag `-Dlss.loadedServeBudgetMicros` changes it, in microseconds (`3000` is the default, `0` turns it off).

### Support

- **Beta** — A test build for Minecraft 26.3 and 1.21.1. The full 0.24.1 release for all supported versions follows after a few days of testing.
- **Platforms** — Fabric, Paper/Purpur/Folia (experimental), NeoForge and Sponge (experimental) for Minecraft 26.3.
