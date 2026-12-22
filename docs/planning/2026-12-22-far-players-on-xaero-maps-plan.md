# Far players on Xaero's maps plan (issue #538)

Status: PLANNED and reviewed (2026-12-22; 1 Opus correctness + 1 Fable decisions critic, folded in
§11). Owner: maintainer runs. Target: 0.26.0 (the train after 0.25.0).

## 1. Problem and evidence

#538 (rmfandyplayz) asks that the players LSS already sends as far players appear as markers on
Xaero's Minimap and World Map, the same way Xaero shows players its own server half tracks.

Facts checked on 2026-12-22 against the published jars (javap only) and the code:

- **World Map** (1.47.3 for 26.3, 1.47.0 for 1.21.1, the floor golden `f9XDypdw`): a public
  static `xaero.map.WorldMap.playerTrackerSystemManager` (created in `WorldMap.<clinit>`, never
  null once the class loads) of type `xaero.map.radar.tracker.system.PlayerTrackerSystemManager`
  with `register(String, IPlayerTrackerSystem<?>)`. `IPlayerTrackerSystem<P>` has `getReader()` and
  `getTrackedPlayerIterator()`; `ITrackedPlayerReader<P>` has `getId(P)`, `getX/Y/Z(P)` and
  `getDimension(P)` returning `ResourceKey<Level>`.
- **Minimap** (26.6.3 for 26.3): `xaero.common.HudMod.INSTANCE` (assigned in the constructor) has
  `getRenderedPlayerTrackerManager()` returning
  `xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager` with
  `register(String, IRenderedPlayerTracker<?>)`; the reader has the same five methods. Minimap
  26.4.2 (1.21.1) names the accessor `getPlayerTracker()` and also has a deprecated
  `getPlayerTrackerSystemManager()` whose return type is a subclass of the same manager, so the
  accessor is chosen by an exact return-type match.
- Both managers are plain `HashMap`s; Xaero fills them from a `Minecraft.tick` HEAD hook; a second
  `register` with the same id logs an ERROR and is ignored.
- Both collectors run on the client main thread (Minimap `MinimapSession.prePotentialRender`,
  World Map `GuiMap.extractRenderState`), build a fresh UUID map each update and skip a UUID
  another system already reported, so nothing doubles with Xaero's own server sync. An element is
  rebuilt when the player object is a different object (`if_acmpeq`), so each player needs one
  stable object.
- Xaero draws a marker only when the player has a tab-list entry (`getPlayerInfo(uuid)` null =
  no marker at all), takes the head and name from it, and hides markers whose dimension key is not
  the same object as the client's (keys from `ResourceKey.create` are interned).
- **The Minimap also draws tracked players in the world.** Its option "In-World Tracked Players"
  defaults to on, and its world pass clears the depth buffer before drawing, so these heads and
  names show through terrain. The Minimap's radar also treats any player a tracker system reports
  as "tracked" (`EntityRadarCategoryHardRules.IS_TRACKED` asks `playerExists`). The tracker
  interface has no per-location control.
- LSS's client tracker (`FarPlayerClientTracker`) holds UUID, name, pose flags, dimension and a
  motion interpolator for every player the server sends inside the server's and the client's
  `[min, max]` ring. The server sends near players too (min defaults to 0).
- The tracker is NOT the same as what the renderer shows: the renderer hides sneaking players'
  tags, honours the team name-tag ladder, is depth-tested and fades in fog. A plain marker would
  give name, head and exact position in every direction. The adapter therefore applies those rules
  itself (§3.4).

## 2. Approaches considered

A. **Register an LSS tracker system with each Xaero mod (chosen).** Reflection plus a
   `java.lang.reflect.Proxy` for the two Xaero interfaces (the NeoForge Sodium page already uses
   this pattern); no compile dependency, no Xaero code in the tree. Xaero draws and styles the
   markers and the player's own Xaero options apply.
B. Feed Xaero's synced-player manager (`ClientSyncedTrackedPlayerManager`). Rejected: Xaero's
   server-sync state; its reset packets would wipe ours.
C. Speak Xaero's tracked-player packets from the LSS server. Rejected: impersonates another mod's
   wire, clashes when Xaero runs on the server, and Paper/Sponge would have to emulate it.

## 3. Design

