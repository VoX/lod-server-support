### New Features

- **Minecraft 26.4** — A first build for 26.4 and 26.4.1: Fabric servers and clients, and Paper servers (experimental). Voxy has no 26.4 build yet, so 26.4 players get map filling but no distant terrain (see the 26.4 release).

### Bug Fixes

- **Distant Horizons servers** — With Voxy on a server that runs Distant Horizons, the ring of terrain just outside your render distance no longer stays missing while far terrain loads: missing terrain near you is asked for first.
- **LOD store after an anti-xray change** — On Fabric, NeoForge and Sponge, changing what the server hides (`privacy.xray`, or adding or removing an anti-xray mod) left the LOD store nearly empty; it now refills in the background after the restart. If you changed this on 0.24.1 or older, run `/lsslod store invalidate all`, then `/lsslod store backfill start`, once.

### Changed

- **Hiding ores costs less** — On servers that hide ores, preparing terrain takes well under half of the server CPU it took; players get the same terrain.
- **Less work with several players** — A loaded chunk that changes is usually prepared once for all the players who need it, not once for each. The JVM flag `-Dlss.loadedShareMillis=0` turns this off.
- **First join after a start** — Work the server did on its main thread when the first player joined now runs in the background at startup.

### Support

- **Beta** — A test build for Minecraft 26.3, 26.4 and 1.21.1. The full 0.25.0 release for all supported versions follows after a few days of testing.
- **What to update** — The server needs this version for the store and server-thread changes. Players need it for the Distant Horizons fix. Either side can update first.
- **Platforms** — Fabric, Paper/Purpur/Folia (experimental), NeoForge and Sponge (experimental) for Minecraft 26.3.
