# Far players on Xaero's maps plan (issue #538)

Status: IMPLEMENTED on `release/v0.26.0-mc26.3` (26.3, the reference line), 2026-12-24; unit,
binding-surface and server gametests green, the §7 mutation checks done (§12). Live check on a
real 26.3 server passed; implementation review (3 reviewers) folded the same day (§11, §12). Not
yet done: the §8 visual pass and the ports to the other lines. Planned and reviewed
2026-12-22 (1 Opus correctness + 1 Fable decisions critic, folded in §11). Owner: maintainer runs.
Target: 0.26.0 (the train after 0.25.0).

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
   so no site can drop a bit. Marker bits also ride `enabled=false` frames (far players keep
   running in a world whose distance is 0), except revocations and `OFF_SERVER` answers, where the
   session has no far players and the helper zeroes them. The client reads the marker bits
   whatever `enabled` says, as it does the deny bit. Sites: Fabric/NeoForge `forSession` and its census, and Paper's own encoder
   and sender interface (`PaperPayloadHandler`, `PaperRequestProcessingService`), whose wrapped
   sends get the same single value. `MapPolicyWiringContractTest` is extended so each site must
   read the marker setting, not loosened.
3. **Live reload.** `/lsslod reload` that changes only `map_markers` runs the flags-only push
   (`repushSessionConfig(true)`). That push carries each session's stored deny bit and replaces
   only the marker bits, so a permission-backend failure during it cannot flip an exempt player to
   deny (the sweep already keeps the last value on a failed read). The per-session memo
   `lastMapFlagsSent` widens from the deny boolean to the flags int without reason bits; the
   map-policy sweep's `Boolean.FALSE.equals(lastSent)` becomes a test of the deny bit. Same on
   Paper (`adoptedMapPolicy` path). Map markers are independent of the map-ingestion policy:
   `serverAllowsWrites` and `request_no_map_ingestion` do not touch them, nor they those.
4. **Client gate.** `ClientSessionGate` keeps `serverFarPlayerMapBits` from the accept path,
   reset at JOIN and at disconnect (as the deny flag). The flags-only fast path fires when any
   non-reason flag bit changed, so a markers toggle never rebuilds the request manager of a 0.26
   client. (Clients 0.19 to 0.25 test the deny bit only and rebuild once; see §6.)
5. **Subscription.** `prefs.enabled = (renderer toggle && RENDER_AVAILABLE) || (show_on_maps &&
   server bit for a registered Xaero half)`. The first term also stops NeoForge 26.3 clients from
   subscribing to frames they cannot draw. Prefs are re-sent when the value changes. Extra server
   work: one viewer pass per marker-only client, only on servers that allowed markers.
6. **The Xaero adapter** (`xplat/.../compat/XaeroPlayerMarkers`):
   - Registers lazily on the client thread (first client tick), once per JVM, under the id
     `"lss_far_players"`; retries while `HudMod.INSTANCE` is null; a lookup failure logs one INFO
     line and disables that half; nothing throws into Xaero. Each system proxy is created once
     (the Minimap compares `getSystem()` by identity) and its handler answers `equals`,
     `hashCode` and `toString`. A completed registration calls `maybeSendPrefs()`, since it may
     land after the session-ready prefs send.
   - One stable `Marker` per UUID, kept across a full roster while the UUID is still present;
     cleared at JOIN and at session end.
   - The iterator is empty unless: `show_on_maps` on, the server bit for that half set, a roster
     applied on this connection, and `tracker.dimension()` equals the client level's dimension.
   - Skips, both halves: the local player; players with `POSE_SNEAK`; players the team name-tag
     rule hides (a new xplat helper keyed by player name: `level.getScoreboard().getPlayersTeam`
     against the local player's team, the same ladder the Fabric renderer applies to its proxies;
     NeoForge 26.3 has no renderer, so the helper cannot live there).
   - Skips, Minimap half only: players the client has an entity for (`level.getPlayerByUUID`).
     Xaero's radar already shows them, and reporting them would put every nearby player in the
     radar's "tracked" category and give them in-world heads. The World Map half keeps them: it
     already hides a marker the radar drew (`wasRenderedOnRadar`), and without a Minimap the skip
     would leave nearby players off the map and make a far marker vanish at entity range.
   - Positions from `FarPlayerMotion.sample(now)`; the dimension key from `ResourceKey.create`
     through the line's seam (interned, as Xaero compares by reference).