1. **Server setting, opt-in.** `far_players.map_markers: "off" | "world_map" | "all"`, default
   `"off"`.
   - `"world_map"`: markers on Xaero's World Map only (seen only while the map screen is open).
   - `"all"`: also the Minimap, which, with Xaero's default options, also shows them in the world
     through terrain. The template comment says so.
   - It is a request to honest clients, like `privacy.request_no_map_ingestion`: positions reach
     every subscribed client either way, and a modified client can draw them.
2. **Wire.** Two new `sessionFlags` bits: `SESSION_FLAG_FAR_PLAYER_WORLD_MAP = 0x10`,
   `SESSION_FLAG_FAR_PLAYER_MINIMAP = 0x20` (`"all"` sets both). One helper computes the whole
   per-session flags int (deny + marker bits) and every send site on both platforms passes that int,
   so no site can drop a bit: Fabric/NeoForge `forSession` and its census, and Paper's own encoder
   and sender interface (`PaperPayloadHandler`, `PaperRequestProcessingService`), whose wrapped
   sends get the same single value. `MapPolicyWiringContractTest` is extended so each site must
   read the marker setting, not loosened.
3. **Live reload.** `/lsslod reload` that changes only `map_markers` runs the flags-only push
   (`repushSessionConfig(true)`). The per-session memo `lastMapFlagsSent` widens from the deny
   boolean to the flags int without reason bits; the map-policy sweep's count follows. Same on
   Paper (`adoptedMapPolicy` path).
4. **Client gate.** `ClientSessionGate` keeps `serverFarPlayerMapBits` from the accept path,
   reset at JOIN and at disconnect (as the deny flag). The flags-only fast path fires when any
   non-reason flag bit changed, so a markers toggle never rebuilds the request manager.
5. **Subscription.** `prefs.enabled = (renderer toggle && RENDER_AVAILABLE) || (show_on_maps &&
   server bit for a registered Xaero half)`. The first term also stops NeoForge 26.3 clients from
   subscribing to frames they cannot draw. Prefs are re-sent when the value changes. Extra server
   work: one viewer pass per marker-only client, only on servers that allowed markers.
6. **The Xaero adapter** (`xplat/.../compat/XaeroPlayerMarkers`):
   - Registers lazily on the client thread (first client tick), once per JVM, under the id
     `"lss_far_players"`; retries while `HudMod.INSTANCE` is null; a lookup failure logs one INFO
     line and disables that half; nothing throws into Xaero.
   - One stable `Marker` per UUID, kept across a full roster while the UUID is still present;
     cleared at JOIN and at session end.
   - The iterator is empty unless: `show_on_maps` on, the server bit for that half set, a roster
     applied on this connection, and `tracker.dimension()` equals the client level's dimension.
   - Skips: the local player; players the client has an entity for (`level.getPlayerByUUID`),
     which Xaero's radar already shows (this also keeps the radar's "tracked" category and in-world
     heads off near players); players with `POSE_SNEAK`; players the team name-tag ladder hides
     (the renderer's rule, moved to one shared helper both call).
   - Positions from `FarPlayerMotion.sample(now)`; the dimension key from `ResourceKey.create`
     through the line's seam (interned, as Xaero compares by reference).
7. **Players can find out why.** `/lss status` gets a "Map markers:" line (shown / not allowed by
   this server / server older than 0.26 / no Xaero map / Xaero version not supported / needs an
   LOD session). `/lsslod diag`'s `FarPlayers:` line gets `map_markers=<off|world_map|all>`.
8. **Not included:** JourneyMap (not asked for; its plugin API could be a later backend, and the
   server setting is worded neutrally so it would fit), other dimensions (the server never sends
   them), a separate map range, a per-viewer permission (the bit is per session, so it can come
   later with no wire change), Xaero's fair-play mode (not consulted on the tracker path; the
   operator setting is the control).

## 4. Per-line differences

| Line | Notes |
| --- | --- |
| 26.3 (main) | Fabric and NeoForge. On NeoForge (no far-player renderer) markers are the only far-player surface. |
| 1.21.1 | Minimap accessor `getPlayerTracker()`; Xaero's own names are not remapped; MC types erased in the binding test. |
| 26.2, 1.21.11 | Ported for the stable release if the binding test passes on their Xaero goldens. |
| 26.4 | Follower; ported with main. No Voxy there, so markers need the World Map's session. |
| Paper, Folia, Sponge | Server half: the setting, the bits, the reload path. |

## 5. Settings

