package io.github.betapetey.eventtrail.commands.presentation;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;

import java.util.ArrayList;
import java.util.List;

import static io.github.betapetey.eventtrail.commands.presentation.AuditResultsComponentRenderer.BRAND;
import static io.github.betapetey.eventtrail.commands.presentation.AuditResultsComponentRenderer.EN_DASH;

/** The heading and the last line around the status text and the pages beside it, and how each line is sent. */
public final class StatusFrame {
    public static final String STATUS = "Status";
    public static final String DETAILS = "Status Details";
    public static final String MODS = "Mods";
    /** Programs that read the server's console wait for exactly these words. */
    public static final String TITLE = BRAND + " " + EN_DASH + " " + STATUS;
    /** Real signs, not struck-through spaces: a plain console shows neither colours nor strike-through. */
    static final String SEPARATOR = "§8" + "=".repeat(48);
    static final String REPORT_ADDRESS = "https://github.com/BetaPetey/EventTrail/issues/new?template=bug_report.yml";
    private static final String BEFORE_THE_LINK =
            "§7Try the newest version of the mod and of EventTrail first. If it's still off, please ";
    private static final String LINK = "report it on GitHub";
    private static final String BEHIND_THE_LINK = ", and it'll be looked into.";
    /** Stands right after the mods that are off. {@link #messages} makes a link of it, or shows the address. */
    public static final String REPORT = BEFORE_THE_LINK + LINK + BEHIND_THE_LINK;
    private static final String HEADING_START = "§6§l" + BRAND + "§r§7 " + EN_DASH + " §f";

    private StatusFrame() {}

    public static List<String> around(List<String> lines) {
        return around(STATUS, lines);
    }

    /** A new list that can be added to: other code puts more lines in before the last one, the separator. */
    public static List<String> around(String page, List<String> lines) {
        List<String> framed = new ArrayList<>(lines.size() + 2);
        framed.add(HEADING_START + page);
        framed.addAll(lines);
        framed.add(SEPARATOR);
        return framed;
    }

    /**
     * One line as it's sent. A player gets the heading and the drawn line of the lookup. The console gets separators
     * that can be seen there, and no colour codes between the heading's words, so that a program can look for them.
     */
    public static List<Component> messages(String line, boolean toAPlayer) {
        if (line.startsWith(HEADING_START)) {
            String page = line.substring(HEADING_START.length());
            return toAPlayer ? List.of(AuditResultsComponentRenderer.titleLine(page))
                    : List.of(Component.literal(SEPARATOR), Component.literal(BRAND + " " + EN_DASH + " " + page));
        }
        if (toAPlayer && line.equals(SEPARATOR)) return List.of(ChatRule.solid());
        if (line.equals(REPORT)) return List.of(toAPlayer ? reportWithLink()
                : Component.literal(BEFORE_THE_LINK + LINK + " (" + REPORT_ADDRESS + ")" + BEHIND_THE_LINK));
        return List.of(Component.literal(line));
    }

    private static Component reportWithLink() {
        return Component.literal(BEFORE_THE_LINK)
                .append(Component.literal(LINK).withStyle(ChatFormatting.AQUA, ChatFormatting.UNDERLINE).withStyle(style -> style
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal(REPORT_ADDRESS).withStyle(ChatFormatting.YELLOW)))
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, REPORT_ADDRESS))))
                .append(Component.literal(BEHIND_THE_LINK).withStyle(ChatFormatting.GRAY));
    }
}