7. **Players can find out why.** `/lss status` gets a "Map markers:" line: shown on <World Map /
   World Map and Minimap>; this server allows the World Map only (when only the Minimap is
   installed); not turned on by this server (also what a server older than 0.26 looks like: the
   wire carries no server version); turned off in your settings; no Xaero map installed; this
   Xaero version is not supported; needs an LOD connection (receiving on, and Voxy or Map
   Ingestion). `/lsslod diag`'s `FarPlayers:` line gets `map_markers=<off|world_map|all>`.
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

Exact form per the pinned commented-key convention (`OutsideWorldBorderSettingsTest`,
`ShowPermissionRefusalSettingsTest`: `#key` with no space, continuation lines `#   `, above an
existing key of the group, with the "delete the `#` … 0.25 and older … take the line out again"
sentence; `SettingsStore` 203-210). Content:

```yaml
far_players:
  #map_markers: "off" # Show far players as markers on players' Xaero maps: "off", "world_map" or "all".
  #   "world_map" = Xaero's World Map only; "all" = also the Minimap, which by default also shows
  #   them in the world, through terrain. Markers show exactly the players far players already
  #   show (needs mode other than "off"), minus sneaking players. A request to unmodified clients:
  #   positions reach far-player clients either way. Delete the # to set it; versions 0.25 and
  #   older refuse this line, so take the line out again before going back to them.
```

A value check beside `far_players.mode` (off / world_map / all), a legacy name in
`COMMENTED_SERVER_LEGACY_NAMES`, the hard-coded inline description, and the enum in
`settings-schema.json`.

Client, in the experimental sidecar (`SIDECAR_PATHS`), so the main client file stays readable by
0.25 and older:

```yaml
far_players:
  show_on_maps: true # Show far players on Xaero's maps where the server allows it.
```

The client description is in the hard-coded inline-comment switch (`SettingsSchema` 80-88), since
sidecar keys are not in `client.yaml`.

Sodium option, visible on every loader, "Show on Maps" (zh_cn, zh_tw): tooltip "Shows far players
on Xaero's maps where the server allows it. See /lss status for why markers are missing." The
tooltip states the server's current answer when connected: "This server allows the World Map
only." / "Not turned on by this server." Share My Position tooltip becomes "Let other players see
you at a distance, as a model and, on servers that allow it, on their maps." (true in mode
"required" too: there the tooltip already says the server decides.)

Defaults: server `"off"` (matches Xaero's `everyoneTracksEveryone`, default false; no existing
server changes what players are exposed to after the update); client on (acts only where the
operator allowed it). A default-on server value would be a visibility default change, VoX's call;
this plan does not propose it.

Downgrade: a 0.26 server file loads on 0.25 unless the operator uncommented `map_markers` (then
delete that line). A client sidecar holding `show_on_maps: false` is read by 0.25 without that
key: since 0.17 an unknown experimental key is dropped with one WARN and the other values are kept
(`YamlSettingsCodec.knownSidecar`, `DhDefaultDowngradeTest`; corrected by the implementation
review, the first wording said the whole sidecar was ignored). A 0.25 save rewrites the sidecar
without the key, so `false` reverts to the default after a round trip through 0.25. All go in settings.md and the README's downgrade paragraph. `docs/reference/settings-schema.json` is
regenerated.

## 6. Wire and protocol impact

Two new bits in the existing `sessionFlags` field, sent only to sessions that declared
`CAPABILITY_MAP_POLICY`. Clients 0.19 to 0.22 test bit 0 only; 0.23 to 0.25 read the reason bits
only when `enabled=false` (`SessionOffReason.read`); `withOffReason` masks to reason bits. No
protocol version change, no new channel, no change to far-player frames. `SessionOffReasonTest`
gets the disjointness pin.

A markers-only push reaches every session that declared `CAPABILITY_MAP_POLICY`, which clients
0.19 to 0.25 do too. Their fast path compares the deny bit only, so they rebuild their request
manager once on such a push: a reload that changes `map_markers` (or switches `far_players.mode`
to or from "off") makes players on 0.25 and older restart their terrain requests once. Kept
(implementation review): it is operator-initiated and costs what a distance re-push costs; the
settings reference says so.

## 7. Tests

- Unit: the flags helper (each setting value × capability × deny); every send site carries it
  (census, both platforms); reload with only `map_markers` changed pushes once to capable sessions
  and not again on a second reload; the memo int excludes reason bits.
