# Compatibility review, 2026-12-13

What the newest published versions of everything LSS runs on or beside are, and whether LSS
0.24.1-beta.1 works with them. Run on the release candidates' jars (26.3 `846f4f022`, 1.21.1
`2610062a0`). Version survey: Modrinth, PaperMC, NeoForge and Fabric meta, 2026-12-13.

## Result

| | |
| --- | --- |
| Works, tested | Everything in the table below except two rows |
| **Broken, fixed here** | **Distant Horizons 3.4.x servers**: DH raised its multiplayer protocol to 17 and LSS's client adapter knew 15 and 16. Players with Voxy on a DH 3.4 server got no terrain and were told the server was *older*. Fixed (protocol 17, data format 3) |
| **Not supported yet** | **Minecraft 26.4** (released 2026-12-08): LSS has no 26.4 build. See "Minecraft 26.4" |
| Not LSS's | Iris with Voxy on 26.3: no combination of the newest files loads (below) |

## What was run

Real servers and production clients on a private display (`tools/realstack`), one row at a time:
the server starts, the client joins and negotiates, terrain is sent, nothing crashes or logs an
LSS error. Rows marked *view* also lift the player to height 230 and photograph the far terrain.

| Stack (newest files) | Result |
| --- | --- |
| Fabric 26.3: Fabric API 0.169.0, loader 0.20.1; client Sodium 0.9.4, Voxy 0.2.21-beta, Xaero's World Map 1.47.3 (*view*) | pass, far terrain continuous |
| Paper 26.3 build 277, same client (*view*) | pass |
| SpongeVanilla 26.3 (the pinned RC), same client | pass |
| Folia 26.3 build 31 (now STABLE upstream), soak with and without Paper anti-xray | pass, no watchdog report |
| Fabric 26.3 server with Moonrise 1.2.3, Lithium 0.26.6, FerriteCore 9.0.0, Krypton 0.3.2, ServerCore 1.5.21 and AntiXray 1.4.17 (*view*) | pass; 43,137 sections masked, `Loaded serves: time_limited=19` |
| Fabric 26.3 server with C2ME 0.4.2-alpha.0.126, Lithium, ScalableLux 0.3.0-alpha.0.7 (*view*) | pass |
| Client with JourneyMap 6.0.12 beside Voxy (*view*) | pass; JourneyMap's region image is drawn out to 480 blocks with a render distance of 4 chunks |
| Client with Xaero's Minimap 26.6.3 beside the World Map and Voxy (*view*) | pass; map regions written |
| Fabric 1.21.1: Fabric API 0.116.19, Sodium 0.8.15, Xaero's World Map 1.47.0 | pass |
| NeoForge 1.21.1 21.1.266 and 21.1.268, C2ME, ScalableLux; NeoForge client on a Fabric server | pass |
| Map-mod binding and parity tests against JourneyMap 6.0.12 and Xaero's World Map 1.47.3, both loaders | pass (41 tests) |
| The same tests on each support line against that line's newest builds, both loaders (1.21.1: JourneyMap 6.0.11; 26.2: JourneyMap 6.0.12, Xaero's World Map 1.47.3; 1.21.11: Xaero's World Map 1.47.2) | pass; pinned on the lines (#466, #467, #468) |
| Build and game tests against NeoForge 26.3.0.119 (pinned: 26.3.0.76) | pass (8 game tests) |
| Build, unit and game tests against Fabric API 0.169.0 and loader 0.20.1 (pinned: 0.162.0, 0.19.5) | pass (103 game tests) |
| Fabric 26.3 server with Distant Horizons 3.3.4 and no LSS; Voxy client with LSS | pass: "receiving distant terrain from this server's Distant Horizons", 2,479 columns |
| The same with Distant Horizons 3.4.1 | **fail** on 0.24.1-beta.1 as first built: "Unsupported DH protocol advertisement". Fixed; see below |
| Client with Iris 1.12.3 beside Voxy 0.2.21-beta | does not start: Voxy declares `breaks iris >=1.12`. With Iris 1.11.7: Sodium 0.9.4 declares it incompatible. Upstream's to resolve; LSS is not involved |

## Distant Horizons 3.4

