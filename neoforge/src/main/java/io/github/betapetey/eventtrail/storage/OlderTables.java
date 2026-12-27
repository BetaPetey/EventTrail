package io.github.betapetey.eventtrail.storage;

import java.util.Set;

/**
 * The tables of the versions before this layout, on MySQL and PostgreSQL. One of them is enough to refuse a database, so
 * only names that begin with {@code eventtrail_} belong here: another program's table must never look like ours. The
 * marker isn't on the list, because it's still in use.
 */
final class OlderTables {
    static final Set<String> NAMES = Set.of(
            "eventtrail_logs", "eventtrail_servers", "eventtrail_actions", "eventtrail_players", "eventtrail_worlds",
            "eventtrail_blocks", "eventtrail_thing_names", "eventtrail_thing_keys");

    private OlderTables() {
    }
}