- Unit: client gate: bits follow the accept path, absent keeps them, JOIN and disconnect clear
  them, a markers-only change takes the fast path (no manager rebuild for a 0.26 client).
- Unit: prefs `enabled` truth table (toggle, RENDER_AVAILABLE, show_on_maps, bits, registered
  halves).
- Unit: adapter: stable identity across updates and a full roster; removal when dropped; empty
  for each gate; skips local, sneaking and team-hidden players on both halves; skips
  entity-present players on the Minimap half only and keeps them on the World Map half;
  dimension guard; system proxies created once.
- Binding surface: every resolved Xaero member against the World Map goldens and new Minimap
  goldens per line (classfile level, as `XaeroBindingSurfaceTest`), including the exact-return
  accessor choice on 1.21.1.
- Settings: commented-key set, template round-trip, sidecar key, a 0.25-readable main file.
- Mutation checks (each must fail a test): drop the server-bit check; a fresh object per update;
  drop the sneak skip; apply the entity-present skip to the World Map half; a send site passing 0 for the marker bits;
  the memo back to the deny boolean.
- Live: Fabric 26.3 and Paper 26.3 servers, two clients with Xaero's Minimap and World Map, the
  second 1000 blocks away. `"world_map"`: on the World Map, not on the Minimap. `"all"`: both, and
  the in-world head. Back to `"off"` with `/lsslod reload`: gone, no manager rebuild in a 0.26 client's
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
`- **Far players on Xaero's maps** — server owners can show far players as markers on Xaero's World Map, or the Minimap too (`far_players.map_markers`, off by default); sneaking hides you.`

Reply on decision:

> @rmfandyplayz Thanks for the idea and the research. This is planned for LSS 0.26.0. Far players
> will show on Xaero's World Map, and optionally the Minimap, as normal player markers. It is off
> by default: the server owner turns it on with `far_players.map_markers` in the server config
> (the line is commented out; it applies with `/lsslod reload`). The World Map only, or both maps,
> is the owner's choice, because the Minimap also shows tracked players in the world. Markers show
> exactly the players far players already show, minus anyone sneaking, so hiding from far players
> also hides you from maps. Each player can also turn the markers off on their own screen with a
> new "Show on Maps" option. I'll update this issue when it ships.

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

Fold re-review (1 Opus, over the rewritten sections): no blockers.

| # | Finding | Disposition |
| --- | --- | --- |
| R1 | Marker bits on `enabled=false` frames; zero them on revocation and `OFF_SERVER` | Fixed: §3.2 |
| R2 | Markers-only push re-reads the deny permission; a backend failure could flip an exempt player | Fixed: carries the stored deny bit (§3.3) |
| R3 | Entity-present skip belongs on the Minimap only (World Map already dedups by `wasRenderedOnRadar`; else a hole and a handoff flicker) | Fixed: §3.6, tests follow |
| R4 | Team rule is private to the Fabric renderer and needs a proxy entity | Fixed: xplat helper by player name |
| R5 | System proxies once; handler answers Object methods | Fixed: §3.6 |
| R6 | Commented-key template form pinned by tests | Fixed: §5 exact form |
| R7 | "Share My Position off = never appears" false in mode "required" (verified `server.yaml` 178-194) | Fixed: wording everywhere |
| R8 | "Server older than 0.26" cannot be detected | Fixed: merged into "not turned on by this server" |
| R9 | Status/tooltip miss "World Map only" and "turned off in your settings"; tooltip names an option hidden on NeoForge 26.3; LOD session requirement | Fixed: §3.7, §5 |
| R10 | Decision 0012 says model rules; sneak and team are the name tag's rules | Fixed in 0012 |
| R11 | Late registration must re-send prefs | Fixed: §3.6 |
| R12 | A 0.25 save drops the sidecar key (reverts to default) | Noted under downgrade |

Implementation review fold (2026-12-24; 3 reviewers over the built branch, after a live check on a
real 26.3 server passed: `world_map`, `all`, sneak and `off` correct on both maps, no manager
rebuild on markers-only reloads). Every finding verified against the code before folding.

