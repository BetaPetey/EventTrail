package io.github.betapetey.eventtrail.util;

import net.minecraft.resources.ResourceLocation;

/** What can still be said about a block when nobody has a name for it. Bad texts give null, never an error. */
public final class NamesFromIds {
    /** For something nobody can name any more. No player and no block can have a name with brackets like these. */
    static final String NOT_KNOWN = "(not known)";

    private NamesFromIds() {}

    /** The ID in a stored block state such as {@code minecraft:oak_stairs[facing=east]}, or null. */
    static ResourceLocation blockIdIn(String storedState) {
        if (storedState == null) return null;
        int properties = storedState.indexOf('[');
        String text = (properties < 0 ? storedState : storedState.substring(0, properties)).strip();
        // Minecraft takes a name without a mod for one of its own. An empty name would pass there, too.
        ResourceLocation id = ResourceLocation.tryParse(text);
        return id == null || id.getPath().isEmpty() ? null : id;
    }

    /** {@code oak_stairs} becomes "Oak Stairs". Null when nothing is left to show. */
    static String fromPath(String path) {
        if (path == null) return null;
        StringBuilder name = new StringBuilder(path.length());
        boolean newWord = true;
        for (int index = 0; index < path.length(); index++) {
            char sign = path.charAt(index);
            if (sign == '_' || sign == '-') {
                newWord = true;
                continue;
            }
            if (newWord && !name.isEmpty()) name.append(' ');
            name.append(newWord ? Character.toUpperCase(sign) : sign);
            newWord = false;
        }
        return EventTrailTextBounds.literalDisplayText(name.toString());
    }
}
