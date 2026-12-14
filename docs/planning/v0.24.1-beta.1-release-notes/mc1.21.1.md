### Bug Fixes

- **Server lag with anti-xray** — On servers that hide ores (Paper and its forks with anti-xray on; Fabric or NeoForge with an anti-xray mod), sending the terrain that is loaded around players could take most of a tick. That work now takes a fraction of the time (a twelfth in our test flight) and has a time limit.
- **Distant Horizons 3.4 servers** — With Voxy on a server that runs Distant Horizons 3.4 (and not this mod), distant terrain arrives again. The first time you join such a server the mod asks you to rejoin once.
- **Far players** — From a distance, a player in a helmet has a face again, and wings, shields and held items are no longer drawn through the body.
- **Far players on mounts** — A player in a boat sits the way the boat points, a mount that turns under a rider who is not moving turns for far viewers too, and armor no longer shows through a boat, or through a horse under a rider in full armor.

### Changed

- **A time limit on sending loaded chunks** — The server spends about 3 ms of each tick, at most, on sending terrain that is loaded around players, shared by all players. When many players arrive at once that terrain can take a few seconds longer to fill in, more so with anti-xray. `/lsslod diag` shows `Loaded serves: time_limited=` once the limit has acted, and the JVM flag `-Dlss.loadedServeBudgetMicros` changes it, in microseconds (`3000` is the default, `100` to `25000` are accepted, `0` turns it off).
- **Chunk saves are shielded from the mod** — A failure inside the mod while the server saves a chunk can no longer stop that save (Fabric, NeoForge). None has been reported; this closes the possibility.

### Known Issues

- **Distant Horizons servers** — With Voxy on a server that runs Distant Horizons, a ring of terrain just outside your render distance can be cut open. A fix is planned.

### Support

- **Beta** — A test build for Minecraft 26.3 and 1.21.1. The full 0.24.1 release for all supported versions follows after a few days of testing.
- **Platforms** — Fabric, Paper/Purpur and NeoForge for Minecraft 1.21.1.
