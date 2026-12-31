# New settings in existing server files plan (issue #569)

Status: decided by the maintainer (owner decision; VoX asked for it in this release, 2026-12-31).
Target: 0.26.1. Amends the "startup never rewrites a settings file" rule for one case on the server.

## 1. Problem

#569 (rmfandyplayz, after turning on `far_players.map_markers` in #538): an update adds a setting,
but an existing `lss-server-config.yaml` never shows it. The operator has to learn from the web that
it exists, what it is called and which group it goes in.

The file format is not the problem: `config_version` stays 1 and every setting added since YAML
arrived (0.16.0) has a default in the schema. What is missing is that the file tells its owner.

Server settings added since 0.16.0 (from the tags): `privacy.request_no_map_ingestion` (0.19),
`far_players.hide_permission_holders` (0.21), `service.show_permission_refusal` (0.23),
`generation.outside_world_border` (0.24), `far_players.map_markers` (0.26). 45 keys are older.

## 2. Constraints

- A version that does not know a key refuses the whole file (decision 0009). Anything LSS adds on its
  own must be a comment, or an update followed by a rollback switches the mod off.
- LSS must not change what the operator configured, nor their formatting and comments.
- An operator who deletes an added line must not get it back at every start.
- A hand-trimmed file is a choice: the 45 older settings are not listed in it.
- Deleting a "#" must be harmless: the line then sets the default.
- Nothing here may stop the server settings from loading.

## 3. Approaches

A. **Insert the new settings as commented lines, as text, once (chosen).**
B. Write them as live keys: breaks every rollback (see §2). Rejected.
C. Only name them in the console (the issue's fallback): easily missed, and the operator still has to
   find the group and the spelling. Kept as the fallback when the file cannot be written.
D. Regenerate the file from the template with the operator's values: loses their comments and order.
E. A regenerated reference file next to the config, or a command that prints the settings: neither
   puts the setting where the operator edits, and both have to be known first.
F. Bump `config_version`: older versions refuse any number but 1, so it breaks rollbacks for nothing.

## 4. Design (after the review, §9)

`NewSettingsListing` (common, pure: bytes in, bytes and names out). `YamlServerConfig` opts in with
`SettingsStore.offeringNewSettings()`; everything else that opens a store only reads. It runs for a
file that loaded, at every server start (a player's own server file in singleplayer included).

1. `SettingsSchema.SERVER_ADDED_IN`: path to the version that added it (the five above). A test
   freezes the 0.16.0 list, so a new server key without an entry fails the build.
2. Candidates: entries newer than the file's marker, for this platform, not set in the file, and
   whose name does not already appear in a comment (`# name:`; a test keeps these names unique).
3. The text is the template's own block, so there is one source. Every line shows the default (two
   template lines showed the other value until now). A setting that is live in the template gets a
   `#` before its name and the sentence on how to change it and which versions refuse it.
4. It goes directly under its group's line, at the file's own indentation. A group that is missing
   or written on one line takes nothing; the console names the setting.
5. The marker goes above the first setting: `# Keep this line. Updates add new settings to this file
   as comments; those up to 0.26 are listed already, so any you delete stay deleted.` The templates
   carry it. Nothing to add means no write, also when the marker is old or missing.
6. Checked before writing: the result sets exactly the same paths and values, and each added line
   loads and sets its name with its `#` deleted, alone and with all the others.
7. Written like a save: forced temporary, hash re-check, atomic replace. Owner, group and permissions
   (on Windows the owner and access list) are compared, set where they differ and read back. A link,
   a read-only file, a file without its owner's write permission (root could still write it) or one
   whose access cannot be kept is left alone. No backup: no line of the operator's is touched.
8. Console, INFO. Added: `Added 2 new settings to lss-server-config.yaml as comments: <names>. Nothing
   changes until you edit one.` Left alone, once per run: `lss-server-config.yaml does not mention 2
   new settings: <names>. Not added, because <reason>. They keep their defaults; to stop this
   message, add this line to the file: <marker>`. A setting that is skipped while others are added is
   named in that start only, because the marker moves on.

The client is left out: every client setting is in the in-game menu, and new client keys live in the
experimental file, so the main client file has had no new key since 0.18. Reload still only reads.

## 5. Lines, wire, settings

`common` is the same on every line: a plain sync. No wire change, no new setting, no default change.

## 6. Tests

`NewSettingsListingTest`: every older shape of the template on both platforms and brands gets exactly
the missing settings, in place, with the operator's lines unchanged byte for byte; each line works
when uncommented; defaults shown; second start silent; deleted line, deleted, old, newer and garbled
marker; trimmed, one-line, CRLF, mixed, unterminated, BOM and indented files; a rewrite by the
settings tool; permissions kept; failed write, edit during startup, read-only file, link, broken
file; only a server start writes.

## 7. Checked on real files (2026-12-31)

- The Modrinth test server's file (created by 0.18.0) and the 0.16.0 templates, on Linux and on
  Windows (NTFS, Java 21): five settings added, values equal, second start silent, both systems write
  the same bytes; a Windows file with its own access list and CRLF kept both.
- The resulting files load on 0.16.0, 0.18.0, 0.20.0, 0.21.0, 0.24.0 and 0.25.0. With `map_markers`
  uncommented those versions refuse the file, as the line says.
- To do on the gated jars: a Fabric and a Paper server start on an old file.

## 8. Release, notes and reply

It joins 0.26.1 although the beta is out: VoX asked for it, and 0.26.0's main feature cannot be found
on an existing server without it. Cost: a second beta and a new 72 h soak. If it is not gated by
2027-01-04, 0.26.1 ships from the first beta and this becomes 0.26.2.

Release note: `- **New settings show up in your server config** — After an update, settings your
config file doesn't have yet are added to it as comments, with an explanation and their default.
Nothing changes until you edit one.`

## 9. Review fold (plan, two reviewers)

| # | Finding | Disposition |
| --- | --- | --- |
| A1 | Blocker: a missing group added as a comment needs two edits, and either one alone gives a file that does not load | Folded: a missing group takes nothing and is named in the console |
| A2 | Major: "keeps permissions" is undefined on Windows, and this is the first time a server file is replaced | Folded: §4.7, checked on Windows |
| A3 | Files that cannot be written repeat the message at every start | Folded: once per run, with how to stop it |
| A4 | Equal configured values prove too little | Folded: the set paths are compared too, and a test compares the operator's lines |
| A5 | Root ignores a read-only file | Folded: the owner's write permission counts |
| A6 | The settings tool's `migrate` would write | Folded: opt-in from `YamlServerConfig` |
| A7, B2 | "YAML was left unchanged." contradicts the new line | Folded: "Your values in the file were left unchanged." |
| B1 | Major: the lines show two non-default values, so uncommenting means three different things | Folded: every line shows the default, in the templates too |
| B2 | Major: a tidy operator deletes the marker; operator texts missing from the plan | Folded: "Keep this line.", texts in §4 |
| B3 | Major: cost and exit not stated | Folded: §8 |
| B4 | Cut the missing-group append | Folded (A1) |
| B5 | Fold the three key registries into one table | Not now: a refactor without effect on operators |
| B6 | Limit the comment check to the group | Kept file-wide, with a test that keeps the names unique |
