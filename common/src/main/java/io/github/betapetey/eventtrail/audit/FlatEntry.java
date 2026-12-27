package io.github.betapetey.eventtrail.audit;

import java.util.Objects;

/**
 * An entry as storage and the waiting room on disk keep it: plain numbers and texts, nothing of Minecraft.
 *
 * <p>The texts and numbers aren't checked here. A damaged row has to be able to get this far, so that
 * {@link EntryConverter#decode} can refuse it instead of it going missing.
 *
 * @param epochMillis milliseconds since 1970
 */
public record FlatEntry(Who who, What what, Where where, long epochMillis) {
    public FlatEntry {
        Objects.requireNonNull(who, "who");
        Objects.requireNonNull(what, "what");
        Objects.requireNonNull(where, "where");
    }

    /**
     * @param id   the player's UUID, or {@link AuditAttribution#NO_PLAYER_ID}
     * @param name the name the player had at that moment
     */
    public record Who(String id, String name) {
    }

    /**
     * @param kindCode {@link ActionKind#code()}
     * @param about    the technical ID of the thing, never the text shown for it; null if there's none
     * @param details  the packed details; null if there are none
     */
    public record What(String kindCode, String about, String details) {
    }

    /** @param dimension Minecraft's ID of the dimension */
    public record Where(String dimension, int x, int y, int z) {
    }
}
