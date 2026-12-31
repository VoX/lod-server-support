# 0014 A server start may add comment lines to the settings file, never a value

Status: accepted 2026-12-31 (maintainer; VoX asked for #569 in 0.26.1), after a two-reviewer plan
review. Plan: [new settings in existing files](../planning/2026-12-31-new-settings-in-existing-files-plan.md).
Amends "startup never rewrites a settings file" for the server file.

## Decision

When a server starts on a file that loads, settings that updates added since the file was written
are added to it as comments: the template's explanation and the default value, under their group.
A marker line records how far the file was offered settings: each is offered once, and a line the
operator deletes stays deleted.

- Only whole comment lines are added. What the file sets does not change, on any side.
- Only settings newer than 0.16.0 (`SettingsSchema.SERVER_ADDED_IN`). A trimmed file is a choice.
- Only `YamlServerConfig` asks for it. Reload, the settings tool and the client never do.
- A file that is read-only, a link (symbolic, or a second hard link) or whose owner, permissions or
  access list could not be kept is left alone. A setting whose group is missing or written on one
  line is not added. The console names those settings.

## Why

- An update that never shows its settings leaves operators to find them on the web (#538, #569).
- Decision 0009 stays whole: nobody runs a value they did not write, and an older version still
  loads the file, because it sees comments.
- A line that shows the default is safe to uncomment: the value stays what it was.

## Consequences

- A new server key needs its version in `SERVER_ADDED_IN` (with the patch number when a patch adds
  it), a template block that shows its default with the explanation below the commented line, and a
  last name part no other server key has. Tests fail otherwise. A key in a new group is only named
  in the console: prefer an existing group.
- A tool that restores its own copy of the file sees a changed file after a start. A marker with
  `up to 999.0` in that copy means "never offer anything".
- Client settings are not offered: they are in the in-game menu, and new ones live in the
  experimental file.
