# 0012 Far players appear on map mods only where the operator allows it

Status: accepted 2026-12-22 (maintainer, under VoX's hand-over of 2026-11-12), after a two-reviewer
plan review. Plan: [far players on Xaero's maps](../planning/2026-12-22-far-players-on-xaero-maps-plan.md).

## Decision

Far players can be shown as markers on Xaero's World Map and Minimap (#538), but only on servers
whose operator sets `far_players.map_markers` to `"world_map"` or `"all"`. The default is `"off"`.
The setting is a request to unmodified clients, like `privacy.request_no_map_ingestion`: the
positions reach far-player clients either way.

Markers show exactly the players far players already show, so a player hidden from far players
(excluded, opted out where the mode allows it, vanished, hidden by permission) never appears. On
top of that, markers follow the far-player name tag's rules: sneaking players and players the team
name-tag rule hides get no marker.

LSS's own renderer keeps its stance: depth-tested only, no see-through pass. The see-through
in-world heads that Xaero's Minimap draws for tracked players are Xaero's display, reached only
when the operator picks `"all"`; the template says so.

## Why

- A marker is a different exposure from the 3D model: name, head and exact position in every
  direction, underground, without looking. Turning that on for every server with an update would
  change what players are exposed to without anyone deciding it.
- Xaero's own equivalent (`everyoneTracksEveryone`) is off by default.
- Splitting `"world_map"` from `"all"` lets an operator give players a map without a radar and
  in-world heads, which matter most for PvP.

## Consequences

- Few servers will turn it on at first. The client tells players why markers are missing
  (`/lss status`), and the reply and README show the one-line enable.
- Turning the default on later is a visibility default change and needs VoX.
- A later JourneyMap backend fits the same setting (its wording is not Xaero-specific).

## Revisit when

Operators ask for a per-player permission (the session bit already allows it), or Xaero adds a
per-location control to its tracker API.
