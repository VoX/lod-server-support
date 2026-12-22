# Far players on Xaero's maps plan (issue #538)

Status: PLANNED (2026-12-22). Owner: maintainer runs. Target: 0.26.0 (the train after 0.25.0).

## 1. Problem and evidence

#538 (rmfandyplayz) asks that the players LSS already sends as far players appear as markers on
Xaero's Minimap and World Map, the same way Xaero shows players its own server half tracks.

Facts checked on 2026-12-22 against the published jars (javap, no code run):

- **World Map** (1.47.3 for 26.3, 1.47.0 for 1.21.1, and the floor golden `f9XDypdw`): a public
  static `xaero.map.WorldMap.playerTrackerSystemManager` of type
  `xaero.map.radar.tracker.system.PlayerTrackerSystemManager` with
  `register(String, IPlayerTrackerSystem<?>)`. `IPlayerTrackerSystem<P>` has `getReader()` and
  `getTrackedPlayerIterator()`; `ITrackedPlayerReader<P>` has `getId(P)`, `getX/Y/Z(P)` and
  `getDimension(P)` returning `ResourceKey<Level>`.
- **Minimap** (26.6.3 for 26.3): `xaero.common.HudMod` (instance) has
  `getRenderedPlayerTrackerManager()` returning
  `xaero.hud.minimap.player.tracker.system.RenderedPlayerTrackerManager` with
  `register(String, IRenderedPlayerTracker<?>)`; the reader interface has the same five methods.
  Minimap 26.4.2 (1.21.1) names the accessor `getPlayerTracker()` and still carries a deprecated
  `getPlayerTrackerSystemManager()` of the older `xaero.common.minimap.radar.tracker.system` API.
  The accessor name is resolved per jar, by return type, not by name.
- The World Map collector keys elements by `getId` and rebuilds an element when the player object
  is a different object (`if_acmpeq` on `getPlayer()`), so each tracked player needs one stable
  object for its lifetime, not a new record per update.
- Xaero takes the head and name from the tab list (`ClientPacketListener.getPlayerInfo(uuid)`),
  and hides elements in another dimension than the client's.
