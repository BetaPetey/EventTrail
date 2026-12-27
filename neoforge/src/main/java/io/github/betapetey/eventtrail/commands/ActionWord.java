package io.github.betapetey.eventtrail.commands;

import io.github.betapetey.eventtrail.audit.ActionKind;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPhase;
import io.github.betapetey.eventtrail.storage.ActionSelection;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * The words an admin can write behind {@code action:}, in the order in which they're offered and written out. They
 * stand on the wiki.
 */
public enum ActionWord {
    BREAK("break", ActionKind.BROKE, null),
    PLACE("place", ActionKind.PLACED, null),
    EXPLOSION("explosion", ActionKind.BLEW_UP, null),
    CONTAINER_OPENED("container_open", ActionKind.OPENED_OR_CLOSED, ContainerAccessPhase.OPEN),
    CONTAINER_CLOSED("container_closed", ActionKind.OPENED_OR_CLOSED, ContainerAccessPhase.CLOSE),
    CONTAINER_DEPOSIT("container_deposit", ActionKind.PUT_IN, null),
    CONTAINER_WITHDRAWAL("container_withdrawal", ActionKind.TOOK_OUT, null),
    DROP("drop", ActionKind.DROPPED, null),
    PICKUP("pickup", ActionKind.PICKED_UP, null),
    USE("use", ActionKind.USED_AMMO, null),
    KILL("kill", ActionKind.KILLED, null),
    DEATH("death", ActionKind.DIED, null);

    private static final List<ActionWord> ALL = List.of(values());
    private static final Map<String, ActionWord> BY_WORD =
            ALL.stream().collect(Collectors.toUnmodifiableMap(ActionWord::word, action -> action));

    private final String word;
    private final ActionKind kind;
    private final ContainerAccessPhase phase;

    ActionWord(String word, ActionKind kind, ContainerAccessPhase phase) {
        this.word = word;
        this.kind = kind;
        this.phase = phase;
    }

    public static List<ActionWord> all() {
        return ALL;
    }

    public String word() {
        return word;
    }

    public ActionKind kind() {
        return kind;
    }

    /** Which half of opening and closing a container this word means; null for every other word. */
    public ContainerAccessPhase phase() {
        return phase;
    }

    /** What a typed word means, or null when it's none of ours. It never guesses. */
    public static ActionWord read(String typed) {
        return typed == null ? null : BY_WORD.get(typed.toLowerCase(Locale.ROOT).replace('-', '_'));
    }

    public static ActionSelection choose(Collection<ActionWord> words) {
        if (words.size() > ALL.size()) {
            throw new IllegalArgumentException("There are only " + ALL.size() + " action words");
        }
        // Without doubles before they're handed on: there are more words than kinds.
        return ActionSelection.restricted(
                words.stream().map(ActionWord::kind).distinct().toList(),
                words.stream().map(ActionWord::phase).filter(Objects::nonNull).distinct().toList());
    }

    /** False for a selection that restricts nothing: no word was chosen there. */
    public boolean isIn(ActionSelection selection) {
        List<ContainerAccessPhase> phases = selection.containerAccessPhases();
        return selection.actions().contains(kind) && (phase == null || phases.isEmpty() || phases.contains(phase));
    }

    /** The chosen words as they'd be typed, so that reading them again gives the same choice. */
    public static String write(ActionSelection selection) {
        return ALL.stream().filter(action -> action.isIn(selection)).map(ActionWord::word)
                .collect(Collectors.joining(","));
    }
}
