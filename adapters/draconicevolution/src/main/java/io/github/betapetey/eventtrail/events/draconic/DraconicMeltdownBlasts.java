package io.github.betapetey.eventtrail.events.draconic;

import io.github.betapetey.eventtrail.events.platform.ExplosionRemovalAudit;
import io.github.betapetey.eventtrail.events.platform.NeoForgeLaunchEvidence;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Draconic Evolution #11 M: the reactor meltdown's block removals through the shared explosion bracket.
 *
 * <p>The meltdown (Draconic Evolution 1.21.1-3.1.4.633) runs on the server thread in this order:
 * {@code TileReactorCore.updateCriticalState} calls {@code ProcessExplosion.detonate}, which builds an
 * {@code ExplosionHelper}, places lava with {@code ServerLevel.setBlockAndUpdate} and calls the helper's
 * {@code finish}, which builds and registers an {@code ExplosionHelper$RemovalProcess}; then the core removes its own
 * block with {@code Level.removeBlock}. On later ticks the removal process's {@code updateProcess} removes the blocks
 * through the helper's {@code removeBlock}, most of them by a direct chunk-section write that no Level hook sees.</p>
 *
 * <p>Each mod call is a form (b) bracket ({@link ExplosionRemovalAudit#run(Level, BlockPos, ExplosionRemovalAudit.Cause,
 * ExplosionRemovalAudit.Body)}) centred on the reactor core, and each removal call is wrapped with
 * {@link ExplosionRemovalAudit#around}. A helper built outside a reactor (the {@code /draconicevolution kaboom} test
 * explosion) is tagged with the neutral cause {@code draconicevolution:explosion} and centred on its own start; its
 * lava stays unlogged.</p>
 *
 * <p>The actor (M2): when a player's own action broke a reactor component and so set the running core BEYOND_HOPE
 * ({@code TileReactorCore.componentBroken}, above 2000 C, inside his break session; no code path leaves that state),
 * the core keeps a {@link NeoForgeLaunchEvidence.BlockTicket} for him and the meltdown's block rows name him,
 * {@code ActorTexts.BLAST_BY_PLAYER}, while that very core is still loaded and he is online; the removal process the
 * meltdown starts gets the ticket handed on (it outlives the core block) and names him while he is online. Otherwise
 * (the shield ran out, a machine or no player broke the component, a command) the neutral cause
 * {@code draconicevolution:reactor_core}. Kills are never credited from a meltdown.</p>
 *
 * <p>Server thread only. Names no Draconic class: the hooks pass only vanilla types and cast {@code this}; the core's
 * state is read by its public field name. Every thread-local is restored in a finally block or cleared when read.</p>
 */
public final class DraconicMeltdownBlasts {
    public static final String REACTOR_LABEL = "draconicevolution:reactor_core";
    /** TileReactorCore$ReactorState's meltdown state (ordinal 6): no code path leaves it. */
    static final String BEYOND_HOPE = "BEYOND_HOPE";

    static final ExplosionRemovalAudit.Cause CAUSE = ExplosionRemovalAudit.Cause.neutral(
            ResourceLocation.fromNamespaceAndPath("draconicevolution", "reactor_core"));
    static final ExplosionRemovalAudit.Cause KABOOM = ExplosionRemovalAudit.Cause.neutral(
            ResourceLocation.fromNamespaceAndPath("draconicevolution", "explosion"));

    /** The meltdown a reactor core's updateCriticalState runs now on this thread. */
    private static final ThreadLocal<Open> CORE = new ThreadLocal<>();
    /** The tag an ExplosionHelper's finish() hands to the RemovalProcess it builds. */
    private static final ThreadLocal<Tag> HANDING = new ThreadLocal<>();
    /** M2: the componentBroken call running now on this thread (its core, and whether it was BEYOND_HOPE before). */
    private static final ThreadLocal<Breaking> BREAKING = new ThreadLocal<>();
    /** M2: each core's ticket from the player whose break set it BEYOND_HOPE. Weak keys; tickets hold the core weakly. */
    private static final Map<BlockEntity, NeoForgeLaunchEvidence.BlockTicket> TICKETS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private DraconicMeltdownBlasts() {
    }

    /** Where a meltdown's removals are listed: its level, its centre (the reactor core) and its cause. */
    public record Tag(Level level, BlockPos center, ExplosionRemovalAudit.Cause cause) {
        public Tag {
            center = center.immutable();
        }
    }

    private record Open(Tag tag, NeoForgeLaunchEvidence.BlockTicket ticket) {
    }

    private record Breaking(WeakReference<BlockEntity> core, boolean wasBeyondHope) {
    }

    // ----- TileReactorCore ------------------------------------------------------------------------------------------

    /**
     * TileReactorCore.componentBroken, at its start: notes the core and whether it was already BEYOND_HOPE (an
     * unreadable state counts as already: no ticket).
     */
    public static void componentBreaking(BlockEntity core) {
        if (core == null) {
            BREAKING.remove();
            return;
        }
        String state = reactorState(core);
        BREAKING.set(new Breaking(new WeakReference<>(core), state == null || BEYOND_HOPE.equals(state)));
    }

    /**
     * TileReactorCore.componentBroken, at its end: when this very call set the core BEYOND_HOPE, keeps the ticket of
     * the player whose own action this is ({@link NeoForgeLaunchEvidence#blockTicket}), or none.
     */
    public static void componentBroken(BlockEntity core) {
        Breaking breaking = BREAKING.get();
        BREAKING.remove();
        if (core == null || breaking == null || breaking.core().get() != core || breaking.wasBeyondHope()) return;
        if (!BEYOND_HOPE.equals(reactorState(core))) return;
        Optional<NeoForgeLaunchEvidence.BlockTicket> ticket = NeoForgeLaunchEvidence.blockTicket(core, REACTOR_LABEL);
        if (ticket.isPresent()) {
            TICKETS.put(core, ticket.get());
        } else {
            TICKETS.remove(core);
        }
    }

