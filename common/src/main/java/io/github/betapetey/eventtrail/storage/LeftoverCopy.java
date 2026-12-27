package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/**
 * A copy of a SQLite file that a crash left with a -wal or a journal beside it, in the system's folder for temporary files.
 *
 * <p>SQLite works both off as soon as somebody opens the file or closes it again. So EventTrail looks at a copy first: a file that
 * it doesn't use after that is still exactly as the crash left it. Without a -wal or a journal, reading changes nothing.
 */
final class LeftoverCopy implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    /** All parts together. A bigger copy would hold up the start and fill the disk. */
    static final long AT_MOST_BYTES = 512L * 1024L * 1024L;
    private static final String NAME = "look.db";
    private static final List<String> PARTS = List.of("", "-wal", "-journal");
    /** The last folder made, for the tests. */
    static volatile Path lastFolder;

    private final Path folder;

    private LeftoverCopy(Path folder) {
        this.folder = folder;
    }

    /** Null if nothing was left beside the file, or if there can't be a copy; the server log says so then. */
    static LeftoverCopy of(Path file) {
        return of(file, AT_MOST_BYTES);
    }

    static LeftoverCopy of(Path file, long atMostBytes) {
        long all = 0;
        long left = 0;
        try {
            for (String part : PARTS) {
                long size = size(beside(file, part));
                all += size;
                if (!part.isEmpty()) left += size;
            }
        } catch (IOException | RuntimeException unreadable) {
            return none(file, EventTrailDiagnostics.safeFailureSummary(unreadable));
        }
        if (left == 0) return null;
        if (all > atMostBytes) return none(file, "it has " + all / (1024 * 1024) + " MB, and a copy may have " + atMostBytes / (1024 * 1024));
        LeftoverCopy copy = null;
        try {
            copy = new LeftoverCopy(Files.createTempDirectory("eventtrail-look-"));
            lastFolder = copy.folder;
            for (String part : PARTS) {
                if (size(beside(file, part)) > 0) Files.copy(beside(file, part), beside(copy.file(), part), LinkOption.NOFOLLOW_LINKS);
            }
            return copy;
        } catch (IOException | RuntimeException failure) {
            if (copy != null) copy.close();
            return none(file, EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    /** How much {@link #of(Path)} would copy: 0 if nothing was left beside the file, or if nobody can tell. */
    static long bytesToCopy(Path file) {
        try {
            long left = size(beside(file, "-wal")) + size(beside(file, "-journal"));
            return left == 0 ? 0 : left + size(file);
        } catch (IOException | RuntimeException unreadable) {
            return 0;
        }
    }

    /** Whether a crash left something beside the file; also true if nobody can tell. */
    static boolean leftBeside(Path file) {
        try {
            return size(beside(file, "-wal")) + size(beside(file, "-journal")) > 0;
        } catch (IOException | RuntimeException unreadable) {
            return true;
        }
    }

    private static LeftoverCopy none(Path file, String why) {
        LOGGER.warn("EventTrail can't look at a copy of {} first ({}). The last run left a -wal or a journal beside it. SQLite puts what's in there"
                + " into the file before EventTrail checks it.", file.getFileName(), why);
        return null;
    }

    private static Path beside(Path file, String part) {
        return file.resolveSibling(file.getFileName() + part);
    }

    private static long size(Path path) throws IOException {
        try {
            BasicFileAttributes there = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return there.isRegularFile() ? there.size() : 0;
        } catch (NoSuchFileException none) {
            return 0;
        }
    }

    Path file() {
        return folder.resolve(NAME);
    }

    /** Only what this class and SQLite made there; whoever opened the copy has closed it before. */
    @Override
    public void close() {
        try {
            for (String part : List.of("", "-wal", "-journal", "-shm")) Files.deleteIfExists(beside(file(), part));
            Files.deleteIfExists(folder);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("EventTrail couldn't remove its temporary folder {} ({}).", folder, EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }
}
