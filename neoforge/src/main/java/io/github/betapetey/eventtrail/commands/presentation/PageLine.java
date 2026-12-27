package io.github.betapetey.eventtrail.commands.presentation;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.util.OptionalInt;

/** The last line of a result page: the page before, the page shown, the page after. */
public final class PageLine {
    /** Hover and click sit on the words alone, so the spaces and lines between them are pieces of their own. */
    public MutableComponent draw(PagePosition position) {
        return ChatRule.ruled(Component.empty()
                .append(Component.literal(" "))
                .append(arrow("◀ Prev", position.before()))
                .append(divider())
                .append(pageNumber(position))
                .append(divider())
                .append(arrow("Next ▶", position.after()))
                .append(Component.literal(" ")));
    }

    private static MutableComponent arrow(String words, OptionalInt target) {
        MutableComponent arrow = Component.literal(words);
        if (target.isEmpty()) return arrow.withStyle(ChatFormatting.DARK_GRAY);
        int page = target.getAsInt();
        return withHoverAndClick(arrow, "Click: page " + page,
                new ClickEvent(ClickEvent.Action.RUN_COMMAND, PagePosition.command(page)));
    }

    private static MutableComponent pageNumber(PagePosition position) {
        return withHoverAndClick(Component.literal("Page " + position.page() + "/" + position.pages()),
                "Click: type a page number",
                new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, PagePosition.commandToComplete()));
    }

    private static MutableComponent withHoverAndClick(MutableComponent words, String hover, ClickEvent click) {
        return words.withStyle(style -> style
                .withColor(ChatFormatting.GRAY)
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                        Component.literal(hover).withStyle(ChatFormatting.YELLOW)))
                .withClickEvent(click));
    }

    private static MutableComponent divider() {
        return Component.literal(" | ").withStyle(ChatFormatting.DARK_GRAY);
    }
}
