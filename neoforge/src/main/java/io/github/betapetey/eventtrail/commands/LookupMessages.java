package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.commands.presentation.AuditResultsComponentRenderer;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/** The short lines of the lookup command that aren't part of a page. */
final class LookupMessages {
    private LookupMessages() {
    }

    static Component refusal(String reason) {
        return Component.literal(ChatFormatting.RED + reason);
    }

    static Component searching() {
        return Component.literal(ChatFormatting.GRAY + "EventTrail is searching ...");
    }

    static Component earlierStopped() {
        return Component.literal(ChatFormatting.GRAY + "Your earlier lookup was stopped.");
    }

    /** For lookup and inspect. */
    static Component noSuchPage(int page) {
        return Component.literal("There's no page " + page + ".").withStyle(ChatFormatting.RED);
    }

    /**
     * Where a player stands after a click on the coordinates of an entry.
     *
     * @param logged    the place of the entry
     * @param dimension the whole ID of the dimension
     */
    static Component arrived(BlockPos logged, SafeTeleportSearch.Spot spot, String dimension) {
        // The public wiki quotes the first of these two word for word.
        String text = spot.nearest()
                ? "No safe spot at " + coordinates(logged) + ". Teleported you to the nearest one: "
                        + coordinates(spot.block()) + "."
                : "Teleported you to " + coordinates(spot.block()) + " in " + dimension + ".";
        return Component.literal(ChatFormatting.GOLD + AuditResultsComponentRenderer.BRAND + " " + ChatFormatting.GRAY
                + AuditResultsComponentRenderer.EN_DASH + " " + text);
    }

    /** Joined, not formatted: a formatter would write the digits of the computer's own language. */
    private static String coordinates(BlockPos place) {
        return place.getX() + "," + place.getY() + "," + place.getZ();
    }
}
