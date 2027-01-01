package io.github.betapetey.eventtrail.commands.presentation;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.audit.AuditEvidence;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.events.block.NaturalGround;

import java.util.List;

/**
 * Old lines about a block that turned into another one by itself: 1.0.0-alpha logged them as placed by whoever clicked
 * beside it. They stay in the log, but a lookup and an inspect don't show them.
 *
 * <p>Only these cases are known for certain. A stem that loses its melon or pumpkin is fully grown at once, and nobody can
 * put a fully grown stem in its place. Fire becomes soul fire when somebody puts soul soil or soul sand under it; the line
 * then names that block as the one in the hand. A tree that somebody grows with bone meal turns natural ground into
 * dirt, podzol or rooted dirt; the line then names the bone meal. Everything else could also be a right line, so it's
 * shown.
 */
public final class SelfTurnedRows {
    /** A click's own place line has something before this; a place event's detail begins with "replaced". */
    private static final String REPLACED = "; replaced ";
    private static final String BONE_MEAL = "held minecraft:bone_meal";

    private SelfTurnedRows() {
    }

    public static boolean hides(TrailEntry entry) {
        if (entry.kind() != ActionKind.PLACED || !(entry.details() instanceof AuditEvidence.Block)) return false;
        String cause = entry.who().causeDetail();
        int at = cause == null ? -1 : cause.lastIndexOf(REPLACED);
        if (at < 0) return false;
        String now = entry.about().technicalIdentity();
        String before = cause.substring(at + REPLACED.length());
        return switch (before) {
            // A stem turns whatever the player holds, bone meal too.
            case "minecraft:attached_melon_stem" -> "minecraft:melon_stem[age=7]".equals(now);
            case "minecraft:attached_pumpkin_stem" -> "minecraft:pumpkin_stem[age=7]".equals(now);
            case "minecraft:fire" -> "minecraft:soul_fire".equals(now)
                    && (cause.startsWith("held minecraft:soul_soil; ") || cause.startsWith("held minecraft:soul_sand; "));
            default -> at == BONE_MEAL.length() && cause.startsWith(BONE_MEAL) && NaturalGround.has(before)
                    && (now.equals("minecraft:dirt") || now.equals("minecraft:rooted_dirt")
                    || now.startsWith("minecraft:podzol["));
        };
    }

    /** The entries that are shown, in their order. */
    public static List<TrailEntry> shown(List<TrailEntry> entries) {
        return entries.stream().filter(entry -> !hides(entry)).toList();
    }

    /** The line that a lookup page shows instead of {@code hidden} entries, so that a short page explains itself. */
    static String note(int hidden) {
        return hidden == 1
                ? "1 entry on this page isn't shown: a block turned into another one by itself."
                : hidden + " entries on this page aren't shown: blocks turned into others by themselves.";
    }
}