| # | Finding | Disposition |
| --- | --- | --- |
| I1 | With `far_players.mode: off` no far player is sent, yet the bits went out: clients subscribed and `/lss status` said shown | Fixed: `SessionFlags.effectiveMapMarkers` (off while the mode is off) at every send site (census) and as what both reloads adopt, so a mode-only reload to or from off pushes once |
| I2 | The flags-only skip compared pre-answer flags with the post-answer memo: a disabled answer re-sent on every map-policy or markers reload | Fixed: compares `withoutReasons(answer(...))` on both cores |
| I3 | Nothing tested the Fabric/NeoForge/Sponge reload trigger | Fixed: a reconcile-driven server gametest |
| I4 | Clients 0.19 to 0.25 declare `CAPABILITY_MAP_POLICY` and rebuild their request manager on a markers-only push | Kept (operator-initiated, the cost of a distance re-push); documented in settings.md and §6; "never rebuilds" now says "for 0.26 clients" (§3.4, §7) |
| I5 | A registered half failing at runtime left the subscription standing | Fixed: the failure re-sends the prefs |
| I6 | `/lss status`: a PENDING half counted as shown; a refused session read "not turned on"; "shown" overclaims | Fixed: only READY counts ("waiting for Xaero's map to start"), "not available on this connection", "on for ..." |
| I7 | Option label and place; tooltip pointed at a status command even with no Xaero map | Fixed: "Show Far Players on Maps" after Show Far Players; "Sneaking players are not shown."; "Needs Xaero's World Map or Minimap." with no Xaero map |
| I8 | Share My Position did not say a server shows you on maps | Fixed: " This server also shows you on players' Xaero maps." while a marker bit is set |
| I9 | `map_markers=` hidden on an empty server | Fixed: the `FarPlayers:` line prints whenever the setting is not off, both cores |
| I10a | README and settings.md said `show_on_maps: false` makes 0.25 ignore the whole sidecar | Fixed: false since 0.17 (`knownSidecar` drops an unknown key with one WARN, keeps the rest); §5 corrected too |
| I10b | settings.md silent on tab-list entries, players without the mod, `min_blocks` | Fixed |
| I10c | Decision 0012: "map without a radar" wording; what "all" covers | Fixed: the World Map shows nearby players live; "all" is exactly Xaero's two maps, a future backend gets its own value |
| I10d | Release note | Fixed (§9) |
| I11a | A proxy server switch (play→config) does not clear the tracker, so markers can linger until the next JOIN clears them | Kept: the existing renderer residual, same cause |
| I11b | A full roster may make Xaero rebuild an element momentarily | Kept: unconfirmed; marker identity is kept by UUID across it |
| I11c | The name `"all"` | Kept: its meaning is frozen in decision 0012 |
| I11d | Default off | Kept: the owner's call to revisit |
| F-R1 | Fold read: a refused or revoked session (its answer strips the bits) got the tooltip "Not turned on by this server." while `/lss status` said "not available on this connection" | Fixed: `MapMarkerAnswer.REFUSED` (the `MapMarkersStatus.refused` rule); the tooltip adds " Not available on this connection."; Share My Position adds nothing |
| F-R2 | Fold read: zh_cn/zh_tw "not available" read as a broken connection | Fixed: 在此连接上不可用 / 在此連線上不可用 (status value and tooltip sentence) |
| F-R3 | Fold read: the "identical reload pushes nothing" checks never reached the push path; the Fabric/NeoForge/Sponge diag line had no test | Fixed: a direct `repushSessionConfig(true, false)` memo-skip pin for an enabled session on both cores; `FarPlayersDiagLineTest` |
| F-R4 | Fold read: "waiting" outranked "turned off in your settings" and "not connected" | Fixed: reordered |
| F-R5 | Fold read: the client log line named only `map_markers` though a mode-off reload triggers it too; README named only the setting as the 0.19-0.25 restart trigger | Fixed: neutral log line; README names the mode switch |
| P-R1 | Port review: the `XaeroMarkerBindings` comment tied the accessor name to the Minimap version | Fixed: it follows the Minecraft line (javap on the 1.21.1 and 26.x goldens) |
| P-R2 | Port review: 1.21.1's NeoForge far-player renderer kept its own copy of the team ladder | Fixed on 1.21.1: it calls `FarPlayerNameTagRule.nameVisible` |
| P-R3 | Port review: 1.21.1 adapts the whole `XaeroPlayerMarkers` for one `location()` call | Kept: ten other 1.21.1 xplat files adapt the same call; CI replays main's changes onto adapted files |
| RR1 | Release review (2 Opus): turning Receive Server LODs off mid-session keeps the session and the far-player feed, but `/lss status` said "needs an LOD connection" | Fixed: `MapMarkersStatus.lodSession` = answered, or receiving with a consumer (pinned, mutation-checked) |
| RR2 | Release review: Xaero's Better PvP (a Minimap twin, CurseForge only) is not detected | Kept for the next train: no golden of it is pinned, so no binding claim can be made yet |
| RR3 | Release review: World Map installed but unsupported, Minimap ready, server `world_map`: status says "this server allows the World Map only" | Kept: true as stated; every pinned World Map floor has the tracker API |
| RR4 | Release review (decisions critic): after a disabled prefs send the server stops without clearing the roster; a re-enable showed the frozen positions (also of a player who hid meanwhile) until the answering full roster. Supersedes the residual in I11a for this path | Fixed: the tracker is cleared on a disabled send that went, and frames in flight are dropped until an enabled one (`FarPlayerFrameGateTest`, mutation-checked). The answering full roster is rate-limited to one per 5 s, so a quick off-on shows nothing for up to 5 s: accepted (nothing shown beats old positions) |
| RR5 | Decisions critic: shown players are never told (mode `required` has a chat notice) | Template and README tell operators to tell their players and that sneaking hides them. No chat line: markers show the players far players already show, whose positions far-player clients receive either way |
| RR6 | Decisions critic: `/lss status` says "on" while every marker is filtered (sneaking, team, tab list, Xaero options) | Fixed in words: client.yaml and README say status reports what the server and your settings allow; decision 0012 records it |
| RR7 | Decisions critic: templates did not say the World Map also shows nearby players with `min_blocks: 0`; notes wording | Fixed: server.yaml and paper.yaml; the notes say "on your own screen" and that players can appear whatever version they run |
| RR8 | Decisions critic: the client-side hide rules are frozen into 0.26.0 clients | Recorded in decision 0012: a stricter rule gets new flag bits; the old bits never change meaning |
| RR9 | Decisions critic: `Tooltip` marker fields named for one use carry another | Kept: rename when next touched |
| RR10 | Decisions critic: nothing watches Xaero's releases against the pins | Done outside the repo: the maintainer's weekly run checks the newest World Map and Minimap per line against the pins |
| RF1 | Fold read: the RR4 gate was set before the send; a failed disabled send followed by a switch back before the retry (no send) left the client dropping a still-subscribed server's frames until the next prefs send | Fixed: `sendPrefs` notes the state only when the send went (pinned: a failed no keeps frames applying) |
| RF2 | Fold read: README said reception must be on "when it joins"; turning it on mid-session also starts a session | Fixed: "turning it off later keeps the markers" |

