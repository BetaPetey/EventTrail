package io.github.betapetey.eventtrail.storage;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which SQLite library runs. NeoForge loads one for all mods: the one that EventTrail packs, or another mod's that fits. With an
 * older one than its own, EventTrail records and tells the admin.
 */
public final class SqliteLibrary {
    /** The oldest one that EventTrail records with. The range in neoforge/build.gradle begins with it. */
    static final String OLDEST = "3.45.1";
    /** The one that EventTrail packs. */
    static final String PACKED = "3.55.0";
    /** Every older one has known security holes, by sqlite.org/cves.html. */
    static final String HOLES_REPAIRED = "3.54.0";

    private static final Logger LOGGER = LogManager.getLogger("eventtrail");

    private static final Pattern VERSION = Pattern.compile("(\\d{1,4})\\.(\\d{1,4})(?:\\.(\\d{1,4}))?(?:\\D.*)?");

    /** What was told. One process has one library, so this stays. */
    private static volatile String told;

    private SqliteLibrary() {}

    /** Tells it once in the server log if the library in use is older than EventTrail's own. */
    static void inUse(String library) {
        told = tell(library, told, LOGGER::warn);
    }

    /** The same words for /eventtrail status. */
    public static Optional<String> warning() {
        return Optional.ofNullable(told);
    }

    static String tell(String library, String before, Consumer<String> log) {
        String words = words(library).orElse(before);
        if (words != null && !words.equals(before)) log.accept(words);
        return words;
    }

    /** Nothing for a text that isn't a version: the driver says "unknown" if it can't find its own. */
    static Optional<String> words(String library) {
        int[] numbers = numbers(library);
        if (numbers == null || !olderThan(library, PACKED)) return Optional.empty();
        return Optional.of("EventTrail runs on SQLite " + numbers[0] + "." + numbers[1] + "." + numbers[2] + ", which another mod probably brought. It's older than EventTrail's own "
                + PACKED + (olderThan(library, HOLES_REPAIRED) ? " and has known security holes" : "")
                + ". Update or remove that mod.");
    }

    /** Also true for a text that isn't a version. */
    static boolean olderThan(String library, String other) {
        int[] numbers = numbers(library);
        return numbers == null || Arrays.compare(numbers, numbers(other)) < 0;
    }

    /** The first three numbers, or null. A driver's version has a fourth one, which says nothing about the library. */
    private static int[] numbers(String version) {
        Matcher found = VERSION.matcher(version);
        if (!found.matches()) return null;
        return new int[] {Integer.parseInt(found.group(1)), Integer.parseInt(found.group(2)),
                found.group(3) == null ? 0 : Integer.parseInt(found.group(3))};
    }
}