Server (Fabric/NeoForge `server.yaml` and Paper `paper.yaml` templates), a commented line with the
default in code and a legacy name (decision 0009; `OutsideWorldBorderSettingsTest` pins the set):

```yaml
far_players:
  # Lets players with this mod and Xaero's maps see far players as map markers. A request to
  # unmodified clients: positions are sent to far-player clients either way. "world_map" = World
  # Map only; "all" = also the Minimap, which by default also shows them in the world, through
  # terrain. Players who turned off Share My Position never appear.
  # map_markers: "off" # "off", "world_map" or "all"
```

Client, in the experimental sidecar (`SIDECAR_PATHS`), so the main client file stays readable by
0.25 and older:

```yaml
far_players:
  show_on_maps: true # Show far players on Xaero's maps where the server allows it.
```

Sodium option, visible on every loader, "Show on Maps" (zh_cn, zh_tw): tooltip "Shows far players
on Xaero's Minimap and World Map. Needs Xaero's maps and a server that allows it. Works even when
Show Far Players is off." When the server does not allow it: "Not allowed by this server."
Share My Position tooltip becomes "Let other players see you at a distance, as a model and, on
servers that allow it, on their maps."

Defaults: server `"off"` (matches Xaero's `everyoneTracksEveryone`, default false; no existing
server changes what players are exposed to after the update); client on (acts only where the
operator allowed it). A default-on server value would be a visibility default change, VoX's call;
this plan does not propose it.

Downgrade: a 0.26 server file loads on 0.25 unless the operator uncommented `map_markers` (then
delete that line). A client sidecar holding `show_on_maps: false` makes 0.25 ignore the whole
sidecar (its other values fall back to their defaults), as with `extend_far_plane`. Both go in
settings.md and the README's downgrade paragraph. `docs/reference/settings-schema.json` is
regenerated.

## 6. Wire and protocol impact

Two new bits in the existing `sessionFlags` field, sent only to sessions that declared
`CAPABILITY_MAP_POLICY`. Clients 0.19 to 0.22 test bit 0 only; 0.23 to 0.25 read the reason bits
only when `enabled=false` (`SessionOffReason.read`); `withOffReason` masks to reason bits. No
protocol version change, no new channel, no change to far-player frames. `SessionOffReasonTest`
gets the disjointness pin.

## 7. Tests

- Unit: the flags helper (each setting value × capability × deny); every send site carries it
  (census, both platforms); reload with only `map_markers` changed pushes once to capable sessions
  and not again on a second reload; the memo int excludes reason bits.
- Unit: client gate: bits follow the accept path, absent keeps them, JOIN and disconnect clear
  them, a markers-only change takes the fast path (no manager rebuild).
- Unit: prefs `enabled` truth table (toggle, RENDER_AVAILABLE, show_on_maps, bits, registered
  halves).
- Unit: adapter: stable identity across updates and a full roster; removal when dropped; empty
  for each gate; skips local, entity-present, sneaking and team-hidden players; dimension guard.
- Binding surface: every resolved Xaero member against the World Map goldens and new Minimap
  goldens per line (classfile level, as `XaeroBindingSurfaceTest`), including the exact-return
  accessor choice on 1.21.1.
- Settings: commented-key set, template round-trip, sidecar key, a 0.25-readable main file.
- Mutation checks (each must fail a test): drop the server-bit check; a fresh object per update;
  drop the sneak skip; drop the entity-present skip; a send site passing 0 for the marker bits;
  the memo back to the deny boolean.
- Live: Fabric 26.3 and Paper 26.3 servers, two clients with Xaero's Minimap and World Map, the
  second 1000 blocks away. `"world_map"`: on the World Map, not on the Minimap. `"all"`: both, and
  the in-world head. Back to `"off"` with `/lsslod reload`: gone, no manager rebuild in the client
  log. The second client sneaks: the marker goes.

## 8. Visual pass

Preconditions: Xaero's "Display Tracked Players" (World Map) and "Tracked Players on Minimap" on
(their defaults); the target has a tab-list entry.

- World Map, `"world_map"`, target 1500 blocks away: the head marker at the target's position
  (hover coordinates against `/lss diag`). Pass: within one map pixel at the zoom used, the
  target's own skin.
- Minimap, `"all"`, same target at the edge in the right direction. Pass: direction matches F3.
- In world, `"all"`: Xaero's head and name for the far player, and LSS's own name tag: judge
  whether the double tag is acceptable; a near player (entity present) has no Xaero in-world head.
