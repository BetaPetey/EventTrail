package io.github.betapetey.eventtrail.commands;

/** Lines that more than one command shows. */
final class CommandTexts {
    /** For somebody who turns a page before there are results; says nothing about a search that failed. */
    static final String NO_PAGES = "There are no result pages. They come with a lookup or an inspection.";

    /** For the console, RCON and command blocks. */
    static final String PLAYERS_ONLY = "Only a player in the game can use this command.";

    private CommandTexts() {
    }
}
