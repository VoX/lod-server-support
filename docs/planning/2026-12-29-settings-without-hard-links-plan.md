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
     fails with `ERROR_ALREADY_EXISTS` when the target exists: create-only, as the link (a FAT
     rename has no journal, so it is not crash-atomic; the temporary is forced first).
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

`installNew` stays static and takes the store's `Linker` and `report` (production
`Files::createLink`; a package-private constructor beside `Boundary` takes another linker for tests):
1. `linker.link(target, temporary)`; `FileAlreadyExistsException` -> the existing
   "Settings target appeared during creation; existing bytes were preserved" (unchanged).
2. On `UnsupportedOperationException` or any other `FileSystemException` from the link:
   `Files.move(temporary, target)` with NO options (a code comment says why: `ATOMIC_MOVE` implies
   replace on both Linux and Windows). `FileAlreadyExistsException` from it -> the same "target
   appeared" exception; any other failure -> `SettingsException("Cannot create <file> in <folder>
   (<reason>). Check that the drive is still connected, the folder is writable, and no other program
   is using it.")` with the link failure added as suppressed. `<reason>` is plain: the
   filesystem's reason when it gives one, else "access denied", "file or folder not found", "not
   supported" or the exception's class name.
3. When the fallback published the file, one line through the store's `report` consumer:
   "Created <file> by moving it into place, because the drive refused a hard link (<reason>)". It
   does not claim the drive lacks hard links: the fallback also runs after a transient link error
   (antivirus on NTFS, a security policy). The existing "Created settings ..." line follows.
4. The callers' `finally { Files.deleteIfExists(temp) }` stays; after a move the temporary name is
   already gone.
5. The closing lines after a settings failure ("Fix the file and restart ...", the client status
   verdict `lss.status.verdict.settings_broken` and its translations) stay as they are. After this
   fix, creation fails only when the folder itself is unwritable, full or read-only, and the problem
   line the block lists (point 2) names the folder and what to check. Rewording four surfaces and
   their translations for that rare state is out of proportion for a patch (review D5, partly
   folded).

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
- The fallback's failure message names the file and folder.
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
| D5 | "Fix the file" trailer is false when no file exists; new error not actionable | Partly folded: actionable message (§3.2); closing lines unchanged, reason in §3.5 |
| D6 | Fallback is silent | Folded: one report line (§3.3) |
| D7 | Target 0.26.1, one-item train right after 0.26.0 | Folded (§9) |
| D8 | Workaround: either brand's file is picked up; copy from the same version | Folded into the reply |
| D9 | Tests: AccessDenied+move-fails; drop the FAE mapping mutation | Folded (§7) |

## 11b. Implementation review fold

One Opus reviewer on commit 52cf68cff (correctness, tests, words people read, the decision record).
Nothing blocking; code flow, catch order, callers and Java 21 confirmed.

| # | Finding | Disposition |
| --- | --- | --- |
| I1 | Log line "this drive does not support them" false after a transient link error on NTFS | Folded: "by moving it into place, because the drive refused a hard link (<reason>)" |
| I2 | Error reads badly when the exception message is only a path; hint misses a removed drive or a held file | Folded: plain reason + "drive is still connected ... no other program is using it" |
| I3 | Decision 0013 says the window exists only on drives without links | Folded: "only when the hard link fails"; two lines on a migration with sidecar |
| I4 | Plan §3 drifted from the code (static method, reason format) | Folded |
| I5 | Test gaps: suppressed link failure on "appeared"; a working link reports nothing | Folded: both asserted |
| I6 | Second reviewer (0.26.1 train): no blocker or major; OS-reason text in the info line ("Operation not permitted") may read as a permissions problem | Kept: an INFO line, true in every state that prints it; the OS reason is quoted as the drive's answer |
| I7 | Same: §2A called the Windows move "atomic"; FAT has no journal | Folded: wording |
| I8 | Same: the D5 trailer ("Fix the file") when the move also fails | Kept as D5 (rare: folder unwritable, full or gone) |

## 11c. Release-wide review fold (0.26.1, 2026-12-31)

