# Settings files on drives without hard links plan (issue #559)

Status: PLANNED and reviewed (2026-12-29); decided by the maintainer (owner decision). Owner: maintainer runs. Target: 0.26.1 (the patch train after 0.26.0).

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
B2. A `CREATE_NEW` placeholder, then an atomic replace of it from the temporary: create-only, but a
   crash between the two steps leaves a 0-byte file and every later start fails with "Settings file
   is empty" until the player deletes it (treating 0 bytes as absent would break the rule that a bad
   document is never replaced by defaults). Rejected (review D3).
C. Tell the player to move the instance (the current error). Rejected: it is the bug.
D. Detect the filesystem type up front. Rejected: no portable way; trying the link is the
   detection.

## 3. Design

`installNew` becomes an instance method using a `Linker` held by the store (production
`Files::createLink`; a package-private constructor beside `Boundary` takes another one for tests):
1. `linker.link(target, temporary)`; `FileAlreadyExistsException` -> the existing
   "Settings target appeared during creation; existing bytes were preserved" (unchanged).
2. On `UnsupportedOperationException` or any other `FileSystemException` from the link:
   `Files.move(temporary, target)` with NO options (a code comment says why: `ATOMIC_MOVE` implies
   replace on both Linux and Windows). `FileAlreadyExistsException` from it -> the same "target
   appeared" exception; any other failure -> `SettingsException("Cannot create <file name> in
   <folder>: <reason>. Check that the folder is writable and the drive is not full or read-only.")`
   with the link failure added as suppressed.
3. When the fallback published the file, one line through the store's `report` consumer:
   "Created <file> without a hard link (this drive does not support them)". The existing
   "Created settings ..." line follows as today.
4. The callers' `finally { Files.deleteIfExists(temp) }` stays; after a move the temporary name is
   already gone.
