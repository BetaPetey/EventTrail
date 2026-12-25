# EventTrail

EventTrail is a server-side audit, logging and investigation mod for Minecraft servers. It records player and world
activity, keeps the history in a database, and gives staff inspect and lookup tools.

EventTrail is for dedicated servers only. It does nothing in single-player or on a LAN world: there it stays off and
writes one line to the log saying so.

EventTrail records and investigates history. It does not roll back or restore the world; use normal server and world
backups for that.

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

## Target

- Minecraft 1.21.1
- NeoForge 21.1.221 or newer within 21.1.x (the declared range; tested so far on 21.1.221, 21.1.247 and 21.1.248)
- Java 21
- Mod ID `eventtrail`

EventTrail runs on a dedicated server only; players do not install it. In single-player, on a LAN world or in a game
client it stays off and does nothing. Other Minecraft versions and loaders are future work.

## Installation

1. Stop the server and back up the world (and your database, if EventTrail will use MySQL or PostgreSQL).
2. Put the EventTrail jar in the dedicated server's `mods` folder. Use only the main jar, named
   `EventTrail-neoforge-1.21.1-<version>.jar`, for example `EventTrail-neoforge-1.21.1-1.0.0-alpha.jar`; do not
   install development helper or test jars. EventTrail works only
   on a dedicated server: in a game's own `mods` folder, for single-player or LAN, it stays off.
3. Start the server once. EventTrail creates its configuration file, `config/eventtrail-server.properties`, and, with
   the default SQLite database, `world/eventtrail/eventtrail.db`. The log shows which permission source EventTrail
   uses.