## 12. As built

Built on `release/v0.26.0-mc26.3` (26.3) in four code commits and this record.

**Server and wire.**
- `common/.../SessionFlags.java` is the one helper: `of(capabilities, deny, mapMarkers)` gives the
  whole flags int (absent without `CAPABILITY_MAP_POLICY`); `answer(flags, enabled, offReason)` adds
  the reason. New bits in `LSSConstants`: `SESSION_FLAG_FAR_PLAYER_WORLD_MAP` (0x10),
  `_MINIMAP` (0x20).
- `SessionConfigS2CPayload.forSession` takes the flags int; `withOffReason` goes through `answer`.
  Paper: `PaperPayloadHandler.encodeSessionConfigFlags` / `sendSessionConfig(..., sessionFlags)`
  and `PaperRequestProcessingService.SessionConfigSender.send(..., capabilities, sessionFlags)`.
  All twelve production send sites (xplat 6, Paper 6) assign `int sessionFlags` from
  `SessionFlags.of(..., config.mapMarkers())`; `MapPolicyWiringContractTest` pins that and that
  every `forSession` / Paper send passes it last.
- Reload: `adoptedMapMarkers` on both services; a reload that changes the markers (and not the
  distance or generation) runs `repushSessionConfig(true, rereadMapPolicy)`, which keeps each
  session's stored deny bit unless the map policy changed in the same reload.
  `ServiceGateState.lastMapFlagsSent` is now the flags int without reason bits; the sweep tests
  its deny bit.
- `FarPlayerBroadcastService.diagLine(mapMarkers)`: `map_markers=` after `bytes=` on both cores.
- Settings: `far_players.map_markers` (`SettingsSchemaSpecs`, the value check beside
  `far_players.mode`, `COMMENTED_SERVER_KEYS` / `_LEGACY_NAMES`, the hard-coded description, the
  commented line in `server.yaml` and `paper.yaml` above `update_interval_ticks`);
  `far_players.show_on_maps` (client, `SIDECAR_PATHS`, default true, hard-coded description,
  a comment line in `client.yaml`). `ServerConfigBase.mapMarkers()`.

