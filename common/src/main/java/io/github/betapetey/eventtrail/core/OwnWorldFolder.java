package io.github.betapetey.eventtrail.core;

import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gives every world's eventtrail folder an ID that never changes, and keeps {@value #LIST_FILE} in the config folder: the
 * IDs of this server's worlds, one per line, with a note behind each.
 *
 * <p>{@link #mark} only writes these two files, and the start that calls it doesn't depend on it. They're read before a start
 * only while another mod's older SQLite library is in use: {@link #toBecomeKnown}.
 */
public final class OwnWorldFolder {
    static final String ID_FILE = "folder-id.txt";
    static final String LIST_FILE = "eventtrail-folders.txt";
    private static final int MAX_ID_FILE_BYTES = 100;
    private static final int MAX_LIST_BYTES = 1 << 20;
    private static final int MAX_NOTE_LENGTH = 64;
    private static final String LIST_HEADER =
            "# The worlds of this server, one ID per line. Text behind an ID is only a note.";
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    /** A line of the list: the ID comes first; a quote or a byte order mark before it doesn't matter, a # does. */
    private static final Pattern LIST_LINE = Pattern.compile("[^0-9A-Za-z#]*([0-9A-Fa-f]{32})(?![0-9A-Za-z])");

    private OwnWorldFolder() {}

    /**
     * Call it once EventTrail records, never before: only then is the database known to be this version's own. A folder
     * without an ID gets one, first in the list and then in the folder. An ID that isn't in the list yet is added to it.
     * Whatever goes wrong with one of the files is one line for {@code warn}; it never throws.
     *
     * @param folder       the world's eventtrail folder. It's never made here, because the storage makes it when it needs it.
     * @param configFolder the folder of the settings file
     * @param nextStart    how a warning ends if the next start does depend on these files; empty if it doesn't
     */
    public static void mark(Path folder, Path configFolder, Consumer<String> info, Consumer<String> warn,
                            Optional<String> nextStart) {
        String id;
        boolean isNew;
        try {
            BasicFileAttributes attributes = attributes(folder);
            if (attributes == null) return;
            if (!attributes.isDirectory() || attributes.isOther()) throw new IOException("Not a folder.");
            id = readId(folder.resolve(ID_FILE));
            isNew = id == null;
            if (isNew) id = newId();
        } catch (IOException | RuntimeException unusable) {
            warn.accept(trouble("use the file " + ID_FILE + " in this world's eventtrail folder", unusable, nextStart));
            return;
        }

        try {
            Path list = configFolder.resolve(LIST_FILE);
            if (!isListed(list, id)) {
                addToList(list, id, folder);
                if (!isNew) info.accept("EventTrail added this world's folder ID to config/" + LIST_FILE + ".");
            }
        } catch (IOException | RuntimeException unwritable) {
            warn.accept(trouble("add this world's folder ID to config/" + LIST_FILE, unwritable, nextStart));
        }

        if (!isNew) return;
        try {
            writeId(folder.resolve(ID_FILE), id);
        } catch (IOException | RuntimeException unwritable) {
            warn.accept(trouble("write the file " + ID_FILE + " in this world's eventtrail folder", unwritable, nextStart));
        }
    }

    /**
     * Nothing if the folder's ID is in the list. Otherwise what the admin does so that the folder is known, with the line to add
     * as its last word. It only reads.
     */
    public static Optional<String> toBecomeKnown(Path folder, Path configFolder) {
        String id;
        try {
            id = readId(folder.resolve(ID_FILE));
        } catch (IOException | RuntimeException unusable) {
            id = null;
        }
        if (id == null) {
            return Optional.of("stop the server, write this line into config/" + LIST_FILE + " and into the file eventtrail/"
                    + ID_FILE + " in the world folder, and start it again: " + newId());
        }
        try {
            if (isListed(configFolder.resolve(LIST_FILE), id)) return Optional.empty();
        } catch (IOException | RuntimeException unreadable) {
            return Optional.of("let the server read config/" + LIST_FILE + ", make sure that this line is in it, and start the"
                    + " server again: " + id);
        }
        return Optional.of("add this line to config/" + LIST_FILE + " and start the server again: " + id);
    }

    private static String trouble(String what, Exception failure, Optional<String> nextStart) {
        return "EventTrail couldn't " + what + " (" + EventTrailDiagnostics.safeFailureSummary(failure)
                + "). " + nextStart.orElse("Recording isn't affected.");
    }

    /** The folder's ID; null when the file is missing or has no content, as after a crash while it was written. */
    private static String readId(Path file) throws IOException {
        BasicFileAttributes attributes = attributes(file);
        if (attributes == null) return null;
        if (attributes.isRegularFile() && attributes.size() <= MAX_ID_FILE_BYTES) {
            byte[] bytes;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = in.readNBytes(MAX_ID_FILE_BYTES);
            }
            String text = new String(bytes, StandardCharsets.US_ASCII);
            if (text.replace("\0", "").isBlank()) return null;
            String id = text.strip();
            if (ID.matcher(id).matches()) return id;
        }
        throw new IOException("Not an ID file.");
    }

    /** The attributes of the entry itself, never of a link's target; null when there is no such entry. */
    private static BasicFileAttributes attributes(Path path) throws IOException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static void writeId(Path file, String id) throws IOException {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            write(file, id, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
        } else {
            write(file, id, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        }
    }

    private static boolean isListed(Path list, String id) throws IOException {
        // Without its zero bytes, a list saved as UTF-16 reads like any other.
        String text = new String(readList(list), StandardCharsets.ISO_8859_1).replace("\0", "");
        for (String line : text.split("[\\r\\n]")) {
            Matcher matcher = LIST_LINE.matcher(line);
            if (matcher.lookingAt() && matcher.group(1).toLowerCase(Locale.ROOT).equals(id)) return true;
        }
        return false;
    }

    /** The list's bytes; none when there is no list. */
    private static byte[] readList(Path list) throws IOException {
        if (!Files.exists(list)) return new byte[0];
        // Asked first, because reading something like a pipe could wait forever.
        if (!Files.isRegularFile(list) || Files.size(list) > MAX_LIST_BYTES) throw new IOException("Not a list.");
        try (InputStream in = Files.newInputStream(list)) {
            return in.readNBytes(MAX_LIST_BYTES);
        }
    }

    /** Adds one line at the end; the lines already there stay as the admin wrote them. */
    private static void addToList(Path list, String id, Path folder) throws IOException {
        byte[] before = readList(list);
        String line = id + "  # " + note(folder) + ", " + LocalDate.now() + System.lineSeparator();
        if (!Files.exists(list)) {
            write(list, LIST_HEADER + System.lineSeparator() + line,
                    StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
            return;
        }
        boolean lineOpen = before.length > 0 && before[before.length - 1] != '\n';
        write(list, (lineOpen ? System.lineSeparator() : "") + line,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private static void write(Path file, String text, OpenOption... options) throws IOException {
        Files.write(file, text.getBytes(StandardCharsets.US_ASCII), options);
    }

    /** The world's name in plain letters, digits and a few signs; everything else shows as '?', so it stays one note. */
    private static String note(Path folder) {
        Path world = folder.toAbsolutePath().normalize().getParent();
        String name = world == null || world.getFileName() == null ? "world" : world.getFileName().toString();
        String shown = name.replaceAll("[^A-Za-z0-9 ._-]", "?");
        return shown.length() <= MAX_NOTE_LENGTH ? shown : shown.substring(0, MAX_NOTE_LENGTH);
    }

    private static String newId() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
