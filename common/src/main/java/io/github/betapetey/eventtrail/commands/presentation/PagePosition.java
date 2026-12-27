package io.github.betapetey.eventtrail.commands.presentation;

import io.github.betapetey.eventtrail.commands.investigation.PageWindow;

import java.util.Optional;
import java.util.OptionalInt;

/** Which page is shown, and how many there are. Whether there's a page before or after follows from these two. */
public record PagePosition(int page, int pages) {
    /** Always the long name: another mod may own a shorter one. */
    private static final String COMMAND = "/eventtrail page ";

    public PagePosition {
        if (page < 1 || page > pages) {
            throw new IllegalArgumentException("There's no page " + page + " of " + pages);
        }
    }

    public static PagePosition of(PageWindow<?> window) {
        return new PagePosition(window.page(), window.totalPages());
    }

    /** The number of the page before, if there is one. */
    public OptionalInt before() {
        return page > 1 ? OptionalInt.of(page - 1) : OptionalInt.empty();
    }

    /** The number of the page after, if there is one. */
    public OptionalInt after() {
        return page < pages ? OptionalInt.of(page + 1) : OptionalInt.empty();
    }

    /** The command that shows the page before, if there is one. */
    public Optional<String> commandBefore() {
        return commandFor(before());
    }

    /** The command that shows the page after, if there is one. */
    public Optional<String> commandAfter() {
        return commandFor(after());
    }

    private static Optional<String> commandFor(OptionalInt target) {
        return target.isPresent() ? Optional.of(command(target.getAsInt())) : Optional.empty();
    }

    /** The command that shows this page. */
    static String command(int page) {
        return COMMAND + page;
    }

    /** The command without a number, for somebody who wants to type one. */
    static String commandToComplete() {
        return COMMAND;
    }
}
