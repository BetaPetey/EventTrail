package io.github.betapetey.eventtrail.inventory.optional;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.hooks.HookVerdicts;
import io.github.betapetey.eventtrail.inventory.optional.IntegrationStatusDisplay.Facts;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility.ContractState;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility.IntegrationState;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility.RuntimeDisposition;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility.Snapshot;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The installed mods that EventTrail has its own support for: each mod once, however many adapter keys it has, with
 * the parts that are off. Only for showing. What's logged is decided elsewhere, by the same facts.
 */
public final class InstalledMods {
    /** Starts {@link Off#missing()} if no entry is missing without that part, but an entry can name the wrong player. */
    public static final String NOTHING_BUT = "nothing, but ";
    static final String CHECK_AT_THE_START = "it didn't pass EventTrail's check at the start";
    static final String VERSION_DIFFERS = "this version differs from the one that EventTrail knows. "
            + "The mod itself isn't affected, and a restart changes nothing";
    static final String WORKS_DIFFERENTLY = "this version works differently from the ones that EventTrail knows";
    private static final int LONGEST_TEXT = 64;

    private InstalledMods() {
    }

    /**
     * One part that's off.
     *
     * @param part            empty if it's the whole mod
     * @param missing         follows "Not logged: "
     * @param someStillLogged whether EventTrail still logs other actions at the same part
     */
    public record Off(String part, String missing, String why, boolean someStillLogged) {
        public Off(String part, String missing, String why) {
            this(part, missing, why, false);
        }
    }

    /** {@code parts}: how many parts of it EventTrail knows; {@code skipped}: actions it couldn't log since the start. */
    public record Mod(String name, String version, int parts, List<Off> off, long skipped) {
        public Mod {
            off = List.copyOf(off);
        }

        public boolean isFine() {
            return off.isEmpty();
        }

        /** Nothing of it is left in use. Otherwise it's only partly off, and the parts have to be named. */
        public boolean isAllOff() {
            return !isFine() && off.size() == parts && (parts > 1 || off.getFirst().part().isEmpty())
                    && off.stream().noneMatch(Off::someStillLogged);
        }
    }

    /** In the order of their names. */
    public static List<Mod> in(Snapshot snapshot, boolean locationProviderUnavailable) {
        return in(snapshot, state -> IntegrationStatusDisplay.facts(state, snapshot, locationProviderUnavailable));
    }

    static List<Mod> in(Snapshot snapshot, Function<IntegrationState, Facts> facts) {
        Map<String, List<IntegrationState>> byMod = new LinkedHashMap<>();
        for (IntegrationState state : snapshot.integrations()) {
            if (isInstalled(state)) byMod.computeIfAbsent(state.modId(), id -> new ArrayList<>()).add(state);
        }
        return byMod.values().stream()
                .map(parts -> mod(parts, facts))
                .sorted(Comparator.comparing(Mod::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /** A key can be off although its mod isn't there: then it has no version, and there's nothing to show. */
    private static boolean isInstalled(IntegrationState state) {
        return state.contractState() != ContractState.ABSENT && !state.detectedVersion().isBlank();
    }

    private static Mod mod(List<IntegrationState> parts, Function<IntegrationState, Facts> facts) {
        IntegrationState first = parts.getFirst();
        List<Off> off = new ArrayList<>();
        long skipped = 0L;
        for (IntegrationState part : parts) {
            Facts known = facts.apply(part);
            skipped += known.skipped();
            Off found = off(part, known);
            if (found != null) off.add(found);
        }
        String version = OptionalMenuAdapterLoader.UNREADABLE_VERSION.equals(first.detectedVersion())
                ? "(unknown version)" : safe(first.detectedVersion());
        return new Mod(safe(ModParts.of(first).mod()), version, parts.size(), off, skipped);
    }

    /** The same rule, in the same order, as {@link IntegrationStatusDisplay#line}. Null if the part is in use. */
    private static Off off(IntegrationState state, Facts facts) {
        AdapterKey key = state.key();
        ModParts.Part part = ModParts.of(state);
        if (!state.inUse()) {
            String why = whyNotInUse(state);
            return state.disposition() == RuntimeDisposition.GENERIC_FALLBACK ? someStillLogged(part, why) : off(key, part, why);
        }
        if (facts.offPath()) {
            return off(key, part, !IntegrationStatusDisplay.NO_ADAPTER_YET.contains(key) ? WORKS_DIFFERENTLY
                    : ModParts.OWN_PART_ONLY.equals(part.missing()) ? "EventTrail's own part for it isn't finished yet"
                    : "EventTrail can't read its graves yet");
        }
        AdapterKey base = IntegrationStatusDisplay.baseOf(key);
        if (base != null && (facts.baseOff() || facts.baseStop() != null)) {
            return off(key, part, "it needs EventTrail's support for " + ModParts.of(base).mod() + ", which is off or partly off");
        }
        if (facts.locationProviderUnavailable() && key != null && key.kind() == AdapterKey.Kind.LOCATION) {
            // Without it no block on the server has a place, on a ship or not.
            return new Off(part.name(), ModParts.of(AdapterKey.SABLE_RECOGNIZER).missing(), "EventTrail's support for Sable couldn't be loaded");
        }
        return facts.stop() == null || key == null ? null : stopped(key, part, whyStopped(facts.stop()));
    }

    /** What isn't logged while only the hooks of a part are stopped. */
    private static Off stopped(AdapterKey key, ModParts.Part part, String why) {
        if (IntegrationStatusDisplay.PARTLY_WHEN_HOOKS_STOP.contains(key)) {
            return new Off("backpack buttons and upgrades", "items moved with a backpack's transfer buttons, with its Deposit Upgrade "
                    + "and Restock Upgrade, and with the transfer buttons of moving Sophisticated Storage", why, true);
        }
        // AE2's machine screens need no hook.
        if (key == AdapterKey.AE2) return new Off("terminals", "items moved in its terminals and Portable Cells", why, true);
        return key.kind() == AdapterKey.Kind.MENU && !IntegrationStatusDisplay.OFF_WHEN_HOOKS_STOP.contains(key)
                ? someStillLogged(part, why) : off(key, part, why);
    }

    private static Off off(AdapterKey key, ModParts.Part part, String why) {
        return new Off(part.name(), part.missing(), why, ModParts.isSomeStillLoggedWithout(key));
    }

    private static Off someStillLogged(ModParts.Part part, String why) {
        return new Off(part.name(), "some of the " + part.missing(), why, true);
    }

    private static String whyStopped(HookVerdicts.Stop stop) {
        String misfit = ModParts.misfit(stop);
        if (misfit == null) return CHECK_AT_THE_START;
        return misfit.equals(ModParts.of(stop.key()).mod()) ? VERSION_DIFFERS
                : "the version of " + misfit + " on this server differs from the one that EventTrail knows. "
                        + "The mods themselves aren't affected, and a restart changes nothing";
    }

    private static String whyNotInUse(IntegrationState state) {
        return switch (Objects.requireNonNull(state.warningReason())) {
            case MISSING_MEMBER -> "this version lacks something that EventTrail needs";
            case CONCEPT_NOT_FOUND -> WORKS_DIFFERENTLY;
            case ADAPTER_UNAVAILABLE -> "EventTrail's support for it couldn't start";
            case RUNTIME_ADAPTER_FAILURE -> "an error came up while the server was running. It stays off until a restart";
        };
    }

    private static String safe(String text) {
        return EventTrailDiagnostics.sanitizeLogValue(text, LONGEST_TEXT).replace('§', '?');
    }
}
