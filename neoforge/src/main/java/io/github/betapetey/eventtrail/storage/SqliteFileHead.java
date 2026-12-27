package io.github.betapetey.eventtrail.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * Tells what a SQLite file is from its first 100 bytes, without SQLite. Merely opening an older log with SQLite can change it.
 *
 * <p>Only call this while no connection of this process to the file is open: on Linux, closing the file here would take
 * away the locks that SQLite holds on it.
 */
final class SqliteFileHead {
    enum Look {
        /** Nothing there yet. */
        NEW,
        /** Ours, and of this layout. */
        OURS,
        /** Ours, but of a later layout. */
        NEWER,
        /** A SQLite file without our mark, as older versions made it. */
        OLDER,
        /** Anything else. */
        NOT_OURS
    }

    private static final int LENGTH = 100;
    private static final int VERSION_AT = 60;
    private static final int APPLICATION_ID_AT = 68;
    private static final byte[] SQLITE = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    private SqliteFileHead() {}

    static Look look(Path file) throws IOException {
        if (Files.isDirectory(file)) {
            return Look.NOT_OURS;
        }
        byte[] head = firstBytes(file);
        if (head.length == 0) {
            // The last entries of a log can stand in the -wal alone, and SQLite would throw it away beside an empty file.
            return size(file.resolveSibling(file.getFileName() + "-wal")) == 0 ? Look.NEW : Look.NOT_OURS;
        }
        if (head.length < LENGTH || !startsLikeSqlite(head)) {
            return Look.NOT_OURS;
        }
        ByteBuffer numbers = ByteBuffer.wrap(head); // highest byte first, as SQLite writes them
        int id = numbers.getInt(APPLICATION_ID_AT);
        int version = numbers.getInt(VERSION_AT);
        if (id == BookTables.SQLITE_APPLICATION_ID) {
            return version == BookTables.LAYOUT ? Look.OURS : version > BookTables.LAYOUT ? Look.NEWER : Look.NOT_OURS;
        }
        return id == 0 && version == 0 ? Look.OLDER : Look.NOT_OURS;
    }

    private static boolean startsLikeSqlite(byte[] head) {
        for (int i = 0; i < SQLITE.length; i++) {
            if (head[i] != SQLITE[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] firstBytes(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes(LENGTH);
        } catch (NoSuchFileException none) {
            return new byte[0];
        }
    }

    private static long size(Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (NoSuchFileException none) {
            return 0;
        }
    }
}
