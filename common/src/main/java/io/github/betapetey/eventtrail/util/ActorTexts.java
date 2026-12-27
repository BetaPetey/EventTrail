package io.github.betapetey.eventtrail.util;

/**
 * Names and notes for entries that have no ordinary player behind them, each in one place. The notes are stored with
 * the entries, and entries with different notes aren't put together into one line: the same case always has to use the
 * same constant.
 */
public final class ActorTexts {
    /** Behind the name of a machine that acts like a player. Also stands inside round brackets. */
    public static final String MACHINE_MARK = " [machine]";

    /**
     * In place of a name when neither a player nor a thing did it. Admins type it in the player filter, which takes no
     * spaces. The hyphen keeps it apart from player names.
     */
    public static final String UNKNOWN_CAUSE = "Unknown-cause";

    /** In place of a name when the game can't say what blew up. */
    public static final String UNKNOWN_THING = "Something unknown";

    public static final String BLAST_BY_PLAYER_DIRECTLY = "The player exploded this directly.";
    public static final String BLAST_BY_PLAYERS_TNT = "TNT blew up. The player caused it.";
    public static final String BLAST_BY_PLAYERS_SHOT = "A shot blew up. The player caused it.";
    public static final String BLAST_BY_PLAYER = "An explosion. The player caused it.";

    /** The thing's name follows at once. */
    public static final String BLAST_BY_THING = "No player is named. It was blown up by: ";
    public static final String BLAST_BY_UNKNOWN_THING = "No player is named. What blew up isn't known.";
    public static final String BLAST_WITHOUT_SOURCE = "An explosion.";

    /**
     * A player's death where nobody can be named: the world itself was the cause, or a command had a hand in it. Written
     * with the entry and compared when it's checked.
     */
    public static final String DEATH_WITHOUT_KILLER = "No killer is known.";

    private ActorTexts() {
    }
}
