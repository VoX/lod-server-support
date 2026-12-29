# 0013 Settings files are created on drives without hard links

Status: accepted 2026-12-29 (maintainer, under VoX's hand-over of 2026-11-12), after a two-reviewer
plan review. Plan: [settings without hard links](../planning/2026-12-29-settings-without-hard-links-plan.md).
Amends the create-only rule of the [YAML settings plan](../planning/2026-09-28-yaml-settings-implementation-plan.md) (§4).

## Decision

A new settings file (fresh, or migrated from JSON) is still published with a hard link, which never
replaces a file another process created in the meantime. When the drive refuses hard links (exFAT
and FAT32, #559), it is published with a plain move that does not replace an existing file:

- Windows: `MoveFileEx` without `MOVEFILE_REPLACE_EXISTING`. Create-only, like the link.
- Linux and macOS: the JDK checks that the target is absent, then renames. A file created by
  another process in that short window would be replaced. Only when the hard link fails (in
  practice exFAT and FAT32; also a link refused for another reason, such as a security policy),
  only for the first creation.

## Why

- Without it the mod switched itself off on every start for anyone whose game folder is on such a
  drive, and told them to fix a file that did not exist.
- The window only matters for two processes creating the same settings file at once on a FAT drive
  mounted on Linux or macOS; both write the same deterministic template or migration.
- The alternatives fail worse: writing the target directly can leave a partial file, and a
  placeholder file can be left empty by a crash. Either makes every later start fail until the
  player deletes the file.

## Consequences

- A log line says when a file was moved into place because the link was refused (two lines when a
  migration also writes the experimental sidecar).
- If the move fails too, the error names the folder and what to check.
