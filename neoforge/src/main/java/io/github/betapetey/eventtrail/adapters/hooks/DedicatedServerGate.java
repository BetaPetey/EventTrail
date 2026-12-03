package io.github.betapetey.eventtrail.adapters.hooks;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;

import java.util.function.Consumer;

/**
 * EventTrail runs on a dedicated server only (Owner 5:51 PM 12-02, Part B, items 6 and 7). The one rule: EventTrail is
 * on exactly when the physical side FML launched is {@link Dist#DEDICATED_SERVER}. A game client is
 * {@link Dist#CLIENT}, and so is the built-in server of a single-player or LAN world, which runs inside the client:
 * there EventTrail stays fully off. No side, or a side that cannot be read, is off too.
 *
 * <p>FML fixes the side once, when it sets up the launch, before it reads any mod or hook list. Every reader below
 * reads that one value: the hook loader through {@link #currentDist()}, the mod entry through the side FML hands its
 * constructor (FML reads the same {@code FMLLoader.getDist()}), and FML's own event-subscriber injection through the
 * {@code value} of each {@code @EventBusSubscriber}, which EventTrail limits to the dedicated server.</p>
 *
 * <p>This class sits in the hook loader's package because the hook loader may reach only that package (the
 * plugin-loads test): it links only to the JDK and FML.</p>
 */
public final class DedicatedServerGate {
    /** The one log line on anything but a dedicated server. */
    public static final String OFF_LINE = "EventTrail is off because this is not a dedicated server. EventTrail only"
            + " runs on dedicated servers; it does nothing in single-player, on a LAN world or on a game client.";

    private DedicatedServerGate() {
    }

    /** True only on a dedicated server; {@code CLIENT} (single-player, LAN, a game client) and {@code null} are off. */
    public static boolean on(Dist dist) {
        return dist == Dist.DEDICATED_SERVER;
    }

    /** The side FML launched, or {@code null} when it cannot be read (then EventTrail is off). Never throws. */
    public static Dist currentDist() {
        try {
            return FMLLoader.getDist();
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /** The hook loader's reading: true only when FML launched a dedicated server. Never throws. */
    public static boolean onDedicatedServer() {
        return on(currentDist());
    }

    /**
     * The mod entry's one decision. On a dedicated server: runs {@code start} (everything EventTrail registers) and
     * writes nothing. Anywhere else: writes {@link #OFF_LINE} once to {@code log} and runs nothing.
     *
     * @return whether EventTrail started
     */
    public static boolean startOnDedicatedServer(Dist dist, Runnable start, Consumer<String> log) {
        if (on(dist)) {
            start.run();
            return true;
        }
        log.accept(OFF_LINE);
        return false;
    }
}