5. The closing line after a settings failure ("Fix the file and restart the game/server. The file
   was not changed.", `LSSClientConfig`, `SettingsProblemText.serverBlock`) is false when there is no
   settings file at all. When the selected settings file does not exist after the failure, it says
   "Restart the game once the problem above is fixed." (server: "the server"). States: (a) fresh
   creation failed: no file, true; (b) JSON to YAML migration failed: no YAML, the JSON is unchanged,
   true; (c) an existing file failed to parse: file exists, the old sentence, unchanged.

Decision record `docs/decisions/<next>-settings-create-only-best-effort-without-links.md`: create-only
creation stays strict wherever hard links work and on Windows (no-replace `MoveFileEx`); on POSIX
filesystems without hard links it is a check-then-rename. The 2026-09-28 YAML plan's "a
check-then-move is insufficient ... fail with an actionable error" gets a pointer to it.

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

`SettingsStoreTest` (common, Java 21), with a store whose linker refuses:
- `installNew`: link refused (`FileSystemException`) -> target holds the temporary's bytes,
  temporary gone, the fallback report line seen; `UnsupportedOperationException` -> same;
- link refused and the target already exists -> `SettingsException` ("appeared"), old bytes kept,
  temporary kept for the caller to delete;
- link refused (`AccessDeniedException`) and the move fails too -> `SettingsException` with the
  link failure suppressed;
- end to end: `initialize()` creates a fresh client file that `read()` parses; a client JSON with
  an experimental key migrates to YAML plus sidecar, both readable;
- the existing `createOnlyPrimitiveCannotReplaceAnExistingTarget` stays (real link path).
- Closing line: a failed creation logs the "Restart ... once the problem above is fixed" line; a
  parse failure of an existing file keeps "Fix the file ..." (server block unit test; client by
  inspection or the existing client settings test if it covers the trailer).
Mutation checks: drop the fallback -> the "refused" tests fail; add `REPLACE_EXISTING` or
`ATOMIC_MOVE` to the fallback move -> the "target exists" test fails on Linux CI; drop the
fallback's `FileAlreadyExistsException` mapping -> the "target exists" test fails; route one
`migrate` call site around the linker -> the migration test fails.

Live: (1) the FAT32 loop-mount driver from §1 against the built jar (`initialize()` creates the
file, `saveDraft` round-trips main and sidecar); (2) a real client with its game directory on the
FAT32 loop mount on a private display: first start creates the settings file, join a local
server, receive columns, rejoin from the cache (other client writers use `ATOMIC_MOVE` with
`REPLACE_EXISTING`, which FAT supports, but the release note claims the mod starts, so it is run).
(3) The reporter's Windows exFAT confirmation with the beta jar (asked in the reply).

## 8. Visual pass

Nothing client-visible changes on a normal drive. No picture needed; the visual pass records this
item as "not client-visible on supported setups".

## 9. Release-notes bullet and issue reply

`- **exFAT and FAT32 drives** — the mod now starts when your game folder is on a drive without hard links, such as an exFAT USB drive.`

Client-worded on purpose: a server's LOD store (about 13 GB on the test server) does not fit FAT32's 4 GiB file limit, so no server FAT32 claim.

Reply now (bug confirmed, workaround, ask for their Minecraft version and a test of the beta), and at release (fixed in 0.26.1, close). Release target: a one-item 0.26.1 train opened as soon as 0.26.0 stable is out (its soak ends 2026-12-30 23:43 UTC): beta on 26.3, 1.21.1 and 26.4, 72 h, then stable on five lines. Not folded into 0.26.0 stable: that would ship code its beta never ran and re-gate five finished lines.

## 10. Risks and open questions

- POSIX-only check-then-rename window in the fallback (§2 A). Accepted: needs a second process
  creating the same settings file in the same millisecond window on a FAT drive mounted on
  Linux/macOS; the loser's bytes are a fresh default file either way.
- Exceptions the fallback catches: `FileSystemException` includes `AccessDeniedException` and
  `NoSuchFileException`, so the fallback can also run on NTFS or ext4 after a transient link error
  (for example antivirus). Safe: the move is no-replace, and on failure the player gets the move's
  error with the link failure attached.
- FAT32 stores modification times in 2-second steps, which weakens `identityMatches` (a narrowing
  check behind the hash check). Not a breakage.
- Windows `MoveFileEx` semantics are from the JDK's documented behaviour, not run on Windows
  exFAT here.

## 11. Review fold

Panel 2026-12-29: two Opus (correctness and failure cases with a mandate to refute the root cause;
decisions critic). Root cause and fallback not refuted. Every finding verified against the code.

| # | Finding | Disposition |
| --- | --- | --- |
| C1 | Only `createLink` blocks startup; other writers use ATOMIC_MOVE+REPLACE (FAT-safe); server store > 4 GiB on FAT32 | Folded: release note client-worded (§9) |
| C2 | Exception types: Linux EPERM and Windows ERROR_INVALID_FUNCTION/NOT_SUPPORTED surface as `FileSystemException`; Windows non-atomic move is `MoveFileEx(..., 0)` | Confirms §2 A; no change |
| C3 | An `ATOMIC_MOVE` in the fallback would silently replace (Linux skips the exists check; Windows passes REPLACE_EXISTING) | Folded: code comment + mutation (§3, §7) |
| C4 | Callers' finally blocks and ordering fine; old message text pinned nowhere | No change |
| C5 | End-to-end test underspecified; migration (sidecar + main) untested without links | Folded: linker on the instance, fresh + migration tests (§3, §7) |
| C6 | Fallback also runs after transient link errors on NTFS/ext4 | Folded into §10 (safe, no-replace) |
| C7 | POSIX check-then-rename window real | Already accepted in §10 |
| D1 | Live check only covers `SettingsStore`; note claims "starts" | Folded: real-client live check on the FAT32 mount (§7) |
| D2 | Windows exFAT never run | Folded: ask the reporter to test the beta; ask their MC version (§9) |
| D3 | Placeholder (CREATE_NEW then replace) leaves a 0-byte file on a crash | Rejected alternative; recorded in §2 as B's sibling |
| D4 | Reverses a written design decision without a record | Folded: decision record + pointer in the YAML plan (§3) |
| D5 | "Fix the file" trailer is false when no file exists; new error not actionable | Folded: actionable message, trailer by state (§3.2, §3.5) |
| D6 | Fallback is silent | Folded: one report line (§3.3) |
| D7 | Target 0.26.1, one-item train right after 0.26.0 | Folded (§9) |
| D8 | Workaround: either brand's file is picked up; copy from the same version | Folded into the reply |
| D9 | Tests: AccessDenied+move-fails; drop the FAE mapping mutation | Folded (§7) |

## 12. As built

(filled at implementation)