    /** TileReactorCore.updateCriticalState: the core's meltdown, open on this thread for its own calls. */
    public static <T> T criticalState(BlockEntity core, ExplosionRemovalAudit.Body<T> body) {
        if (core == null || !(core.getLevel() instanceof ServerLevel level)) return body.run();
        NeoForgeLaunchEvidence.BlockTicket ticket = TICKETS.get(core);
        // The ticket is for this meltdown only while the core is still BEYOND_HOPE (no pinned path leaves it).
        if (ticket != null && !BEYOND_HOPE.equals(reactorState(core))) ticket = null;
        Open open = new Open(new Tag(level, core.getBlockPos(), coreCause(ticket)), ticket);
        Open previous = CORE.get();
        CORE.set(open);
        try {
            return body.run();
        } finally {
            restore(CORE, previous);
        }
    }

    /** The core's own block removal right after the detonation: a row of the meltdown at the core. */
    public static <T> T coreRemoval(Level level, BlockPos position, ExplosionRemovalAudit.Body<T> removeBlock) {
        Open open = CORE.get();
        if (open == null || open.tag().level() != level) return removeBlock.run();
        Tag tag = open.tag();
        return ExplosionRemovalAudit.run(level, tag.center(), tag.cause(),
                () -> ExplosionRemovalAudit.around(level, position, removeBlock));
    }

    // ----- ProcessExplosion -----------------------------------------------------------------------------------------

    /** ProcessExplosion.detonate: inside a reactor's meltdown, one bracket for the lava it places. */
    public static <T> T detonate(ExplosionRemovalAudit.Body<T> body) {
        Open open = CORE.get();
        if (open == null) return body.run();
        Tag tag = open.tag();
        return ExplosionRemovalAudit.run(tag.level(), tag.center(), tag.cause(), body);
    }

    /** One lava placement of the detonation. */
    public static <T> T lava(Level level, BlockPos position, ExplosionRemovalAudit.Body<T> place) {
        return ExplosionRemovalAudit.around(level, position, place);
    }

    // ----- ExplosionHelper and its RemovalProcess -------------------------------------------------------------------

    /**
     * ExplosionHelper's constructor: the tag of the meltdown open on this thread for {@code level} (its cause handed on,
     * since the removal process outlives the core block), or, for a helper built outside a reactor, the kaboom tag
     * centred on its own start. Null for a null level or start.
     */
    public static Tag helperBuilt(ServerLevel level, BlockPos start) {
        if (level == null || start == null) return null;
        Open open = CORE.get();
        if (open != null && open.tag().level() == level) return new Tag(level, open.tag().center(), helperCause(open));
        return new Tag(level, start, KABOOM);
    }

    /** ExplosionHelper.finish: hands {@code tag} to the RemovalProcess it builds. */
    public static <T> T finishing(Tag tag, ExplosionRemovalAudit.Body<T> body) {
        Tag previous = HANDING.get();
        HANDING.set(tag);
        try {
            return body.run();
        } finally {
            restore(HANDING, previous);
        }
    }

    /** RemovalProcess's constructor: the tag its helper's finish() hands over now, or null. */
    public static Tag removalBuilt() {
        return HANDING.get();
    }

    /** RemovalProcess.updateProcess: one bracket per tick of removal. With no tag it runs untouched. */
    public static <T> T removalTick(Tag tag, ExplosionRemovalAudit.Body<T> body) {
        if (tag == null) return body.run();
        return ExplosionRemovalAudit.run(tag.level(), tag.center(), tag.cause(), body);
    }

    /** ExplosionHelper.removeBlock: one removal, by the chunk-section write or the level's removeBlock. */
    public static <T> T removeBlock(Tag tag, BlockPos position, ExplosionRemovalAudit.Body<T> removeBlock) {
        if (tag == null) return removeBlock.run();
        return ExplosionRemovalAudit.around(tag.level(), position, removeBlock);
    }

    // ----- causes ---------------------------------------------------------------------------------------------------

    /** The core's own cause: its breaker's ticket (alive while the core is), or neutral. */
    private static ExplosionRemovalAudit.Cause coreCause(NeoForgeLaunchEvidence.BlockTicket ticket) {
        return ticket == null ? CAUSE : ExplosionRemovalAudit.Cause.fromTicket(ticket.ticket());
    }

    /** The removal process's cause: the core's ticket handed on while it still holds, or neutral. */
    private static ExplosionRemovalAudit.Cause helperCause(Open core) {
        if (core.ticket() == null) return CAUSE;
        return core.ticket().handOn().map(ExplosionRemovalAudit.Cause::fromTicket).orElse(CAUSE);
    }

    /** The core's state name, read by its public field {@code reactorState} (a ManagedEnum), or null. Never throws. */
    public static String reactorState(BlockEntity core) {
        try {
            Object managed = core.getClass().getField("reactorState").get(core);
            if (managed == null) return null;
            Object state = managed.getClass().getMethod("get").invoke(managed);
            return state instanceof Enum<?> value ? value.name() : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return null;
        }
    }

    private static <V> void restore(ThreadLocal<V> local, V previous) {
        if (previous == null) {
            local.remove();
        } else {
            local.set(previous);
        }
    }
}
