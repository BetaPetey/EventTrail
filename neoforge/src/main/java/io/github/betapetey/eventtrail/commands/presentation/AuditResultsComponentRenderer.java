package io.github.betapetey.eventtrail.commands.presentation;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Builds the Design B lookup and inspect chat (Owner 11-22).
 *
 * <p>Lookup: the top rule "EventTrail &ndash; Lookup", "N results · Query: N ms", the filter line, the header rule, the
 * rows, then the bottom rule with the pager. Inspect: the top rule "EventTrail &ndash; Inspect", "N results · Query: N ms",
 * "@ x y z · dimension", the header rule, the rows (no coordinates), then the same pager. Header lines are
 * left-aligned and unpadded; nothing is ever shortened (a long row wraps).
 *
 * <p>Hovers and clicks sit only on: a thing's name (its ID, plus {@code Renamed: "X"}, plus
 * {@link #DETAILS_NOT_SAVED_HOVER} or {@link #DETAILS_UNREADABLE_HOVER} for an item without its details; the click copies the ID), the
 * coordinates ("Click to teleport", plus the dimension when no line on screen names it; the click runs the teleport
 * link, which checks the permission; a viewer with no teleport link gets no click, and a hover with only the
 * dimension when no line on screen names it), the time (the exact time, then "Click to copy"; the click copies the exact
 * time), the filter line ("Click: edit this search") and the pager. Player names, action words, counts and the summary
 * carry none.
 *
 * <p>Colours in a row: players (the row's player and the player names inside a row) are YELLOW, things and counts
 * WHITE (a row actor that is not a player, such as a creeper, is a thing), every action word is GRAY (#AAAAAA, Owner
 * Q443 B), and coordinates are AQUA, so players against things can be told apart at a glance.
 */
public final class AuditResultsComponentRenderer {
    public static final String BRAND = "EventTrail";
    public static final String LOOKUP_TITLE = "Lookup";
    public static final String INSPECT_TITLE = "Inspect";
    public static final String TELEPORT_HOVER = "Click to teleport";
    public static final String COPY_HOVER = "Click to copy";
    public static final String EDIT_SEARCH_HOVER = "Click: edit this search";
    public static final String RENAMED_PREFIX = "Renamed: \"";
    /** The Owner's words (12-24): on the name of an item whose row stored its name but not its extra details. */
    public static final String DETAILS_NOT_SAVED_HOVER =
            "Extra details of this item, such as enchantments, weren't saved.";
    /** On the name of an item in an old row whose saved details can't be read: whether it was renamed isn't known. */
    public static final String DETAILS_UNREADABLE_HOVER = "The saved details of this item can't be read.";

    private final PageLine navigationRenderer;
    private final Supplier<ZoneId> zone;

    public AuditResultsComponentRenderer() {
        this(new PageLine(), ZoneId::systemDefault);
    }

    /** A fixed display zone (tests and goldens, so the time hover never depends on the machine's zone). */
    public AuditResultsComponentRenderer(ZoneId zone) {
        this(new PageLine(), () -> zone);
    }

    AuditResultsComponentRenderer(PageLine navigationRenderer) {
        this(navigationRenderer, ZoneId::systemDefault);
    }

    AuditResultsComponentRenderer(PageLine navigationRenderer, Supplier<ZoneId> zone) {
        this.navigationRenderer = Objects.requireNonNull(navigationRenderer, "navigationRenderer");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public List<Component> render(LookupResultsView view) {
        return render(view, List.of());
    }

    /**
     * The lookup screen, with the no-match lines (ExtendedLookup.noMatchLines, Q248 A) in the rows' place when the
     * page has no rows. The lines are shown as given, one chat line each, GRAY; with rows they are not shown.
     *
     * <p>A partial search (it ran out of time, {@link LookupSummaryView#partial()}) never shows the no-match lines,
     * and gets one YELLOW line right after the rows: {@link #searchedBackToLine} (Owner 9:47 PM 12-02).</p>
     */
    public List<Component> render(LookupResultsView view, List<String> noMatchLines) {
        Objects.requireNonNull(view, "view");
        ZoneId displayZone = zone.get();
        LookupSummaryView summary = view.summary();
        List<Component> lines = new ArrayList<>();
        lines.add(titleLine(LOOKUP_TITLE));
        lines.add(summaryLine(summary.resultText(), summary.queryText()));
        lines.add(filterLine(summary));
        lines.add(ChatRule.solid());
        for (AuditRowView row : view.rows()) lines.add(row(row, true, displayZone));
        if (view.hidden() > 0) {
            lines.add(Component.literal(SelfTurnedRows.note(view.hidden())).withStyle(ChatFormatting.GRAY));
        }
        if (view.rows().isEmpty() && noMatchLines != null && !summary.partial()) {
            for (String note : noMatchLines) lines.add(Component.literal(note).withStyle(ChatFormatting.GRAY));
        }
        if (summary.partial()) {
            lines.add(Component.literal(searchedBackToLine(summary.searchedBackTo(), displayZone))
                    .withStyle(ChatFormatting.YELLOW));
        }
        lines.add(navigationRenderer.draw(view.navigation()));
        return List.copyOf(lines);
    }

    /**
     * The Owner's line for a search that ran out of time (9:47 PM 12-02): {@code searched back to <date> only; older
     * rows NOT searched}, the date in the one display form every row's exact time uses ({@link #exactTime}). The
     * millisecond given may have been searched only in part, and the line shows whole seconds. So it names the next whole
     * second: every entry from the shown second on was searched.
     */
    public static String searchedBackToLine(long searchedBackToMillis, ZoneId displayZone) {
        long wholeSecond = (Math.floorDiv(searchedBackToMillis, 1_000L) + 1L) * 1_000L;
        return "searched back to " + DisplayTimeFormatter.format(wholeSecond, displayZone)
                + " only; older rows NOT searched";
    }

    public List<Component> renderInspect(InspectResultsView view) {
        Objects.requireNonNull(view, "view");
        ZoneId displayZone = zone.get();
        List<Component> lines = new ArrayList<>();
        lines.add(titleLine(INSPECT_TITLE));
        lines.add(summaryLine(view.resultText(), "Query: " + view.queryMillis() + " ms"));
        lines.add(positionLine(view));
        lines.add(ChatRule.solid());
        for (AuditRowView row : view.rows()) lines.add(row(row, false, displayZone));
        // The block has more rows than inspect read: one line after the rows, so the page never looks complete.
        view.olderEntriesNote().ifPresent(note -> lines.add(
                Component.literal(note).withStyle(ChatFormatting.YELLOW)));
        lines.add(navigationRenderer.draw(view.navigation()));
        return List.copyOf(lines);
    }

    /** One lookup row, with its coordinates, in the server's zone. */
    public static Component rowComponent(AuditRowView view) {
        return row(view, true, ZoneId.systemDefault());
    }

    /** Longer than a hyphen. Written as an escape, so that the compiler's encoding can't change it. */
    public static final char EN_DASH = '\u2013';

    /** The mod's name, a dash and the page's name, with the drawn line left and right of them. */
    static MutableComponent titleLine(String title) {
        // The spaces stand on their own, so that none of them is bold, and bold ones would be wider.
        return ChatRule.ruled(Component.literal(" ")
            .append(Component.literal(BRAND).withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD))
            .append(Component.literal(" " + EN_DASH + " ").withStyle(ChatFormatting.GRAY))
            .append(Component.literal(title).withStyle(ChatFormatting.WHITE))
            .append(" "));
    }

    private static MutableComponent summaryLine(String results, String query) {
        return Component.empty()
                .append(Component.literal(results).withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY))
                .append(Component.literal(query).withStyle(ChatFormatting.GRAY));
    }

    /** Keys GRAY, values WHITE, the commas between ORed values GRAY; " in <world>" for a radius search. */
    static MutableComponent filterLine(LookupSummaryView summary) {
        MutableComponent line = Component.empty();
        List<String> tokens = summary.filterTokens();
        for (int index = 0; index < tokens.size(); index++) {
            String token = tokens.get(index);
            String lead = index == 0 ? "" : " ";
            int colon = token.indexOf(':');
            if (colon < 0) {
                line.append(Component.literal(lead + token).withStyle(ChatFormatting.WHITE));
                continue;
            }
            line.append(Component.literal(lead + token.substring(0, colon + 1)).withStyle(ChatFormatting.GRAY));
            List<String> values = splitValues(token.substring(colon + 1));
            for (int value = 0; value < values.size(); value++) {
                if (value > 0) line.append(Component.literal(",").withStyle(ChatFormatting.GRAY));
                line.append(Component.literal(values.get(value)).withStyle(ChatFormatting.WHITE));
            }
        }
        if (summary.scopeWorld() != null) {
            line.append(Component.literal(" in ").withStyle(ChatFormatting.GRAY))
                    .append(Component.literal(summary.scopeWorld()).withStyle(ChatFormatting.WHITE));
        }
        summary.editCommand().ifPresent(command -> line.withStyle(style -> style
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        Component.literal(EDIT_SEARCH_HOVER).withStyle(ChatFormatting.YELLOW)))
                .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, command))));
        return line;
    }

    /** Splits a filter value on commas outside double quotes (the filter line shows each ORed value). */
    static List<String> splitValues(String value) {
        List<String> values = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch == '\\' && quoted && index + 1 < value.length()) {
                current.append(ch).append(value.charAt(++index));
                continue;
            }
            if (ch == '"') quoted = !quoted;
            if (ch == ',' && !quoted) {
                values.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        values.add(current.toString());
        return values;
    }

    private static MutableComponent positionLine(InspectResultsView view) {
        MutableComponent where = Component.literal("@ " + view.coordinates()).withStyle(ChatFormatting.AQUA);
        view.positionCommand().ifPresent(command -> where.withStyle(style -> style
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        Component.literal(TELEPORT_HOVER).withStyle(ChatFormatting.YELLOW)))
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))));
        return Component.empty()
                .append(where)
                .append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY))
                .append(Component.literal(view.dimensionId().toString()).withStyle(ChatFormatting.GRAY));
    }

    static MutableComponent row(AuditRowView view, boolean withCoordinates, ZoneId displayZone) {
        MutableComponent line = Component.empty()
                .append(age(view.relativeAge(), view.occurredAt(), displayZone))
                .append(Component.literal(" "))
                .append(party(view.indexedParty(), view.partyIsPlayer()))
                .append(Component.literal(" "))
                .append(verb(view.verb()));
        for (RowPart part : view.parts()) line.append(part(part));
        if (withCoordinates) {
            line.append(Component.literal(" ")).append(coordinates(view.location()));
        }
        return line;
    }

    /** The exact time a row's time hover shows and its click copies. */
    public static String exactTime(Instant occurredAt, ZoneId displayZone) {
        return DisplayTimeFormatter.format(occurredAt, displayZone);
    }

    private static MutableComponent age(String relativeAge, Optional<Instant> occurredAt, ZoneId displayZone) {
        MutableComponent age = Component.literal(relativeAge).withStyle(ChatFormatting.GRAY);
        occurredAt.ifPresent(at -> {
            String exact = exactTime(at, displayZone);
            Component hover = Component.literal(exact).withStyle(ChatFormatting.WHITE)
                    .append(Component.literal("\n" + COPY_HOVER).withStyle(ChatFormatting.YELLOW));
            age.withStyle(style -> style
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover))
                    .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, exact)));
        });
        return age;
    }

    /**
     * The row's actor. A player is YELLOW so players stand apart from things; an actor that is not a player (an
     * environment actor such as "Creeper" or "Explosion source") is WHITE like any other thing. No hover and no click
     * (Q243 B: no click on player names or action words).
     */
    private static MutableComponent party(String indexedParty, boolean isPlayer) {
        return Component.literal(indexedParty).withStyle(isPlayer ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
    }

    /** The action word, GRAY (#AAAAAA) for every action (Owner Q443 B). No hover and no click (Q243 B). */
    private static MutableComponent verb(AuditRowView.Verb verb) {
        return Component.literal(verb.text()).withStyle(ChatFormatting.GRAY);
    }

    private static MutableComponent part(RowPart part) {
        return switch (part) {
            case RowPart.Count count -> Component.literal(count.plainText()).withStyle(ChatFormatting.WHITE);
            case RowPart.Joiner joiner -> Component.literal(joiner.text()).withStyle(ChatFormatting.GRAY);
            case RowPart.Note note -> Component.literal(note.text()).withStyle(ChatFormatting.GRAY);
            case RowPart.Name name -> Component.literal(name.text()).withStyle(ChatFormatting.YELLOW);
            case RowPart.Thing thing -> thing(thing);
        };
    }

    /** {@code Dirt "Diamond"}: the real name, then a renamed thing's custom name in italics, sharing one hover and click. */
    private static MutableComponent thing(RowPart.Thing thing) {
        MutableComponent name = interactive(Component.literal(thing.realName()).withStyle(ChatFormatting.WHITE), thing);
        if (!thing.renamed()) return name;
        MutableComponent out = Component.empty().append(name)
                .append(Component.literal(" \"").withStyle(ChatFormatting.GRAY))
                .append(interactive(Component.literal(thing.customName())
                        .withStyle(ChatFormatting.WHITE, ChatFormatting.ITALIC), thing))
                .append(Component.literal("\"").withStyle(ChatFormatting.GRAY));
        return out;
    }

    /**
     * A thing with an ID: hover [ID, Renamed: "X"], click copies the ID. A thing with no ID gets neither. An item with a
     * sentence about its extra details gets it as its hover's last line, with or without an ID.
     */
    private static MutableComponent interactive(MutableComponent text, RowPart.Thing thing) {
        if (thing.id() == null) {
            if (thing.detailsHover() == null) return text;
            Component only = Component.literal(thing.detailsHover()).withStyle(ChatFormatting.GRAY);
            return text.withStyle(style -> style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, only)));
        }
        MutableComponent hover = Component.literal(thing.id()).withStyle(ChatFormatting.GRAY);
        if (thing.renamed()) {
            hover.append(Component.literal("\n" + RENAMED_PREFIX).withStyle(ChatFormatting.GRAY))
                    .append(Component.literal(thing.customName()).withStyle(ChatFormatting.WHITE, ChatFormatting.ITALIC))
                    .append(Component.literal("\"").withStyle(ChatFormatting.GRAY));
        }
        if (thing.detailsHover() != null) {
            hover.append(Component.literal("\n" + thing.detailsHover()).withStyle(ChatFormatting.GRAY));
        }
        return text.withStyle(style -> style
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover))
                .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, thing.id())));
    }

    /**
     * "x y z" AQUA with no "@"; the teleport click and hover only when the row has a teleport link. With no link, a
     * row whose dimension no other line names gets a hover with only the GRAY dimension id, and no click.
     */
    private static MutableComponent coordinates(AuditRowView.RowLocation location) {
        MutableComponent coordinates = Component.literal(location.coordinates()).withStyle(ChatFormatting.AQUA);
        if (location.navigationCommand().isEmpty()) {
            if (location.showDimension()) {
                Component hover = Component.literal(location.dimensionId().toString()).withStyle(ChatFormatting.GRAY);
                coordinates.withStyle(style -> style.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover)));
            }
            return coordinates;
        }
        location.navigationCommand().ifPresent(command -> {
            MutableComponent hover = Component.literal(TELEPORT_HOVER).withStyle(ChatFormatting.YELLOW);
            if (location.showDimension()) {
                hover.append(Component.literal("\n" + location.dimensionId()).withStyle(ChatFormatting.GRAY));
            }
            coordinates.withStyle(style -> style
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hover))
                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command)));
        });
        return coordinates;
    }
}