- Target sneaks: no marker on either map. Pass: absent in the next frame grab.
- `"off"` and reload: no marker anywhere.
- NeoForge 26.3 and 26.4 rows: markers present though no far-player model is drawn.

## 9. Release notes and reply

Release notes (`### New Features`):
`- **Far players on Xaero's maps** — where the server owner turns it on (off by default), far players show as player markers on Xaero's World Map, and optionally the Minimap.`

Reply on decision:

> @rmfandyplayz Thanks for the idea and the research. This is planned for LSS 0.26.0. Far players
> will show on Xaero's World Map, and optionally the Minimap, as normal player markers. The server
> owner has to turn it on first (`far_players.map_markers`, off by default, applies with
> `/lsslod reload`). Each player can hide the markers on their own screen with a new "Show on
> Maps" option, and a player who turns off "Share My Position" won't appear on anyone's map. It
> only shows players the server already sends as far players, and hides players who are sneaking.
> I'll update this issue when it ships.

## 10. Risks

- Xaero API drift: the binding test on every line's goldens; a mismatch disables that half with one
  log line and a `/lss status` reason.
- Gameplay (radar, in-world heads): the operator chooses `"world_map"` or `"all"`; the template
  says what `"all"` shows. A request, not enforcement, as stated.
- Double name tags in the world under `"all"` (LSS's tag plus Xaero's): judged in the visual
  pass; the player controls Xaero's in-world option.
- Markers need an LSS terrain session (a Minimap-only client without Voxy or Map Ingestion gets
  none); accepted for v1, reported by `/lss status`.

## 11. Review fold

Panel: 1 Opus (correctness and failure cases), 1 Fable (decisions critic). Every finding verified
against the code or the jars before folding.

| # | Finding | Disposition |
| --- | --- | --- |
| F1 | Minimap also draws tracked players in the world, through terrain, by default (both reviewers; verified: option default `iconst_1`, `clearRenderTargetDepth` in the world handler) | Fixed: server value split into `"world_map"` / `"all"`, honest template text, visual-pass rows, decision record 0012 |
| F2 | Markers bypass the renderer's sneak, team and occlusion rules; near players get reclassified as "tracked" (verified: `FarPlayerRenderer` sneak rule, `IS_TRACKED` → `playerExists`) | Fixed: adapter skips entity-present, sneaking and team-hidden players; §1 claim corrected |
| F3 | Server default off | Confirmed by the critic; kept |
| F4 | Default off needs discoverability | Fixed: `/lss status` line, diag field, server-state tooltip, live reload in the reply |
| F5 | Strings not true in every state (tooltip, Share My Position, release note, reply) | Fixed: §5 and §9 rewritten |
| F6 | Flag is a hint; same key name on server and client | Fixed: request wording; client key renamed `show_on_maps` |
| F7 | Markers need a terrain session | Accepted for v1, reported by `/lss status` |
| F8 | NeoForge 26.3 subscribes without a renderer | Fixed: `RENDER_AVAILABLE` term |
| F9 | Reset at JOIN; flags-only fast path (verified `ClientSessionGate` 319-321, 600-607) | Fixed: §3.4 |
| C1 | Reload does not deliver a markers-only change; memo is the deny boolean (verified `RequestProcessingService` 1006-1013, 1389-1394) | Fixed: §3.3 |
| C2 | Every send site must carry the bits; census pins arities; Paper has its own encoder | Fixed: one flags int helper, census extended (§3.2) |
| C6 | Registration timing and thread; `INSTANCE` may be null; duplicate id is ignored | Fixed: lazy client-tick registration with retry (§3.6) |
| C7 | Duplicates already answered | §1 updated |
| C8 | Dimension compare is by reference; stale markers on dimension change | Fixed: dimension guard, interned key |
| C9 | No tab-list entry = no marker | §1 corrected; visual-pass precondition |
| C10 | 1.21.1 accessor ambiguous | Fixed: exact return type |
| C12 | Settings work list and sidecar downgrade effect | Folded into §5 |
| C13 | "Mitigated by opt-in" overstated | Fixed: §10 wording |
| C14 | More broadcast work; distance follows the client's min/max | Stated in §3.5 |
| C15 | Full roster resets marker identity | Fixed: keep identity by UUID |
| C10' | JourneyMap "closed API" wording wrong | Fixed: §3.8 |

## 12. As built

(filled at implementation)
