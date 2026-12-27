package io.github.betapetey.eventtrail.adapters.hooks.check;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pre-apply check's verdict for one hook class on one target class.
 *
 * <p>Only {@link Outcome#PASSED} lets the hook be handed to Mixin. The wording is "passed the check", never
 * "applied": the check reads the other mod's file before Mixin runs and cannot see what Mixin or another mod's
 * transformer does later (work map R4-wire, zero-site obligation).</p>
 *
 * @param hook   the hook class, internal name
 * @param target the target class, internal name
 * @param reason why the hook did not pass; empty when it passed
 */
public record HookCheckResult(String hook, String target, Outcome outcome, String reason) {
    /** How one hook fared on one target. */
    public enum Outcome {
        /** Everything Mixin needs to apply the hook cleanly is present in the target as read. */
        PASSED,
        /** The target class is not present: the mod (or that class of it) is not installed. */
        TARGET_ABSENT,
        /** The target is present but differs from what the hook needs; the hook is skipped. */
        FAILED,
        /** The hook or a class it needs could not be read or is not understood; the hook is skipped. */
        UNVERIFIABLE
    }

    /** What {@link #toString()} writes, also behind the words that {@code HookAdmission} puts before a family's stop reason. */
    private static final Pattern DIFFERS =
            Pattern.compile("^(?:did not pass the check: )?\\S+ on (\\S+): (?:FAILED|TARGET_ABSENT)\\b");

    public HookCheckResult {
        Objects.requireNonNull(outcome, "outcome");
        hook = hook == null ? "?" : hook;
        target = target == null ? "?" : target;
        reason = reason == null ? "" : reason;
    }

    public boolean passed() {
        return outcome == Outcome.PASSED;
    }

    /**
     * The class that isn't as the hook needs it, if a family's stop reason says so. Null for every other reason, for
     * example a file that couldn't be read or a class that was loaded too early. Only for showing.
     */
    public static String differingTarget(String stopReason) {
        if (stopReason == null) return null;
        Matcher found = DIFFERS.matcher(stopReason);
        return found.find() ? found.group(1) : null;
    }

    static HookCheckResult pass(String hook, String target) {
        return new HookCheckResult(hook, target, Outcome.PASSED, "");
    }

    static HookCheckResult of(String hook, String target, Outcome outcome, String reason) {
        return new HookCheckResult(hook, target, outcome, reason);
    }

    @Override
    public String toString() {
        String text = hook.replace('/', '.') + " on " + target.replace('/', '.') + ": " + outcome;
        return reason.isEmpty() ? text : text + " (" + reason + ")";
    }
}