Compared in the 3.3.3 and 3.4.1 jars (static inspection): `ModInfo.PROTOCOL_VERSION` went from 16
to 17; every class under `core.network` has the same bytecode; `SessionConfig` encodes the same
entries; the terrain's data format constant went from 2 to 3 with the same layout (3.4 lowers the
generation step of its own stored format-1 and format-2 data so that it is regenerated with block
models). So protocol 17 is protocol 16 under another number, and a server refuses a peer on the
other one.

The adapter now knows protocol 17 and format 3. One thing could not be done the easy way: an
official DH server listens to one protocol per connection. On a message in the other protocol it
answers "Incompatible protocol version" in its own, closes that player's DH session and ignores
the rest of the connection (read in `ServerPlayerState`, and seen live: a session that moved to
17 on the same connection waited forever). So the client remembers, per server, which protocol
it answered in (a two-byte file beside the receipts), opens in that one, and opens in 16 for a
server it has never seen, as before. The first join to a DH 3.4 server therefore stops with
"this server's Distant Horizons version was just learned; rejoin the server once to receive its
terrain", and the second join works. A protocol newer than the mod knows stops with "the server
runs a newer Distant Horizons than this version of the mod supports; update the mod" instead of
telling the player to have the server updated. After a server moves from DH 3.3 to 3.4 its
terrain is downloaded once more (receipts are kept per protocol; 3.4 regenerates it anyway).

**Seen on a Distant Horizons server, not fixed here.** Far terrain is cut open (the top of the
columns is missing) in the ring of chunks the client has loaded but vanilla does not draw, just
outside the render distance, and in chunk-wide strips around the place of joining (pictures
`D1`, `D4`, `D5`, `F-D16`, `F-D17`). DH 3.3.4 and 3.4.1 alike, before and after the change above.
It is there without any teleport, and it mostly heals once the chunks have unloaded (the player
goes away and comes back). The adapter never writes DH data over a chunk the client loaded
itself, and until such a chunk unloads Voxy knows only part of it. The native LSS path does not
show it, because the server sends those chunks as well. A player walking into new terrain on a
DH server has this ring ahead of them. It needs its own change (who may write a loaded chunk is
a pinned decision), on the next train.

**A limit that stays.** The remembered protocol is per server address. Behind a proxy whose
backends run different DH versions, only the backends on the version answered last work without
a rejoin. DH's own client cannot use such a network either.

## Minecraft 26.4

Released 2026-12-08. Paper has 26.4 builds, NeoForge 26.4 is in beta, Fabric loader 0.20.1
supports it. Of the mods LSS feeds or sits beside, Sodium, Xaero's World Map and Minimap,
JourneyMap, Distant Horizons, Moonrise, Lithium, C2ME, ScalableLux, AntiXray and Fabric API have
26.4 builds; **Voxy has none** (Distant Horizons' own notes say Minecraft is moving to Vulkan,
and Voxy needs OpenGL). The 26.3 jars refuse to load on 26.4 by design (the Fabric and NeoForge
version ranges, the Paper version guard).

A 26.4 line is the next program: the same shape as the 26.3 port in October (main moves to
26.4, 26.3 becomes a support line). Without Voxy it would serve maps and far players only,
which is what 26.3 shipped with in its first weeks.

## Versions seen

Minecraft 26.4 (26.4.1-rc-1 in testing); Paper 26.3 build 277, 26.4 available; Folia 26.3
build 31 (STABLE); Velocity 4.3.1; NeoForge 26.3.0.119, 21.1.268, 26.4.0.25-beta; Fabric loader
0.20.1; Fabric API 0.169.0 (26.3); Sodium 0.9.4 (26.x), 0.8.15 (1.21.x); Voxy 0.2.21-beta
(26.3); Distant Horizons 3.4.1; Xaero's World Map 1.47.3, Minimap 26.6.3; JourneyMap 6.0.12;
AntiXray 1.4.17; Moonrise 1.2.3; C2ME 0.4.2-alpha.0.126; Lithium 0.26.6; Iris 1.12.3;
ViaVersion 5.13.x snapshots.

## Not tested

Velocity and other proxies; Purpur (it tracks Paper); the newest SpongeVanilla RC (the pinned
one is tested); ViaVersion clients (the test server runs it; nothing here changed that path);
a real GPU (the display renders in software).
