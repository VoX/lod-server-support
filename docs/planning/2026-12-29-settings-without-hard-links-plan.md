# Settings files on drives without hard links plan (issue #559)

Status: PLANNED (2026-12-29). Owner: maintainer runs. Target: 0.26.1 (the patch train after 0.26.0).

## 1. Problem and evidence

#559 (llgdd): the client mod does not work when the Minecraft instance is on an exFAT drive
(Fabric, Windows), "because it seems to be using hard links".

Root cause, from the code: `SettingsStore.installNew` publishes a NEW settings file with
`Files.createLink(target, temporary)`, so creation is create-only even when another process races
the target (YAML settings plan 2026-09-28, "a tested create-only primitive (for example, a hard link
...)"). exFAT and FAT32 have no hard links. The link fails, `installNew` turns that into
`SettingsException("Create-only atomic settings installation is unsupported here; use a filesystem
supporting same-directory hard links")`, no settings file is written, and:

- client: `LSSClientConfig` keeps the inactive defaults (receive off, far players off, map
  ingestion off), logs "lss-client-config.yaml has 1 problem, so the mod is switched off ... Fix the
  file and restart the game", and says the same in chat and `/lss status`. There is no file to fix.
  It fails again at every start.
- server: same on a server whose `config/` is on such a drive (service disabled).

`installNew` has three callers: fresh creation (`createFresh`), and the JSON to YAML migration
(main file and, on the client, the experimental sidecar). Draft saves use
`Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`, which FAT filesystems support.

Reproduced 2026-12-29 on a FAT32 loop mount (`mkfs.fat -F 32`, kernel vfat) with the released
0.26.0 `common` jar and a 10-line driver calling `new SettingsStore<>(dir, "lss",
SettingsSchema.client()).initialize()`:
- vfat: `SettingsException: Create-only atomic settings installation is unsupported here ...`,
  cause `FileSystemException: ... Operation not permitted`; the directory is left empty.
- ext4 (control): `Created settings .../lss-client-config.yaml`.
- vfat with a settings file copied in from ext4: `initialize()` succeeds, and `saveDraft` writes
  the main file and creates the sidecar (ATOMIC_MOVE works on vfat). So creation is the only step
  that needs a hard link. An empty file is not a workaround ("Settings file is empty").

Windows exFAT itself was not run (no Windows exFAT volume on the box); Windows returns an error
from `CreateHardLinkW` on FAT/exFAT volumes, which the JDK reports as a `FileSystemException`, the
same branch.

## 2. Approaches considered

A. **Keep the hard link; when the filesystem refuses it, publish with a plain no-replace move
   (chosen).** `Files.move(temporary, target)` without `REPLACE_EXISTING`:
   - Windows: `WindowsFileCopy.move` passes no `MOVEFILE_REPLACE_EXISTING` to `MoveFileEx`, which
     fails with `ERROR_ALREADY_EXISTS` when the target exists: create-only and atomic, as the link.
   - POSIX: `UnixFileSystem.move` (JDK 25 source, lines 828-864) `lstat`s the target, throws
     `FileAlreadyExistsException` if it exists, then `rename(2)`s. The file content appears
     whole (a rename), but there is a window between the check and the rename in which a file
     created by another process would be replaced. Only on POSIX filesystems that refuse hard
     links (FAT mounted on Linux or macOS), only for the very first creation.
   - The hard link stays the first choice everywhere it works, so ext4, NTFS, APFS behave exactly
     as today.
B. Write the target directly with `CREATE_NEW`: create-only on every filesystem, but the content
   is not atomic. A crash or a concurrent reader can see a partial file, which the next start
   reports as a broken settings file. Worse failure than A's narrow race.
C. Tell the player to move the instance (the current error). Rejected: it is the bug.
D. Detect the filesystem type up front. Rejected: no portable way; trying the link is the
   detection.

## 3. Design

`installNew(temporary, target)`:
1. `Files.createLink(target, temporary)`; `FileAlreadyExistsException` -> the existing
   "Settings target appeared during creation; existing bytes were preserved" (unchanged).
2. On `UnsupportedOperationException` or any other `FileSystemException` from the link:
   `Files.move(temporary, target)` (no options). `FileAlreadyExistsException` from it -> the same
   "target appeared" exception; any other failure -> `SettingsException("Cannot create the
   settings file here: <reason>")` with the link failure added as suppressed.
3. The callers' `finally { Files.deleteIfExists(temp) }` stays; after a move the temporary name is
   already gone.

A package-private overload takes the link step as a function so tests can simulate a filesystem
that refuses links (`installNew(temporary, target, Linker)`); production uses `Files::createLink`.

No other path changes. Same code on every line (`common` is shared, Java 21 classes).

## 4. Per-line differences

None. `common/.../SettingsStore.java` is shared on 26.3, 1.21.1, 26.4, 26.2 and 1.21.11; each line
syncs to main's commit. Frozen lines (26.1, 1.21.10) are not touched (not a crash or security fix
under the frozen-line rule; the frozen-line reply applies if someone asks there).

## 5. Settings

No settings change, no new keys, no default changes. Downgrade: unaffected (the file written is
byte-identical to today's).

## 6. Wire and protocol impact

None.

## 7. Tests

`SettingsStoreTest` (common, Java 21):
- link refused (`FileSystemException`) -> target holds the temporary's bytes, temporary is gone;
- link refused (`UnsupportedOperationException`) -> same;
- link refused and the target already exists -> `SettingsException`, old bytes kept, temporary
  kept for the caller to delete;
- the existing `createOnlyPrimitiveCannotReplaceAnExistingTarget` stays (real link path).
- End to end through the seam: a store whose links are refused creates a fresh client file that
  `read()` parses (via the overload used by a test-only constructor path, or by calling
  `installNew` directly if the store does not expose the seam).
Mutation checks: drop the fallback (link failure rethrown) -> the two "refused" tests fail; pass
`REPLACE_EXISTING` in the fallback -> the "target exists" test fails.

Live: re-run the FAT32 loop-mount driver from §1 against the built jar: `initialize()` creates
the file, `saveDraft` round-trips. Release gates as usual.

## 8. Visual pass

Nothing client-visible changes on a normal drive. No picture needed; the visual pass records this
item as "not client-visible on supported setups".

## 9. Release-notes bullet and issue reply

`- **exFAT and FAT32 drives** — the mod now starts when Minecraft is installed on a drive without hard links, such as an exFAT USB drive.`

Reply now (bug confirmed, workaround), and at release (fixed in 0.26.1, close).

## 10. Risks and open questions

- POSIX-only check-then-rename window in the fallback (§2 A). Accepted: needs a second process
  creating the same settings file in the same millisecond window on a FAT drive mounted on
  Linux/macOS; the loser's bytes are a fresh default file either way.
- Exceptions the fallback catches: `FileSystemException` includes `AccessDeniedException`; the
  move then fails the same way and the player gets the move's error. No new hazard.
- Windows `MoveFileEx` semantics are from the JDK's documented behaviour, not run on Windows
  exFAT here.

## 11. Review fold

(filled after P4)

## 12. As built

(filled at implementation)
