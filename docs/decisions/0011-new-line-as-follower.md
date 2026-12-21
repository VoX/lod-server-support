# 0011 A new Minecraft line starts as a follower, and its first releases go through the beta

Status: accepted 2026-12-14 (maintainer, under VoX's hand-over of 2026-11-12). Amends 0001 and 0002.

## Decision

A new Minecraft version whose main terrain consumer (Voxy) has no build for it gets a follower
line: `support/mc<version>`, tier `full` in `config/lines/lines.json`, synced to main like any
support line. Main keeps its Minecraft version until Voxy publishes a build for the new one, or
the new line's downloads pass main's in a release, whichever comes first; the move is a plan of
its own. A follower is never Latest.

From its first release a follower ships in every beta with 26.3 and 1.21.1:
`LSS_RELEASE_LINES=1.21.1,<follower>,26.3`. The Modrinth test server stays on main's Minecraft,
so the follower soaks for the same 72 hours on a local server of its version, with an upgraded
copy of a real world, its `diag` and `store status` read at the start, middle and end.

## Why

Main is where features are built and checked, and the checks that matter most (Voxy, the
Distant Horizons rig, Folia, Sponge, the test server, most players) need main's version. Waiting
for Voxy would leave every server on the new version without the mod for an unknown time.
26.4 (2026-12) was the first case: no Voxy build, Fabric and Paper only.

## Consequences

- The follower's release notes say plainly what its players get without Voxy (map filling) and
  what they do not (distant terrain; far players end in the game's fog at the render distance).
- A platform that is alpha or beta upstream is shipped only as experimental, or held back.
- The release tools stop on a requested line that `lines.json` does not list.

## Revisit when

Voxy publishes a build for the follower's version, or its downloads pass main's.