Three reviewers on everything since 0.26.0 (failure cases and lifecycle; ports and line drift; a
decisions critic). No blocker, no major. Every finding was checked against the code.

| # | Finding | Disposition |
| --- | --- | --- |
| R1 | Every settings path (fresh, migration, saves, sidecar, four server loaders, CLI) works without hard links; `createLink` exists only in `SettingsStore` | Confirmation |
| R2 | First creation on a read-only or full drive fails in `writeTemp` with the raw OS message, before the new wording applies | Kept for 0.27.0: older behaviour, a broken drive; the fix is one wrapper in `createFresh`/`migrate` |
| R3 | The private SQLite jar is extracted without a sync; a cut on FAT can leave a truncated jar that disables the store until deleted by hand | Kept for 0.27.0 (older behaviour, not settings): force before the move, re-extract on a hash mismatch |
| R4 | The notice-caps file uses a fixed temp name and no sync | Kept for 0.27.0 (nit) |
| R5 | The fix is byte-identical on 1.21.1, 26.4, 26.2 and 1.21.11; no line-adapted file creates settings another way; JDK 21 and 25 behave alike | Confirmation |
| R6 | `docs/reference/settings.md` does not explain the new INFO line | Kept: the line explains itself |
| R7 | The soak cannot run the changed code (both soak rigs already have settings files on drives with links) | Accepted: the 0.26.1 stable waits for the 72 h soak AND either the reporter's Windows exFAT confirmation or a Windows exFAT run; the release record says the soak did not run this code |
| R8 | Merging #560 closed #559 before release | Fixed: #559 reopened; it closes at the stable release |
| R9 | Release bullet should not say "hard links" | Folded: "exFAT and FAT32 drives" bullet |
| R10 | A player whose settings never loaded had far-player sharing forced off; after the fix they get the template default (on) | Recorded: not a default change; the #559 release reply says it |
| R11 | On Windows, the second of two instances starting together for the first time is switched off for that session ("appeared") instead of reading the winner's file; also on NTFS | Kept for 0.27.0 (older behaviour) |
| R12 | A CI job on a vfat loop mount would keep a drive without hard links covered | Kept for 0.27.0 (about 1 h) |
| R13 | Keep design A (no lock file, no filesystem detection); keep beta-first; no 1.21.11 beta (the reporter has a CI build of the same `common` code) | Agreed |

## 12. As built

Prepared 2026-12-29 on `maint/559-settings-without-hard-links` (off `origin/main` 4b93be2e6, the
0.26.0-beta.1 merge); cherry-picked onto the 0.26.1 train when it opens.

- `SettingsStore`: package-private `Linker` held by the store (public constructors use
  `Files::createLink`); static `installNew(temporary, target, linker, report)` used by
  `createFresh` and both `migrate` installs; fallback `Files.move` with no options; the report line
  "Created <file> by moving it into place, because the drive refused a hard link (<reason>)";
  failure message "Cannot create <file> in <folder> (<reason>). Check that the drive is still
  connected, the folder is writable, and no other program is using it." with the link failure
  suppressed (wording after the implementation review, §11b).
- Decision record 0013; pointer in the YAML settings plan §4 step 4.
- Tests: four new `SettingsStoreTest` cases (fallback for `FileSystemException` and
  `UnsupportedOperationException` with the report line; existing target never replaced; failed
  move names the folder and keeps the link failure; fresh client file plus JSON migration with
  sidecar through a refusing linker, two report lines). `:common:test --tests
  'dev.vox.lss.common.config.*'` green.
- Mutation checks, each caught: fallback removed (4 tests red); `REPLACE_EXISTING` in the fallback;
  `ATOMIC_MOVE` in the fallback; fallback's `FileAlreadyExistsException` mapping removed; the
  sidecar install bypassing the linker; the main migration install bypassing the linker (after the
  migration test learned to count the two report lines; it first survived the sidecar mutation).
- Live (1), FAT32 loop mount, built `common` jar: fresh client file created with the report line;
  `saveDraft` wrote main and sidecar; JSON migration created sidecar and main (two report lines,
  `lod.source: "lss"` in the sidecar); fresh server file created. Live (2) (a real client on the
  FAT32 mount) runs on the train's gate jars.