**Client.**
- `ClientSessionGate`: `serverFarPlayerMapBits`, written on the accept path from any frame that
  carries flags, reset at JOIN and disconnect; any non-reason flag change takes the fast path.
  `ClientNetGlue.serverFarPlayerMapBits()`.
- `FarPlayerClientSupport.prefsEnabled(...)` (§3.5), used by the prefs frame; markers are cleared
  at JOIN and session end; `onMapMarkersRegistered()` re-sends prefs.
- `xplat/.../compat/XaeroMarkerBindings.java` (the bindings, recorded for the golden test) and
  `XaeroPlayerMarkers.java` (registration, proxies, `collect`, the production view); wired from
  `ModCompat` (`xaeroworldmap`; `xaerominimap` or `xaerominimapfair`).
- `xplat/.../networking/client/FarPlayerNameTagRule.java`: the team ladder, used by the markers
  and by the Fabric `FarPlayerRenderer`.
- `FarPlayerClientTracker.onRoster(uuid)` and `trackedView()` (marker identity across a full
  roster; no copy per map update).
- `common/.../diagnostics/MapMarkersStatus.java`, the snapshot's `mapMarkers` (schema 8), the
  "Map markers:" status line.
- Option "Show on Maps" (`lss:far_players_show_on_maps`, every loader) with
  `Tooltip.mapMarkerAnswer` and `MenuContext.MapMarkerAnswer`; strings in en_us, zh_cn, zh_tw.

**Goldens.** Minimap goldens in `gradle.properties` / `fabric/build.gradle` like the World Map
ones: `nlWMQvIZ` (fabric 26.6.3), `i4pchAk0` (neoforge 26.6.3), floor `bxZ2OjkZ` (fabric 26.5.1,
the oldest 26.3 build). Downloaded through Gradle's Modrinth Maven; each jar's full sha512 was
compared with Modrinth's and matched (prefixes recorded beside the pins).
`XaeroMarkerBindingSurfaceTest` checks every member each half records against the World Map
goldens (WM half) and the Minimap goldens (Minimap half), that the proxied interfaces have no
abstract method the proxies do not answer, and that exactly one `HudMod` accessor returns exactly
the manager. All six jars pass, the floors included.

**Deviations, each the smallest faithful change.**
1. Dimension key (§3.6): the markers hand Xaero the client level's own `level.dimension()` object,
   not `ResourceKey.create` through a seam. The guard already requires the far players' dimension
   to be the level's, so this is the very object Xaero compares by reference, and no per-line
   seam is needed.
2. Zeroing (§3.2): one rule in `SessionFlags.answer` instead of a list of sites: on
   `enabled=false` the marker bits survive only with reason `OFF_WORLD`. That covers `OFF_SERVER`,
   every revocation, and also a revocation the operator keeps private (reason 0), which a
   reason-based list would have missed.
3. Paper: the sender seam keeps `capabilities` (tests record it) and takes the flags int; the
   deny-only encoders stay as package-private test conveniences.
4. Template text (§5): "minus sneaking players" became "minus sneaking players and players whose
   team hides their name tag", since the adapter also applies the team rule and the plan's
   sentence would be false for those players.
5. Show on Maps tooltip (§5): "See /lss status for why markers are missing." became "If markers
   are missing, the mod's status command says why." Lang values may not name a command root
   (`ClientOptionCatalogTest.noLangValueSpellsACommandRoot`; option tooltips are rendered without
   the brand argument, so `/%s` would show literally).
6. Share My Position tooltip: the plan's sentence replaces the first sentence; the existing "Apply
   saves and activates this preference. Normal Minecraft tracking is independent." stay.
7. `/lss status` (§3.7): two states beyond the plan's list so that every state has a true line:
   "not connected", and "shown on the Minimap" (World Map unsupported here, Minimap allowed).
8. `settings-schema.json` has no enum field for any key; the three values are in the
   description, as for `far_players.mode`.
9. The xplat reload path is tested by a server gametest that calls
   `repushSessionConfig(true, false)` directly
   (`mapMarkersRideTheReplyAndAMarkersOnlyPushTellsACapableSessionOnce`); the full reconcile is
   tested on Paper (`PaperMapPolicyTest`).

