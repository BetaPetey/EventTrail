package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.core.OwnWorldFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;

/**
 * Asks for the ID of the world's eventtrail folder, only while another mod's SQLite library is in use that's older than
 * EventTrail's own. With its own library, EventTrail looks at nothing here.
 *
 * <p>It asks before SQLite opens the first file, reads names, sizes and the beginning of {@code eventtrail.db}, and changes
 * nothing. It opens the file itself for that, so it's only for a start, when nothing in this process has the log open.
 */
final class OlderLibraryFolder {
    private OlderLibraryFolder() {}

    /** For the log in the folder: the answer if it must stay closed. */
    static Optional<StartResult> log(String library, Path folder, Path configFolder) {
        if (!applies(library)) return Optional.empty();
        Path file = folder.resolve("eventtrail.db");
        boolean something = DiskSpool.holdsBytes(file) || DiskSpool.holdsBytes(folder.resolve("eventtrail.db-journal"))
                || DiskSpool.holdsSomething(folder.resolve(DiskSpool.DIRECTORY));
        if (!something) return Optional.empty();
        Optional<String> todo = OwnWorldFolder.toBecomeKnown(folder, configFolder);
        if (todo.isEmpty()) return Optional.empty();
        // A log that this version refuses anyway, or can't read, gets that answer: a line in the list wouldn't help there.
        Optional<StartResult> looked = isOrdinary(file) ? BookStart.firstLook(file) : Optional.empty();
        return looked.or(() -> Optional.of(StartResult.unsuitable(
                "it doesn't know this eventtrail folder yet, and with another mod's older SQLite library (" + library
                        + ") it only opens files in folders it knows", advice(todo.get()))));
    }

    /** False for a link or something like a pipe: reading it could wait forever, and the lock's step refuses it anyway. */
    private static boolean isOrdinary(Path file) {
        try {
            BasicFileAttributes there = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return !there.isSymbolicLink() && !there.isOther();
        } catch (IOException missingOrUnreadable) {
            return true; // the first look has an answer for both
        }
    }

    /** For the disk spool's folder alone, whatever database has the log: what the log and the status say if it stays closed. */
    static Optional<String> waiting(String library, Path folder, Path configFolder) {
        if (!applies(library) || !DiskSpool.holdsSomething(folder.resolve(DiskSpool.DIRECTORY))) return Optional.empty();
        return OwnWorldFolder.toBecomeKnown(folder, configFolder).map(todo ->
                "The folder 'waiting' isn't being used: EventTrail doesn't know this world's eventtrail folder yet, and with another"
                        + " mod's older SQLite library (" + library + ") it only opens files in folders it knows. EventTrail leaves the"
                        + " folder as it is. Recording goes on without the disk spool. " + advice(todo));
    }

    /** What to tell when the folder can't get its ID or its line in the list. */
    static Optional<String> nextStart(String library, boolean logInSqlite) {
        if (!applies(library)) return Optional.empty();
        return Optional.of("This start records. With another mod's older SQLite library, the next one "
                + (logInSqlite ? "won't" : "runs without the disk spool") + " until that's put right.");
    }

    /** One that's too old to record with is refused for that, so there's nothing to add to a list. */
    private static boolean applies(String library) {
        return SqliteLibrary.words(library).isPresent() && !BookStart.tooOld(library);
    }

    private static String advice(String todo) {
        return "Update or remove the mod that brings the older library. Or, if this world's eventtrail folder belongs to this server, "
                + todo;
    }
}
