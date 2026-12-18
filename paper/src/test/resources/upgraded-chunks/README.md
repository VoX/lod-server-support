# Chunks of a world that Minecraft 26.4 upgraded

Real chunk NBT (gzip, the root compound as the region file holds it), read out of region files
with a standalone reader. Used by `UpgradedChunkTest` (fabric and paper; the paper module holds a
copy of these files). Made on 2026-12-18:

1. A vanilla **26.3** server (Mojang's bundled server jar, seed `264`) started on an empty
   directory; `forceload add -48 -48 47 47`, 25 seconds, `forceload remove all`, `save-all flush`,
   `stop`. In region `r.0.0` that leaves 25 chunks at `Status: minecraft:full` and proto-chunks
   around them (`initialize_light`, `terrain`, `biomes`, `structure_starts`). DataVersion 5023.
2. A copy of that world opened by a vanilla **26.4** server with `--forceUpgrade --nogui`, then
   `stop`. No chunk is loaded by that run (no forced chunks, no player), so the region files
   hold exactly what the upgrade wrote. DataVersion 5136.
3. The upgraded world started again on 26.4; `forceload add 0 0 31 31`, 20 seconds,
   `forceload remove all`, `save-all flush`, `stop`: the game loaded chunks around (0,0)..(1,1)
   once and saved them again.

| File | From | What it is |
| --- | --- | --- |
| `chunk-2-2.saved-by-26.3.nbt.gz` | step 1 | `Status: minecraft:full`; sections `Y, block_states, biomes` (+ light); `biomes` in the 64-entry form (a palette of 2 has 1 long) |
| `chunk-2-2.forceupgraded-by-26.4.nbt.gz` | step 2 | the same chunk: `status: minecraft:noise_biomes`, `retrogen{target_status: minecraft:full, statuses_to_rerun: [minecraft:biomes]}`, new root `blending_data`, `isLightOn` kept; sections `Y, block_states, noise_biomes` (+ light), no `biomes`. `block_states`, `SkyLight` and `BlockLight` are equal to step 1's tag for tag, and `noise_biomes` equals step 1's `biomes` |
| `chunk-2-2.loaded-and-saved-by-26.4.nbt.gz` | step 3 | the same chunk after the game loaded it: `status: minecraft:full`, no `retrogen`; sections `Y, block_states, biomes` (+ light); `biomes` in the 4096-entry form (a palette of 2 has 64 longs, of 3 has 128), no `noise_biomes` |
| `chunk-0-6.forceupgraded-by-26.4.was-terrain.nbt.gz` | step 2 | a chunk that was at `Status: minecraft:terrain`: `status: minecraft:noise_biomes`, `retrogen.target_status: minecraft:terrain`. Not finished |
| `chunk-0-5.loaded-and-saved-by-26.4.still-noise-biomes.nbt.gz` | step 3 | a proto-chunk the game loaded and saved while still at `noise_biomes` (target `initialize_light`): every section holds BOTH `noise_biomes` (the real biomes) and `biomes` (one entry, `minecraft:plains`: a placeholder) |

Also seen in the same worlds and not kept as files: a chunk that was at `Status: minecraft:biomes`
becomes `status: minecraft:noise_biomes` with no `retrogen`; a chunk at `structure_starts` keeps
its status and its sections' `biomes` are renamed to `noise_biomes` all the same. A world opened
by 26.4 without `--forceUpgrade` keeps chunks the game has not loaded in their 26.3 form
(`Status`, 64-entry `biomes`, DataVersion 5023) beside upgraded ones in the same region file.
