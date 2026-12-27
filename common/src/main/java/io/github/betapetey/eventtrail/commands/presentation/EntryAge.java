package io.github.betapetey.eventtrail.commands.presentation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/** How long ago an entry was made, in one rounded-down number and one letter, such as {@code 39s}. */
public final class EntryAge {
    private final Clock clock;

    public EntryAge(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public String of(long millisSince1970) {
        return of(Instant.ofEpochMilli(millisSince1970));
    }

    public String of(Instant time) {
        // After the server's clock was set back, an entry can lie in the future.
        long seconds = Math.max(0, Duration.between(time, clock.instant()).toSeconds());
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m";
        long hours = minutes / 60;
        if (hours < 24) return hours + "h";
        long days = hours / 24;
        return days < 7 ? days + "d" : days / 7 + "w";
    }
}
