package io.github.betapetey.eventtrail.commands;

import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;

/** A length of time as an admin types it: a whole number and one unit, such as {@code 30m} or {@code 7d}. */
final class TimeWord {
    private TimeWord() {
    }

    /** The length in milliseconds, or empty when the word isn't a time or is too long to count. */
    static OptionalLong toMillis(String word) {
        if (word == null || word.length() < 2) return OptionalLong.empty();
        int unitAt = word.length() - 1;
        long unit = unitMillis(word.charAt(unitAt));
        if (unit == 0L) return OptionalLong.empty();
        // Long.parseLong would also take a sign and the digits of other scripts.
        for (int i = 0; i < unitAt; i++) {
            char digit = word.charAt(i);
            if (digit < '0' || digit > '9') return OptionalLong.empty();
        }
        try {
            long millis = Math.multiplyExact(Long.parseLong(word.substring(0, unitAt)), unit);
            return millis > 0L ? OptionalLong.of(millis) : OptionalLong.empty();
        } catch (NumberFormatException | ArithmeticException tooLong) {
            return OptionalLong.empty();
        }
    }

    private static long unitMillis(char unit) {
        return switch (unit) {
            case 's', 'S' -> TimeUnit.SECONDS.toMillis(1);
            case 'm', 'M' -> TimeUnit.MINUTES.toMillis(1);
            case 'h', 'H' -> TimeUnit.HOURS.toMillis(1);
            case 'd', 'D' -> TimeUnit.DAYS.toMillis(1);
            case 'w', 'W' -> TimeUnit.DAYS.toMillis(7);
            default -> 0L;
        };
    }
}