**Tests** (final run on the branch head, Java 25 platform build, Java 21 for `:common:test`):
`:common:test` 1610, `:fabric:test` 2556 (6 skipped tool tests, as before), `:paper:test` 683,
`:neoforge:test` 25, `:sponge:test` 29, all passed; `:fabric:runGameTest` "All 105 required tests
passed". New: `SessionFlagsTest`, `MapMarkersSettingsTest`, `MapMarkersStatusTest`,
`XaeroPlayerMarkersTest`, `XaeroMarkerBindingSurfaceTest`, `ClientSessionGateMapMarkersTest`,
three `PaperMapPolicyTest` cases, wire pins in `SessionConfigFlagsWireTest` and `WireParityTest`,
the disjointness pin in `SessionOffReasonTest`, `ServiceGateStateTest` memo cases, the Show on Maps
tooltip test and the gametest above.

**Mutation checks (§7)**, each applied, run, seen red, restored (the file compared clean with git):
- drop the server-bit check: `XaeroPlayerMarkersTest.theIteratorIsEmptyUnlessEveryGateHolds`;
- a fresh object per update: `XaeroPlayerMarkersTest.eachPlayerKeepsOneObjectAcrossUpdatesAndAFullRoster`
  (and `xaeroReadsTheMarkersThroughTheRegisteredProxies`);
- drop the sneak skip: `XaeroPlayerMarkersTest.bothHalvesSkipTheLocalPlayerSneakingPlayersAndTeamHiddenPlayers`;
- the entity-present skip on the World Map half too:
  `XaeroPlayerMarkersTest.anEntityPresentPlayerIsSkippedOnTheMinimapOnlyAndKeptOnTheWorldMap`;
- a send site with no marker bits: xplat dimension push passing `"off"` →
  `MapPolicyWiringContractTest.everyFlagsVariableIsAssignedFromTheOneHelper`; the Paper dimension
  push passing `"off"` → `PaperMapPolicyTest.theDimensionChangePushCarriesTheMarkerBits`; the xplat
  repush passing `0` to `forSession` →
  `MapPolicyWiringContractTest.everyProductionForSessionCallPassesTheSessionFlags`;
- the memo back to the deny boolean:
  `PaperMapPolicyTest.aMarkersOnlyReloadPushesTheFlagsOnceToCapableSessions` and
  `ServiceGateStateTest.theMemoKeepsTheMarkerBitsAndDropsTheReasonBits`.

**Implementation review fold (§11 table I1-I11), as built.**
- `SessionFlags.effectiveMapMarkers` / `ServerConfigBase.effectiveMapMarkers()`; every send site
  reads the latter (the census now requires `.effectiveMapMarkers()`); `adoptedMapMarkers` holds
  the effective value on both cores.
- The flags-only skip on both cores compares `withoutReasons(answer(flags, enabled, reason))`;
  Paper gained `registeredOffReason(player)`, shared with its send wrapper.
- `XaeroPlayerMarkers`: the callback is `onChanged`, run on registration and when a READY half
  fails.
- `MapMarkersStatus`: `WAITING`, `NOT_AVAILABLE` (`refused(answered, enabled, reason)`),
  `ON_WORLD_MAP` / `ON_MINIMAP` / `ON_BOTH` replace `SHOWN_*`.
- `Tooltip.Condition.XAERO_MAP_INSTALLED`, `Tooltip.whenMapMarkersOn`, a `markersBothKey`;
  `MenuContext.xaeroMapInstalled`. The option moved to second place on the far-player page.
- `PaperCommands.farPlayersDiagLineOrNull` / `LSSServerCommands`: the line prints when the
  setting is not off; `map_markers=<value> (inactive: far_players.mode is off)` when the mode
  turns it off.
- New tests: `aMarkersOnlyReloadPushesOnceAndAModeOffReloadDropsTheBits` (server gametest,
  replaces the earlier direct-repush gametest), `PaperMapPolicyTest`
  `aModeOffReloadDropsTheMarkerBitsAndAModeOnReloadRestoresThem`,
  `aFlagsOnlyPushToADisabledAnswerIsNotRepeated`, `theDiagShowsTheMarkersOnAnEmptyServerWheneverTheyAreOn`,
  `SessionFlagsTest.theEffectiveMarkersAreOffWhileFarPlayersAreOff`,
  `MapMarkersStatusTest.aPendingHalfIsNotOnAndOnlyPendingHalvesAreWaiting` and
  `aRefusedSessionIsNotAvailableAndAWorldOffAnswerIsNot`; extended
  `XaeroPlayerMarkersTest.aFailureInsideAnUpdate...` and `ClientOptionCatalogTest.showOnMapsStatesTheServersAnswer`.