4. To keep SQLite, nothing else is needed, as long as the world folder is on a disk that EventTrail can use (see
   [SQLite](#sqlite)). To use MySQL or PostgreSQL instead, stop the server, follow [Database setup](#database-setup),
   and start it again.
5. Review the permissions below before you give staff access, then run `/eventtrail status` to check that
   EventTrail is recording.

To update, stop the server, back up as in step 1, replace the old jar with the new one (never keep both), and start
the server. To remove EventTrail, stop the server and delete the jar; its data stays in the database until you delete
it yourself.

## What it records

- block breaks and placements, with the block state and available block-entity data;
- items players put into and take out of containers;
- container opens and closes, when the server can prove the exact menu and target;
- entity kills and player deaths;
- item drops and pickups;
- arrows and fireworks used in a bow or crossbow; and
- explosions.

Container recording covers vanilla containers and some storage mods. It records only transfers it can attribute to a
player; automation is not attributed to a player. Support for other mods is version-specific and is still being
tested; it is not a claim of compatibility with every storage mod.

A command is not recorded as a player's action. Blocks and items a command changes (for example with `/setblock`,
`/fill`, `/clear` or `/give`) are not recorded, and a kill made by a command's damage is not credited to a player. In
particular:

- An explosion a command sets off names no player, even when the command sets it off as a player; it is recorded like
  an explosion no player caused. TNT a player places or lights stays that player's action.
- A player killed with `/kill` (typed, or run from a command block or a function) gets no death record. Other deaths
  are still recorded, including a death from `/damage` (a player named with `by` is not credited with the kill)
  and a death that happens later from something a command set off, such as a summoned creeper's blast or `/tp` into
  lava.
- What `/give` cannot fit into the inventory is dropped at the player's feet for that player alone, and picking it up is
  not recorded, not even after a restart. If it merges on the ground with items that did not come from a command,
  picking up the pile is recorded as a whole, the command's part included.

Some things that follow a command are still recorded as a player's action. When a command closes a player's open
screen, or kills the player while a screen is open, the items that fall out of that screen are recorded as that
player's drops. Picking up a summoned item, or loot spilled on the ground, is recorded as the player's pickup.

## Commands

```text
/eventtrail inspect
/eventtrail lookup ...
/eventtrail page <num>
/eventtrail status
/eventtrail maintenance status
/eventtrail purge [days]                 (server console or RCON only)
/eventtrail purge confirm <days>         (server console or RCON only)
/eventtrail purge shrink                 (server console or RCON only)
/eventtrail purge shrink confirm         (server console or RCON only)
/eventtrail purge shrink confirm-space   (server console or RCON only)
```

`/et` is a convenience alias for the same commands when no other mod has registered it. There is no rollback, undo,
player-search or teleport command.

- `/eventtrail inspect` turns inspect mode on or off. While it is on, right-click a block to see its history. Crouch
  and right-click a block face to inspect the air position next to it. `/eventtrail page <num>` shows more pages.
- `/eventtrail status` is read-only. It reports whether EventTrail is recording, the storage state and the audit
  write backlog, without showing connection secrets.
- `/eventtrail maintenance status` is read-only and reports retention and database clean-up progress.

### Purge and shrink

These commands delete data, so they run only from the server console or RCON. They do not appear in any player's
command list, tab completion or `/help`, whatever a permission mod such as LuckPerms or FTB Ranks grants, and no
player can run them, at any operator level. A player who types one gets the same error as for a subcommand that does
not exist. Command blocks, signs, datapack functions and fake players cannot run them either, and neither can a
console or RCON command run as an entity with `/execute as`, or any `/execute ... run` command. There is no
permission node for them. Refused tries are noted in the server log: the first refused try from each source each
minute is logged with who made it; later ones are counted in that source's next line. Past 64 sources, the rest are
counted together in one line a minute. A try through `/execute ... run` or a datapack function fails when Minecraft
reads the command and is not noted. The console's own `help` and tab completion do not list them either; type them as
shown below.

Every step asks for a confirm, typed within 60 seconds where the step was asked: a purge or shrink asked at the
console is confirmed at the console, one asked over RCON is confirmed over RCON, from any RCON connection (all RCON
connections share one confirm). A confirm is void after a restart.
For example, at the console (no leading `/` is needed there):

```text
eventtrail purge 30
eventtrail purge confirm 30
```

Over RCON only the immediate reply to each command comes back. The shrink's measurement and the message when a purge
or shrink ends arrive later and usually do not reach the RCON client (the end of each purge and shrink is in the server log),
so run a shrink from the server console to see its measurement before you confirm.

- `/eventtrail purge` deletes every record on this server older than `retention.days`; `/eventtrail purge <days>`
  uses that number of days instead (1 to 36500). It shows what it will delete and waits for
  `/eventtrail purge confirm <days>`, with the same number of days. A confirm that names other days, or none, deletes
  nothing. Deleted records cannot be restored. The purge runs in small steps in the background, gently while players
  are online, and tells you when it ends. If the server stops first, run it again later. When `retention.days` is 0
  (keep forever), give a day count.
- A purge deletes records only. The names EventTrail keeps once (players and their names, worlds, block states, and
  the item, block and entity names that lookups search) stay in the database after a purge. This version does not
  remove them.
- Deleting records does not make a MySQL or PostgreSQL database smaller by itself. With SQLite, EventTrail gives back
  part of the free space on its own after a large clean-up, in small steps while nobody is online (not on Linux with an
  ARM processor). `/eventtrail purge shrink` gives back all of it (SQLite `VACUUM`, MySQL `OPTIMIZE TABLE`, PostgreSQL
  `VACUUM FULL`). It shows the size now and what the shrink needs, then waits for `/eventtrail purge shrink confirm`. On
  SQLite it refuses to start without enough free disk space next to the database file and enough free memory. For MySQL
  and PostgreSQL, EventTrail cannot see the database server's disk, so it tells you how much free space the database
  server needs and waits for `/eventtrail purge shrink confirm-space` after you have checked it. The shrink also refuses
  to start while the disk spool is off.
- While a shrink runs, new records wait in EventTrail's disk spool and are written afterwards. On SQLite and PostgreSQL,
  a lookup may have to wait. After about 30 seconds (with the default settings), the lookup gives up without results,
  usually with the message that the search did not finish; search again when the shrink is done. PostgreSQL locks the
  table for the whole shrink, and MySQL locks it briefly at the start and the end. When several servers share one MySQL
  or PostgreSQL database, the shrink affects them all. Run it when the server is quiet, and back up first.
- Purge and shrink write no EventTrail records of their own; each one writes lines to the server log naming who ran
  it.

### Lookup

A lookup starts with a scope and then a time window; both are required, in that order:

- `radius:<blocks>` searches around where you stand when you run the command, up to `lookup.maxRadiusBlocks`;
- `world:<dimension>` searches one dimension (needs the world lookup permission);
- `global` searches all dimensions (needs the global lookup permission);
- `time:<duration>` is a whole number followed by `s`, `m`, `h`, `d` or `w`.

Optional filters, in any order: `player:`, `action:`, `block:`, `item:`, `entity:`, `mod:` and `per-page:` (1 to
50; the default is 5). Each option may be given once. Values in one comma list are ORed; different filters are
ANDed.

The actions are `break`, `place`, `container_open`, `container_closed`, `container_deposit`,
`container_withdrawal`, `kill`, `death`, `drop`, `pickup`, `use` and `explosion`. Leaving out `action:` matches every
action. A `use` row is written when a player's bow or crossbow takes an arrow or a firework: at the shot for a bow,
at loading for a crossbow. When nothing was taken, as in creative or with Infinity, it reads
"used Arrow (none taken)".

Deposits and withdrawals are shown as **added** and **took** rows, for example "added 7× Diamond to Chest" and "took 7× Diamond from Chest".

`block:` finds only blocks: broken, placed, blown up, and containers that were opened or closed. A name in quotes also
finds what was taken from or added to a container with that name; an ID doesn't. `item:` finds everything with that ID:
what was taken, added, dropped, picked up or used, the weapon of a kill or death, and the item as a block: broken,
placed, blown up, opened or closed. It works when the block has another ID, too: `item:minecraft:redstone` also finds
placed redstone. `entity:` matches the victim, the killer or the "via" entity of kill and death rows. Each takes one
value or a comma list:

- an ID without quotes is exact: `minecraft:oak_log` is that ID only (with `item:`, also the block it places), and
  `oak_log` is that ID in any mod, so it never finds `minecraft:stripped_oak_log`;
- a name in `"..."` or `'...'` is the whole name, ignoring case: the thing's normal name or the name it was logged with,
  custom names included, so `item:"Diamond"` also finds dirt renamed "Diamond"; with `item:`, on deposit, withdrawal,
  kill and death rows and for blocks, a quoted name matches the normal name only, not a custom name; for a renamed
  container use `block:` with the name in quotes;
- `*` is the only wildcard, in IDs and names: `block:*_log`, `item:"diamond*"`. If a value stands for too many blocks or
  names, EventTrail asks you to narrow it.

`mod:` takes mod IDs (as the mod names itself, with `minecraft` for the game; capitals don't matter) and finds
everything from that mod, also its containers when somebody opened or closed them. An item that was taken or added is
found by the item's own mod, not by the container's. Entries of a removed mod still match. Tab lists the installed mod
IDs. Behind `block:`, `item:` and `entity:`, the chat suggests IDs while you type: `item:crusher` also suggests
`mekanism:crusher`. `name:` was removed; use `block:`, `item:` or `entity:` with the name in quotes.

```text
/eventtrail lookup radius:50 time:2h
/eventtrail lookup world:minecraft:overworld time:1d player:Steve
/eventtrail lookup global time:30m action:break per-page:50
/eventtrail lookup radius:25 time:4h block:minecraft:oak_log,birch_log
/eventtrail lookup radius:50 time:1d action:break,place block:"Oak Iron Chest"
/eventtrail lookup global time:1h item:"Diamond Sword" mod:minecraft
/eventtrail lookup global time:1h action:container_deposit,container_withdrawal
```

Coordinates in lookup and inspect results can be clicked to teleport, for players with `command.eventtrail.teleport`;
other players see no link. The teleport tries the exact spot first, then the top of the block there, then the nearest
safe spot within 8 blocks, and says so if it took a nearby spot. The link is short-lived and bound to the player who
received it.

## Permissions

```text
command.eventtrail.inspect
command.eventtrail.lookup
command.eventtrail.page
command.eventtrail.status
command.eventtrail.lookup.world
command.eventtrail.lookup.global
command.eventtrail.lookup.extended
command.eventtrail.teleport
```

`command.eventtrail` only makes the command root visible; it grants nothing else. `command.eventtrail.status` also
covers `/eventtrail maintenance status`. `command.eventtrail.lookup.extended` matters only when
`lookup.maxDaysWithoutExtendedPermission` is set above 0: it then allows longer time windows, and grants nothing
else. `/eventtrail purge` has no permission: it runs only from the server console or RCON (see
[Purge and shrink](#purge-and-shrink)), and an existing grant of `command.eventtrail.purge` does nothing.

EventTrail uses one permission source for players, chosen at server start. By default (`permissions.source=auto`)
it uses the first that applies:

1. LuckPerms, when it is installed. An unset node is denied, and operator status does not bypass it.
2. Another NeoForge permission handler, when LuckPerms is not installed and NeoForge's active handler is not its
   default one (`neoforge:default_handler`). That handler decides through NeoForge's permission API.
3. FTB Ranks, when neither of the above applies and FTB Ranks is installed. Only a value set on exactly the node
   being checked counts; other nodes fall back to the operator check.
4. The operator check: by default, operators need level 3; other players are not allowed.

The operator check looks at the player's operator level, the level they have in the server's `ops.json`. `/op`
gives the level set by `op-permission-level` in `server.properties`, which is 4 unless changed. By default a player
needs level 3 for every EventTrail permission. A command run as a player by someone or something else, such as
`/execute as` or a command on a sign, also needs that level from whoever or whatever ran it, so it never gains the
player's level. Datapack functions cannot run EventTrail commands, at any level; run them from the console or RCON
instead. The setting `permissions.operatorLevel` (default 3) changes the level for every permission. It is a whole
number from 1 to 4; any other value stops the server from starting, with a message naming the setting, and a level
below 3 is accepted with a warning in the server log at start. The setting `permissions.purgeOperatorLevel` was
removed: purge runs only from the server console or RCON. A file that still has it starts normally, keeps the line
unused under "Other / Unrecognized Settings" and logs a warning at each start until you delete it. The same level
applies when FTB Ranks has no value for a permission, and when another permission handler leaves a permission unset.
A value set in LuckPerms or FTB Ranks decides exactly as before. With LuckPerms, operator levels play no part.

`permissions.source` can also be `luckperms`, `neoforge`, `ftbranks` or `operator` to use only that source. If the
chosen source is not installed, or the value is not known, EventTrail uses the operator check and logs a warning; it
never falls back to another permission mod on its own. A change applies after a restart.

The server console and RCON are always allowed. Command blocks, functions, fake players and other non-player sources are
denied. At start-up EventTrail logs one line naming the permission source and what chose it. With LuckPerms it begins
with `EventTrail permissions: LuckPerms`.

FTB Ranks also gates commands by itself, under names built from the command path (such as `command.eventtrail` and
`command.eventtrail.lookup`). A value an FTB Ranks rank sets on such a name, or on a parent name, allows or denies
that command for that player whatever EventTrail's source says. To keep LuckPerms in charge on a server with both,
leave every `command.eventtrail` name, and broad entries such as `command` or `command.*`, out of the FTB Ranks rank
files. No rank value shows or runs purge or shrink for a player: they are not part of any player's commands and run
only from the server console or RCON.

## Database setup

EventTrail can store its records in:

- SQLite, the default, with no database server to set up;
- MySQL Server 8.4 or newer; or
- PostgreSQL (tested with PostgreSQL 17).

MariaDB is not supported. The database drivers and connection pool are inside the EventTrail jar. EventTrail creates
its own tables in the database you give it; you only create the empty database and a user for it.

All database settings are in `config/eventtrail-server.properties`. Stop the server before you edit it (see
[Configuration](#configuration)). `database.backend` chooses the database: `sqlite`, `mysql` or `postgresql`. If a
chosen MySQL or PostgreSQL database cannot start, EventTrail does not switch to SQLite on its own; `/eventtrail status`
and the server log say why. Changing `database.backend` does not copy old records to the new database.

Restart the server after restoring or replacing its database (for example from a backup). While it runs, EventTrail
remembers some of the numbers its tables use, and it reads them again from the database only when it starts or
reconnects. Always restore the whole backup, never single tables. Otherwise, entries can name the wrong player, and new
ones can be lost. If several servers share the database, read [Moving a shared database](#moving-a-shared-database)
first.

A database made by an earlier EventTrail build must be recreated: this build stores records in a new format and does
not convert old ones. At start EventTrail refuses such a database, says why in the server log and stays off. Stop the
server, keep the old database as a backup, and start EventTrail with a new, empty database (for SQLite, move the
`world/eventtrail` folder away; for MySQL or PostgreSQL, create a new empty database as below).

Until the full release, a database made with an alpha version may have to be reset. You then start EventTrail with a
new, empty one, and the old entries aren't copied over.

A name longer than its database column (a dimension id over 512 characters, for example) is still recorded, as long as
the whole entry stays within EventTrail's limit for one entry (256 KiB; a larger entry is refused as before): it is
stored shortened, ending in `--eventtrail-shortened-` and a short code made from the whole name, and the server log
shows a warning for it. EventTrail remembers the last 256 names it warned about and warns about each of those only
once; an older one is warned about again when it comes back.

### SQLite

Nothing to set up. The database is `world/eventtrail/eventtrail.db` under the server folder (it follows the world
folder's name). Keep it on a local disk, used by EventTrail only. Do not delete its `-wal`, `-shm` or `-journal` files
or the `eventtrail.db.eventtrail.lock` file. To back it up, stop the server and copy the whole `world/eventtrail`
folder.

The world folder has to be on a disk that EventTrail can use: on Windows a drive in the computer itself, formatted with
NTFS; on Linux with a 64-bit Intel, AMD or ARM processor ext4, XFS, Btrfs or ZFS, with a UTF-8 language setting such as
`LC_ALL=C.UTF-8`. In Docker, use a volume or, with Docker on Linux, a folder of the host that's on such a disk. On Linux
older than 5.8, use MySQL or PostgreSQL. SQLite on an ARM processor is new and had not been tried on a real machine when
this was written: after the first start, break a block and check that a lookup finds it. Where SQLite can't be used,
EventTrail starts without recording and says `AUDIT LOGGING DISABLED` in the server log. MySQL and PostgreSQL work on
such a server, too, but the disk spool may stay off there: if the database can't be reached for longer, entries are
lost.

`database.sqlite.synchronous` is `FULL` by default. `NORMAL` is faster but can lose the newest records after a power
cut or operating system crash. No other value is accepted.

### MySQL

1. On the MySQL server, create an empty database and a user with all privileges on it, for example:

   ```sql
   CREATE DATABASE eventtrail;
   CREATE USER 'eventtrail'@'%' IDENTIFIED BY 'choose-a-password';
   GRANT ALL PRIVILEGES ON eventtrail.* TO 'eventtrail'@'%';
   ```

   Replace `%` with the Minecraft server's address if you want to allow only that machine.
2. Stop the Minecraft server and set these lines in `config/eventtrail-server.properties`:

   ```properties
   database.backend=mysql
   database.serverId=survival
   database.mysql.host=127.0.0.1
   database.mysql.port=3306
   database.mysql.database=eventtrail
   database.mysql.username=eventtrail
   database.mysql.password=choose-a-password
   database.mysql.ssl=false
   ```

3. Start the server and run `/eventtrail status`.

### PostgreSQL

1. On the PostgreSQL server, create a user and an empty database it owns, for example:

   ```sql
   CREATE ROLE eventtrail LOGIN PASSWORD 'choose-a-password';
   CREATE DATABASE eventtrail OWNER eventtrail;
   ```

   EventTrail uses the user's default schema (normally `public`), so the user must be able to create tables there.
   Making the user the database's owner is the simplest way. Allow the Minecraft server's address in the PostgreSQL
   server's `pg_hba.conf` if it runs on another machine.
2. Stop the Minecraft server and set these lines in `config/eventtrail-server.properties`:

   ```properties
   database.backend=postgresql
   database.serverId=survival
   database.postgresql.host=127.0.0.1
   database.postgresql.port=5432
   database.postgresql.database=eventtrail
   database.postgresql.username=eventtrail
   database.postgresql.password=choose-a-password
   database.postgresql.ssl=false
   ```

3. Start the server and run `/eventtrail status`.

### Settings for MySQL and PostgreSQL

- `database.serverId` is required: a short name for this Minecraft server, up to 64 characters, such as `survival`.
  When several Minecraft servers share one database, give each a different `database.serverId`, or their records
  mix. Do not change it later: records saved under the old name are no longer shown.
- Connect EventTrail to PostgreSQL directly, not through a connection pooler such as PgBouncer. Otherwise the same
  entries can be saved twice.
- `host` is a host name, an IPv4 address or an IPv6 address, with no port or slashes; the port goes in `port`.
- The settings file treats a backslash as special: write `\\` for each `\`, in a password and in a path such as
  `sslCaFile`. In a path you can also write `/` instead of `\`.
- TLS: set `database.mysql.ssl=true` or `database.postgresql.ssl=true` to encrypt the connection. Do this whenever the
  database runs on another machine. With TLS on, EventTrail checks the database server's certificate and host name, and
  refuses to connect if they do not match; it does not fall back to an unencrypted connection. There's one exception on
  PostgreSQL: when a request to the database is stopped, for example a search at its time limit, the short message that
  stops it isn't encrypted. It holds no password and no entries. MySQL also needs `database.mysql.sslCaFile`, the
  certificate (PEM file) of the authority that signed the server's certificate. For PostgreSQL, set the same in
  `database.postgresql.sslCaFile` too. Without it, the PostgreSQL driver looks for its own default file
  (`.postgresql/root.crt` in the home folder of the user that runs the server, or `postgresql\root.crt` under
  `%APPDATA%` on Windows), not the system's trusted certificates, and the connection fails if that file is missing or
  does not match. The PostgreSQL server certificate must also list the host name or address you connect to as a subject
  alternative name. A relative path is read from the `config` folder. Set `sslCaFile` only when `ssl=true`. On
  PostgreSQL, EventTrail does not notice in some cases that a certificate has expired: when the CA has expired, or when
  the expired certificate itself is in the file you set as `sslCaFile`. Renew them in time. After the start, run
  `/eventtrail status`: it has to say `TLS: Active; certificate and hostname verified`. If the name of the `ssl` setting
  is misspelled, it counts as not set: TLS stays off, or, with an `sslCaFile`, the server does not start.
- `database.poolSize` (10, from 1 to 50) is the most connections EventTrail opens; `database.connectionTimeoutMs`
  (10000) is how long it waits for a connection; `database.queryTimeoutSeconds` (30) is how long a single database query
  may run. A lookup can need several, so it can take longer than that.

### Moving a shared database

**Stop every server before you move a shared database.** If several servers share one MySQL or PostgreSQL database, stop
all of them before you move or replace it. If one keeps running while the old database can still be reached, it can save
new entries in the new database under the wrong player, block, world or server. For example, Alex breaks a stone, and
the log says "Bea broke Stone". In that time, a lookup on that server can also show another server's entries.

It ends when you restart that server and it can only reach the new database.

If it has already happened:

1. Switch off the old database, or make sure that no server can reach it.
2. Restart every server that uses the shared database.
3. Write down when the move began and when each server was back.

Entries saved in the new database during that time stay wrong; EventTrail can't repair them. Nothing in an entry shows
whether it's one of them, so don't rely on any entry from that time. Entries from before the move and after the restart
aren't affected.

If a server still had entries waiting on its own disk when you moved the database, what happens to them depends on the
new one. If it's a full copy of the old database, made while every server that uses it was stopped, they're saved as
usual. If it's a new, empty database, the server puts them aside at the next start. Then they're saved only if the
server reaches the old database again, and they're deleted once they're older than `retention.days`.

Make the copy only after you've stopped every server that uses the database. A copy made while one of them still runs
can miss entries.

SQLite isn't affected.

### Disk spool

Accepted entries wait briefly in a bounded in-memory queue before they are written. When the database cannot
take them yet, EventTrail keeps them in a disk spool under the world folder (`eventtrail/spool/`) and writes them
later, after a restart too. The spool is on by default (`database.spool.enabled`; its size cap is
`database.spool.maxMegabytes`). Actions are dropped only when the disk spool is full, when the drive it is on has
less than 512 MiB free, or when they arrive faster than the disk can take them for long enough to fill the memory set
aside for them. Each case has its own WARN. On a server with little memory, the memory set aside is lowered at
startup with a WARN; the disk spool keeps its configured size. Entries that had reached neither the spool nor the
database when the server stops abruptly can be lost.

### When recording stops

The console message `AUDIT LOGGING DISABLED - [CODE]` means EventTrail is not recording new events, and events missed
meanwhile are not filled in later. Run `/eventtrail status` for the reason and the safe next step. Keep the code and the
whole database, files included, before you change anything; do not create an empty database in its place or switch
backends to get past it, unless the server log tells you to start EventTrail with a new, empty database (see
[Database setup](#database-setup)), or the code is `SQLITE_VERIFICATION_UNAVAILABLE` and SQLite can't be used on this
server (see [SQLite](#sqlite)). After you've fixed the cause, restart the Minecraft server. EventTrail doesn't start
recording again by itself. Recording is back when `/eventtrail status` says `Recording: Available for new events`, or
`DEGRADED / BUFFERING` while entries wait for a slow database.

Players who hold `command.eventtrail.status` also get this alert in game. Under the operator check that means
operators of level 3 or higher (`permissions.operatorLevel`): operators below that level no longer get the in-game
`AUDIT LOGGING DISABLED` alert, but the server log still has it.

## Configuration

The server's settings are in `config/eventtrail-server.properties`, created on first start. It is a plain text file
of `name=value` lines; lines starting with `#` are comments. EventTrail reads it only when the server starts, so stop
the server, edit the file, then start the server again. At start EventTrail rewrites the file in its own order with
its own explanations. Your own comments and your valid values are kept, but a bad number is not: for most number
settings, a value outside the allowed range is moved to the nearest allowed value, and a value that is not a whole
number is replaced by the default (for `retention.days` it stops the server instead; see below). The new value is
written back into the file, with no warning. For example, `retention.days=-1` becomes `0`, which keeps everything
forever. A `true`/`false` setting with another value uses the default and logs a warning.

Some wrong settings stop the whole server from starting, not only EventTrail; the error in the server log says
what is wrong:

- a settings file that cannot be read or written back, that is a link, that is larger than 1 MiB, or that holds a broken
  `\u` escape;
- an unknown `database.backend` or `database.sqlite.synchronous` value;
- a `retention.days` value that is not a whole number EventTrail can read (for example `365d`, `1 year` or
  `99999999999`); the error names the bad value, and your file is left unchanged;
- a bad `lookup.maxDaysWithoutExtendedPermission` or `permissions.operatorLevel` (see [Permissions](#permissions));
- the same setting written twice with values that mean different things, for `retention.days`, `inspect.pageSize`,
  `lookup.maxRadiusBlocks`, a `recording.*.enabled` switch, `permissions.source` or `permissions.operatorLevel` (for
  other settings the last line wins);
- with MySQL or PostgreSQL chosen: a blank or too long `database.serverId`; an `ssl` value other than `true` or
  `false`; an `sslCaFile` set while `ssl=false`; a certificate file that cannot be read; and, for MySQL,
  `ssl=true` with no `database.mysql.sslCaFile`.

Check the server log after you change settings.

Main settings:

- `retention.days` (90; 0 turns off clean-up of old entries). Old entries are deleted automatically in the background,
  quickly when no players are online and gently when they are; deleting them does not make a MySQL or PostgreSQL
  database smaller, and with SQLite EventTrail gives back only part of the free space on its own (see
  [Purge and shrink](#purge-and-shrink)). Clean-up goes by the server's clock. If the clock is some days ahead when the
  server starts, records are deleted that many days too early, without a warning. The clock looks wrong to EventTrail
  when it is ahead by about `retention.days` or more at the start, or jumps ahead by more than a day while the server
  runs. If the server clock looks wrong, automatic clean-up pauses until a `/eventtrail purge` run from the server
  console or RCON finishes, even one that deletes nothing, or the server restarts, so fix the server clock before any
  purge or restart; waiting entries put aside in `eventtrail/spool/` (for another database or `database.serverId`, or
  because their file was damaged) are deleted at a start once they are older than `retention.days`. If EventTrail cannot
  read how old such a set is, it keeps the whole set and looks again at every start, so with a lasting read fault the
  set stays for good;
- `lookup.maxRadiusBlocks` (500);
- `lookup.maxDaysWithoutExtendedPermission` (0: no limit);
- `inspect.pageSize` (5);
- `permissions.source` (not written by default; `auto` when absent);
- `permissions.operatorLevel` (3), the operator level the operator check needs (1 to 4);
- `database.backend` (`sqlite`, `mysql` or `postgresql`), `database.serverId`, and each backend's connection and
  TLS settings (see [Database setup](#database-setup)); and
- the `recording.*.enabled` switches, all on by default, which turn off single kinds of entry:
  `recording.blocks.multiPlace.enabled`, `recording.blocks.explosions.enabled`,
  `recording.containers.access.enabled`, `recording.containers.deposits.enabled`,
  `recording.containers.withdrawals.enabled`, `recording.entities.kills.enabled`,
  `recording.players.deaths.enabled`, `recording.items.drops.enabled`, `recording.items.pickups.enabled`
  and `recording.items.uses.enabled`.

Keep database passwords only in the server's own configuration file, and do not post that file in a bug report
without removing them.

## Building from source

You need a Java 21 JDK, installed before you start. The Gradle wrapper in this repository downloads Gradle itself.

Windows:

```text
gradlew.bat build
```

Linux and macOS:

```text
./gradlew build
```

The first build downloads Gradle, NeoForge and the Minecraft development files, so it needs internet access and takes several minutes. The mod jar is written to `neoforge/build/libs/` as `EventTrail-neoforge-1.21.1-<mod version>.jar` (for 1.0.0-alpha, `EventTrail-neoforge-1.21.1-1.0.0-alpha.jar`), and that folder holds only this jar.

## Running a development server

Run `gradlew.bat runServer` (Windows) or `./gradlew runServer` (Linux and macOS). The server runs in `run/server/`. On the first run, accept the Minecraft EULA by setting `eula=true` in `run/server/eula.txt`, then run the task again. Its world name, port, and other server settings belong to the ignored local `run/server/server.properties`. EventTrail is loaded from the Gradle project, so do not also copy a built jar into `run/server/mods/`. For LuckPerms testing, place a NeoForge 1.21.1 LuckPerms jar in `run/server/mods/`.

For IntelliJ IDEA, open the repository as a Gradle project and use the `runServer` task for local debugging.

## Licence

EventTrail is licensed under the [Apache License 2.0](LICENSE). Bundled third-party components keep their own
licences.
