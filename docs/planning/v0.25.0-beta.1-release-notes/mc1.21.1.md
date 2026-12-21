### Bug Fixes

- **Distant Horizons servers** — With Voxy on a server that runs Distant Horizons, the ring of terrain just outside your render distance no longer stays missing while far terrain loads: missing terrain near you is asked for first.
- **LOD store after an anti-xray change** — On Fabric and NeoForge, changing what the server hides (`privacy.xray`, or adding or removing an anti-xray mod) left the LOD store nearly empty; it now refills in the background after the restart. If you changed this on 0.24.1 or older, run `/lsslod store invalidate all`, then `/lsslod store backfill start`, once.

### Changed

- **Hiding ores costs less** — On servers that hide ores, preparing terrain takes less server CPU; players get the same terrain.
- **Less work with several players** — A loaded chunk that changes is usually prepared once for all the players who need it, not once for each. The JVM flag `-Dlss.loadedShareMillis=0` turns this off.
- **First join after a start** — Work the server did on its main thread when the first player joined now runs in the background at startup.

### Support

- **Beta** — A test build for Minecraft 26.3, 26.4 and 1.21.1. The full 0.25.0 release for all supported versions follows after a few days of testing.
- **What to update** — The server needs this version for the store and server-thread changes. Players need it for the Distant Horizons fix. Either side can update first.
- **Platforms** — Fabric, Paper/Purpur and NeoForge for Minecraft 1.21.1.