- Deviation: item 6a says "if every installed half is PENDING"; a FAILED half beside a PENDING
  one also reads "waiting" (the pending one may still start), and "unsupported" only when no half
  is pending or ready.
- Tests after the fold: `:common:test` 1613, `:fabric:test` 2556 (6 skipped tools),
  `:paper:test` 686, `:neoforge:test` 25, `:sponge:test` 29, all passed; `:fabric:runGameTest`
  "All 105 required tests passed".
- Mutation checks, each seen red and restored clean:
  mode ignored in `effectiveMapMarkers` → `SessionFlagsTest.theEffectiveMarkersAreOffWhileFarPlayersAreOff`,
  `PaperMapPolicyTest.aModeOffReloadDropsTheMarkerBitsAndAModeOnReloadRestoresThem` (and the diag test);
  Paper reload adopting the configured value → `aModeOffReloadDropsTheMarkerBitsAndAModeOnReloadRestoresThem`;
  xplat reload adopting the configured value, no `|| mapMarkersChanged`, no `adoptedMapMarkers`
  update, and the xplat pre-answer skip → each fails the gametest
  `aMarkersOnlyReloadPushesOnceAndAModeOffReloadDropsTheBits`;
  Paper pre-answer skip → `aFlagsOnlyPushToADisabledAnswerIsNotRepeated`;
  diag only with subscribers → `theDiagShowsTheMarkersOnAnEmptyServerWheneverTheyAreOn`;
  no prefs re-send on failure → `XaeroPlayerMarkersTest.aFailureInsideAnUpdateDarkensThatHalfAndHandsXaeroAnEmptyIterator`;
  PENDING counted → `MapMarkersStatusTest.aPendingHalfIsNotOnAndOnlyPendingHalvesAreWaiting`;
  refusal ignored → `MapMarkersStatusTest.aRefusedSessionIsNotAvailableAndAWorldOffAnswerIsNot`;
  option placed last → `ClientOptionCatalogTest.theShippedShapeIsPinned`;
  no Xaero condition, and Share My Position without the maps sentence →
  `ClientOptionCatalogTest.showOnMapsStatesTheServersAnswer`.

**Fold read (§11 F-R1..F-R5), as built.** `MenuContext.MapMarkerAnswer.of(answered, refused,
bits)` with `REFUSED`; `Tooltip.mapMarkerAnswer(worldMapOnly, notOnServer, refused)` and a
`markersRefusedKey`; `MapMarkersStatus` order: no Xaero map, unsupported, off in settings, not
connected, waiting, needs an LOD connection, not available, then the server's bits. The client
log line reads "This server does not show far players on maps right now (far_players.map_markers,
far_players.mode)". `LSSServerCommands.farPlayersDiagLineOrNull` is package-private for
`FarPlayersDiagLineTest`. Tests after it: `:common:test` 1613, `:fabric:test` 2557 (6 skipped
tools), `:paper:test` 686, `:neoforge:test` 25, `:sponge:test` 29, all passed;
`:fabric:runGameTest` all 105 passed. Mutation checks: `MapMarkerAnswer` ignoring the refusal →
`ClientOptionCatalogTest.showOnMapsStatesTheServersAnswer`; the xplat diag line without the
markers condition → `FarPlayersDiagLineTest.theLineShowsTheMarkersOnAnEmptyServerWheneverTheyAreOn`;
"waiting" first again → `MapMarkersStatusTest.aPendingHalfIsNotOnAndOnlyPendingHalvesAreWaiting`;
no memo skip on Paper → `PaperMapPolicyTest.aMarkersOnlyReloadPushesTheFlagsOnceToCapableSessions`
(and three more); no memo skip on xplat → the gametest
`aMarkersOnlyReloadPushesOnceAndAModeOffReloadDropsTheBits` (and two map-policy gametests).

**Not done here:** the §8 visual pass (maintainer, real clients; the §7 live check passed);
client gametests and `:sponge:bootSmoke` (they start a game client or a server); the ports to
1.21.1 (its Minimap accessor `getPlayerTracker()`, erased descriptors), 26.2, 1.21.11 and 26.4.