- LSS's client tracker (`FarPlayerClientTracker`) already holds UUID, name, dimension and a motion
  interpolator for every player the server sends, inside the server's and the client's
  `[min, max]` ring. The server sends near players too (the renderer hands off to the real entity
  by vanilla's own cull test), so the tracker covers near and far.
- Players the server never sends (excluded, opted out, vanished, hidden by permission, beyond the
  ring) never reach the tracker, so a marker can only show what the far-player renderer could
  already draw.

## 2. Approaches considered

A. **Register an LSS tracker system with each Xaero mod (chosen).** Reflection plus a
   `java.lang.reflect.Proxy` for the two Xaero interfaces; no compile dependency, no Xaero code in
   the tree, the same pattern as the map ingestion bridge. Xaero draws, filters and styles the
   markers itself, so they look like Xaero's own player markers and follow the player's Xaero
   settings.
B. Feed Xaero's own synced-player manager (`ClientSyncedTrackedPlayerManager`). Rejected: it is
   Xaero's server-sync state; writing into it mixes our data with theirs and its reset packets
   would wipe ours.
C. Speak Xaero's own tracked-player packets from the LSS server. Rejected: impersonates another
   mod's wire, breaks when Xaero is also on the server, and Paper/Sponge would have to emulate it.

## 3. Design

1. **Server permission (opt-in).** A server setting lets the operator allow markers. The server
   sets a new `sessionFlags` bit `SESSION_FLAG_ALLOW_FAR_PLAYER_MAP = 0x10` on the v20
   SessionConfig (only for sessions that declared `CAPABILITY_MAP_POLICY`, which every 0.19+ client
   does; older clients get no flags field, exactly as today). Fabric, NeoForge, Paper, Folia and
   Sponge read the setting through the same `forSession` path; `/lsslod reload` re-pushes the
   SessionConfig, so a change applies live. Absent field = unchanged (the existing rule); a server
   older than 0.26 never sets the bit, so markers stay off there.
2. **Client state.** `ClientSessionGate` records `serverAllowsFarPlayerMap` on the accept path,
   next to the map-ingestion flag, reset on disconnect.
3. **Subscription.** Today the prefs `enabled` field equals the renderer toggle. It becomes
   `renderer || (markers && serverAllowsFarPlayerMap && a Xaero map is loaded)`, so a player who
   turned the 3D renderer off but wants markers still gets positions, and nobody subscribes for
   markers that cannot be shown. The renderer keeps reading its own toggle, so it draws nothing
   when only markers asked for the feed. Prefs are re-sent when this value changes (Sodium Apply,
   `/lss reload`, a SessionConfig that flips the bit).
4. **The Xaero adapter** (`xplat/.../compat/XaeroPlayerMarkers`):
   - Registered once, at client start after mods are loaded, with each Xaero mod that is present,
     under the id `"lss_far_players"`. A failed lookup logs one INFO line and disables that half;
     it never throws into Xaero or into LSS.
   - Holds one stable `Marker` object per UUID (mutable position), created on first sight and
     dropped when the tracker drops the player.
   - The iterator is empty unless all hold: markers toggle on, the server bit set, a session
     established. So turning it off, or a server reload that clears the bit, removes every marker
     within one Xaero refresh.
   - Positions come from `FarPlayerMotion.sample(now)` (the same smoothing as the renderer), read
     on the render thread only (the tracker's single-thread contract). The dimension key is built
     once per tracker dimension change through the line's existing dimension-key seam.
   - Excludes the local player.
5. **Not included:** JourneyMap (closed API surface; a separate request if asked), players in other
   dimensions, a separate map-only range, a server-side Xaero sync.

## 4. Per-line differences

| Line | Notes |
| --- | --- |
| 26.3 (main) | Fabric and NeoForge (NeoForge has no far-player renderer here; markers work anyway, since the tracker is loader-neutral). |
| 1.21.1 | Minimap accessor `getPlayerTracker()`; intermediary names do not matter (Xaero names are not remapped, MC types erased in the binding test). |
| 26.2, 1.21.11 | Ported for the stable release if the binding test passes on their Xaero goldens. |
| 26.4 | Follower; ported with main. |
| Paper, Folia, Sponge | Server half only: the setting and the bit. |

## 5. Settings

Server (all platforms), commented in the template with the default in code (decision 0009), so a
0.26 file still loads on 0.25:

```yaml
far_players:
  # map_markers: false # Allow clients to show far players on Xaero's maps. Off = no markers.
```

Client, in the experimental sidecar (like `far_players.extend_far_plane`), so the main client
file stays readable by 0.25 and older:

```yaml
far_players:
  map_markers: true # Show far players on Xaero's Minimap and World Map when the server allows it.
```

Sodium options: one toggle "Show on maps" under far players, with zh_cn and zh_tw strings, tooltip
"Shows far players on Xaero's maps. Only works on servers that allow it."

Defaults: server off (matches Xaero's own `everyone_tracks_everyone`, default false, and keeps
every existing server's visibility exactly as it is after the update); client on (it acts only
where the operator allowed it). Turning the server default on later is a visibility default
change: that is VoX's call, not this plan's.

## 6. Wire and protocol impact

One new bit in the existing `sessionFlags` field. Clients 0.19 to 0.25 test bits 0 to 3 only and
ignore it; servers older than 0.26 never send it. No protocol version change, no new channel, no
change to far-player frames. `SessionConfigS2CPayload.forSession` stays the only production send
(census-pinned); the Paper hand encoder gets the same parity pin.

## 7. Tests

- Unit: `sessionFlagsFor` sets 0x10 only with the setting on and the capability declared; absent
  stays absent; the off-reason bits still compose. Client gate: the flag follows the accept path,
  absent keeps it, disconnect clears it.
- Unit: prefs `enabled` truth table (renderer, markers, server bit, Xaero present).
- Unit: marker set lifecycle: stable identity across updates, removal when the tracker drops a
  player, empty when the bit or the toggle is off, local player excluded.
- Binding surface: every resolved Xaero member against the World Map goldens and new Minimap
  goldens per line (classfile level, as `XaeroBindingSurfaceTest`).
- Settings: template round-trip, the commented server key, the sidecar key, a 0.25-readable main
  file.
- Mutation checks: drop the server-bit check, return a fresh object per update; both must fail a
  test.
- Live: a Fabric 26.3 server with the setting on, two clients with Xaero Minimap and World Map;
  the second client 1000 blocks away shows on the first client's minimap edge and world map; with
  the setting off and `/lsslod reload`, the markers disappear.

## 8. Visual pass

- World Map open, a far player 1500 blocks away: the marker with its head is at the right place
  (compare the coordinates on hover with `/lss diag`). Pass: marker within one map pixel at the
  zoom used, head not a default skin when the tab list has a skin.
- Minimap: the same player at the edge in the right direction. Pass: direction matches F3.
- Setting off on the server, reload: no marker. Pass: none in the next frame grab.

## 9. Release notes and reply

Release notes (`### New Features`):
`- **Far players on Xaero's maps** — servers can let players see far players on Xaero's Minimap and World Map (\`far_players.map_markers\`).`

Reply on approval:

> @rmfandyplayz Thanks for the idea and the research. We'll add it in the next release after
> 0.25.0. LSS will add far players to Xaero's Minimap and World Map as normal player markers. The
> server owner has to allow it first with a new setting (off by default), and each player can turn
> it off in their own settings. It only shows players the server already sends as far players, so
> exclusions and opt-outs still apply. I'll update this issue when it ships.

## 10. Risks and open questions

- Xaero API drift: guarded by the binding test on every line's goldens; a mismatch disables the
  half that failed, with one log line.
- Gameplay: a radar on PvP servers. Mitigated by the server opt-in.
- Duplicate markers when Xaero's own server sync also tracks the same player: Xaero keys elements
  by UUID across systems; to confirm in the live check which system wins and that nothing doubles.

## 11. Review fold

(filled after the plan review)

## 12. As built

(filled at implementation)
