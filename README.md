# EventTrail

EventTrail is a server-side audit, logging and investigation mod for Minecraft servers. It records player and world
activity, keeps the history in a database, and gives staff inspect and lookup tools.

EventTrail is for dedicated servers only. It does nothing in single-player or on a LAN world: there it stays off and
writes one line to the log saying so.

EventTrail records and investigates history. It does not roll back or restore the world; use normal server and world
backups for that.

**EventTrail's code is written with AI. I decide what it logs, how it behaves and what gets released.** Separate AI reviews and more than 15,000 automated tests (kept in a private repository) check the code before it goes in, and the big mods were tested block by block on a real server. When EventTrail can't tell who did something, it's built to log nothing instead of guessing. The most important things it still misses or gets wrong are on the [Known Limits](https://github.com/BetaPetey/EventTrail/wiki/Known-Limits) page.

## Alpha: read this first

EventTrail is in alpha. An alpha is an early test version: it works and records real activity, but it is not
finished, it has not yet been through its full security and release audit, and it has bugs nobody has found yet.

- Back up your world, and your MySQL or PostgreSQL database if you use one, before you install or update EventTrail.
- Expect changes. Commands, settings and what gets recorded can change from one alpha to the next. Read the release
  notes before you update.
- Some actions are not recorded yet, and some mods are only partly supported. When EventTrail cannot tell who did
  something, it is built to record nothing rather than guess, but a few known cases can still give a wrong record.
- Do not use an alpha on a server that cannot afford to lose or miss log entries, or as your only record of what
  happened. Keep your normal backups and server logs.

## Reporting bugs

Report bugs here: [open a bug report](https://github.com/BetaPetey/EventTrail/issues/new?template=bug_report.yml).
Please include:

- the EventTrail version (from the jar's file name), and the NeoForge and Minecraft versions;
- the database you use (SQLite, MySQL or PostgreSQL), and the modpack and its version, if any;
- what happened, what you expected, and the steps to make it happen again;
- the relevant part of the server log. Remove passwords, database details and IP addresses before you post it.

To report a security problem, see [SECURITY.md](SECURITY.md). Please do not post it in a public issue.

## More information

Everything else is on the [EventTrail Wiki](https://github.com/BetaPetey/EventTrail/wiki):

- [Installation and First Start](https://github.com/BetaPetey/EventTrail/wiki/Installation-and-First-Start)
- [Commands](https://github.com/BetaPetey/EventTrail/wiki/Commands) and [Permissions](https://github.com/BetaPetey/EventTrail/wiki/Permissions)
- [Storage](https://github.com/BetaPetey/EventTrail/wiki/Storage): SQLite, MySQL and PostgreSQL
- [Configuration](https://github.com/BetaPetey/EventTrail/wiki/Configuration)
- [Supported Mods](https://github.com/BetaPetey/EventTrail/wiki/Supported-Mods) and [Known Limits](https://github.com/BetaPetey/EventTrail/wiki/Known-Limits)
- [Building from Source](https://github.com/BetaPetey/EventTrail/wiki/Building-from-Source)

EventTrail is licensed under the [Apache License 2.0](LICENSE). Bundled third-party components keep their own licenses.
