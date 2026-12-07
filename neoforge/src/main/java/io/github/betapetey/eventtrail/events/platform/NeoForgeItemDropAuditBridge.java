package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemDropEvidence;
import io.github.betapetey.eventtrail.events.evidence.ForcedCloseDropAuditSession;
import io.github.betapetey.eventtrail.events.evidence.ItemDropAuditSession;
import io.github.betapetey.eventtrail.events.evidence.ItemDropEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.ScopedDropCustody;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * NeoForge 1.21.1 boundary for world-admitted player drops. One synchronous
 * server-thread operation owns each window: an explicit discard, a screen
 * close, a non-discard menu click, or the player's payload work.
 */
public final class NeoForgeItemDropAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final ThreadLocal<ActiveOperation> ACTIVE = new ThreadLocal<>();
    private static final Boundary INACTIVE = new Boundary(null);

    private NeoForgeItemDropAuditBridge() {
    }

    /** Captures the exact selected-stack quantity owned by a Q/drop-all packet. */
    public static Boundary beginKeyDiscard(ServerPlayer player, boolean dropAll) {
        if (player == null) return INACTIVE;
        ItemStack selected = player.getInventory().getSelected();
        if (selected.isEmpty()) return INACTIVE;
        int count = dropAll ? selected.getCount() : 1;
        return beginExplicitDiscard(player, selected.copyWithCount(count));
    }

    /**
     * Captures the exact slot/cursor quantity owned by a vanilla discard click. Any other click opens the player's
     * scoped drop window instead: a toss the click makes is kept only when the same item and components left the
     * player's inventory, cursor or vanilla crafting grid during the click.
     */
    public static Boundary beginMenuDiscard(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int slot,
            int button,
            ClickType clickType) {
        if (!isExplicitMenuDiscard(menu, slot, button, clickType)) {
            return beginScopedDrop(player, menu, PRODUCTION_CLOSE_IO);
        }
        ItemStack source;
        int count;
        if (clickType == ClickType.THROW) {
            source = menu.getSlot(slot).getItem();
            count = button == 0 ? 1 : source.getCount();
        } else {
            source = menu.getCarried();
            count = button == 0 ? source.getCount() : 1;
        }
        return source.isEmpty()
                ? INACTIVE
                : beginExplicitDiscard(player, source.copyWithCount(count));
    }

    /** Captures the exact client-supplied creative discard stack. */
    public static Boundary beginCreativeDiscard(ServerPlayer player, ItemStack stack) {
        return stack == null || stack.isEmpty()
                ? INACTIVE
                : beginExplicitDiscard(player, stack.copy());
    }

    /**
     * deathdrop-fix-01 (Owner 3:40 AM, 4:03 AM and 4:47 AM 11-28): opens the drop window of a close of the player's
     * open screen, whatever closes it: a death, a disconnect, a dimension change (Player.remove with CHANGED_DIMENSION,
     * the End exit included), a mod's or a command's close, or the player's own close. Vanilla tosses through
     * Player.drop whatever of the menu's leftovers (the carried stack and what the menu's removed() hands back) goes to
     * the ground: all of them when the player is not alive or has disconnected, and on a live close only what the
     * inventory cannot take. Each admitted toss the close itself makes is then one plain ITEM_DROP by that player,
     * through the same toss observation as an explicit discard (no cause, no new field, marker or wording); a toss
     * begun inside another toss is not the close's own. A close that puts everything back into the inventory tosses
     * nothing, so it writes nothing (and never asks the capture gate).
     *
     * <p>The actor is captured here, when the window opens: PlayerList.respawn and PlayerList.remove still hold this
     * object under its UUID when they remove it from its world, while a later check might not. A nested close of the
     * same player (Player.remove calls doCloseContainer) joins the outer window. Another operation already active
     * (an explicit discard) follows the nesting rule when every leftover falls (the player is not alive or has
     * disconnected): it is rejected. A live close inside it is left to that operation's own rules, as before. Nothing
     * opens in either case. An open scoped window (a non-discard click or a payload task) is not such an operation: it
     * is stepped aside first, which ends it with nothing written, and the close then opens its own window and writes
     * only its own rows.</p>
     */
    public static Boundary beginForcedCloseDrop(ServerPlayer player) {
        return beginForcedCloseDrop(player, PRODUCTION_CLOSE_IO);
    }

    /** Test seam for {@link #beginForcedCloseDrop(ServerPlayer)}: the capture gate and the row writer. */
    static Boundary beginForcedCloseDrop(ServerPlayer player, ForcedCloseIo io) {
        if (player == null || io == null) return INACTIVE;
        ActiveOperation existing = ACTIVE.get();
        existing = stepAside(existing);
        if (existing != null) {
            if (existing.forcedClose() && existing.player == player) {
                return INACTIVE; // joins the outer window, which owns every toss until it ends
            }
            if (allLeftoversFall(player)) existing.rejectNested();
            return INACTIVE;
        }

        try {
            if (!(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()
                    || !EventTrailConfig.TRACK_ITEM_DROPS.get()) {
                return INACTIVE;
            }

            Optional<ActorProvenance> actor = NeoForgePlayerProvenance.capture(
                    player,
                    ActorProvenance.Causality.DIRECT,
                    null);
            if (actor.isEmpty()) {
                return INACTIVE;
            }

            ForcedCloseDropAuditSession closeSession = new ForcedCloseDropAuditSession(
                    System.currentTimeMillis(),
                    actor.get(),
                    level.dimension().location());
            return activate(new ActiveOperation(player, level, null, closeSession, io));
        } catch (RuntimeException | LinkageError failure) {
            ACTIVE.remove();
            logFailure("begin forced-close item drop", failure);
            return INACTIVE;
        }
    }

    /**
     * Vanilla's test in AbstractContainerMenu.removed and clearContainer: a player that is not alive (dead, or removed
     * from its world for a dimension change) or has disconnected gets every leftover dropped instead of returned.
     */
    public static boolean allLeftoversFall(ServerPlayer player) {
        return player != null && (!player.isAlive() || player.hasDisconnected());
    }

    private static Boundary beginExplicitDiscard(
            ServerPlayer player,
            ItemStack expectedStack) {
        ActiveOperation existing = ACTIVE.get();
        existing = stepAside(existing);
        if (existing != null) {
            existing.rejectNested();
            return INACTIVE;
        }

        try {
            if (player == null
                    || !(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()
                    || !EventTrailConfig.TRACK_ITEM_DROPS.get()
                    || !EventTrailManager.getInstance().admitCapture()) {
                return INACTIVE;
            }

            Optional<ActorProvenance> actor = NeoForgePlayerProvenance.capture(
                    player,
                    ActorProvenance.Causality.DIRECT,
                    null);
            if (actor.isEmpty()) {
                return INACTIVE;
            }

            ItemDropAuditSession session = new ItemDropAuditSession(
                    System.currentTimeMillis(),
                    actor.get(),
                    level.dimension().location(),
                    expectedStack);
            return activate(new ActiveOperation(player, level, session, null, null));
        } catch (RuntimeException | LinkageError failure) {
            ACTIVE.remove();
            logFailure("begin explicit item discard", failure);
            return INACTIVE;
        }
    }

    /**
     * Opens the scoped drop window of a player's own non-discard menu click or PAYLOAD task. It opens only when no
     * operation is active on this thread (an active one is left exactly as it is: never rejected, never joined), the
     * menu is the player's open menu, on the server thread, with drop tracking on, outside any command, and for a
     * listed real player. The custody snapshot is taken here; the window opens through the forced-close begin with a
     * scoped holder, so at the end a toss is kept only when custody pays for it.
     */
    static Boundary beginScopedDrop(ServerPlayer player, AbstractContainerMenu menu, ForcedCloseIo io) {
        if (ACTIVE.get() != null || player == null || menu == null || menu != player.containerMenu || io == null) {
            return INACTIVE;
        }
        try {
            if (!(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()
                    || !EventTrailConfig.TRACK_ITEM_DROPS.get()
                    || CommandPresence.inCommand()
                    || NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null).isEmpty()) {
                return INACTIVE;
            }
            return beginForcedCloseDrop(player, new ScopedDropIo(menu, possession(player, menu), io));
        } catch (RuntimeException | LinkageError failure) {
            ACTIVE.remove();
            logFailure("begin scoped item drop", failure);
            return INACTIVE;
        }
    }

    /**
     * Ends an open scoped window so that an explicit discard or a close can open its own window: the scoped session
     * is aborted with nothing written and the thread's operation is cleared. Returns null in that case, otherwise the
     * operation unchanged.
     */
    private static ActiveOperation stepAside(ActiveOperation existing) {
        if (existing != null && existing.closeIo instanceof ScopedDropIo) {
            existing.abortSession();
            ACTIVE.remove();
            return null;
        }
        return existing;
    }

    private static ScopedDropCustody.Snapshot possession(ServerPlayer player, AbstractContainerMenu menu) {
        Inventory inventory = player.getInventory();
        List<ItemStack> stacks = new ArrayList<>();
        for (int index = 0; index < inventory.getContainerSize(); index++) {
            stacks.add(inventory.getItem(index));
        }
        stacks.add(menu.getCarried());
        Set<TransientCraftingContainer> grids = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Slot slot : menu.slots) {
            if (slot.container.getClass() == TransientCraftingContainer.class) {
                TransientCraftingContainer grid = (TransientCraftingContainer) slot.container;
                if (grids.add(grid)) {
                    for (int index = 0; index < grid.getContainerSize(); index++) {
                        stacks.add(grid.getItem(index));
                    }
                }
            }
        }
        return ScopedDropCustody.snapshot(stacks);
    }

    /** Brackets the task only when it executes in the owning player's PAYLOAD scope. */
    public static Runnable payloadDrops(Runnable task) {
        if (task == null) return null;
        return () -> {
            ServerPlayer player = PlayerActionScopes.launchActor(EnumSet.of(PlayerActionScopeRules.Kind.PAYLOAD));
            if (player == null) {
                task.run();
                return;
            }
            Boundary boundary = beginScopedDrop(player, player.containerMenu, PRODUCTION_CLOSE_IO);
            boolean completedNormally = false;
            try {
                task.run();
                completedNormally = true;
            } finally {
                if (completedNormally) {
                    finish(boundary);
                } else {
                    abort(boundary);
                }
            }
        };
    }

    /** Brackets value-returning work in the same way as {@link #payloadDrops(Runnable)}. */
    public static <T> Supplier<T> payloadDrops(Supplier<T> task) {
        if (task == null) return null;
        return () -> {
            ServerPlayer player = PlayerActionScopes.launchActor(EnumSet.of(PlayerActionScopeRules.Kind.PAYLOAD));
            if (player == null) return task.get();
            Boundary boundary = beginScopedDrop(player, player.containerMenu, PRODUCTION_CLOSE_IO);
            boolean completedNormally = false;
            try {
                T result = task.get();
                completedNormally = true;
                return result;
            } finally {
                if (completedNormally) {
                    finish(boundary);
                } else {
                    abort(boundary);
                }
            }
        };
    }

    /**
     * The one place ACTIVE is set (both begins return its result straight away). The boundary is built before ACTIVE
     * is set, so nothing that can fail lies between setting ACTIVE and handing out the only object that ends it.
     * Otherwise a failure there would leave ACTIVE set with no boundary, and every later operation on this thread would
     * be rejected as nested.
     */
    private static Boundary activate(ActiveOperation operation) {
        Boundary boundary = new Boundary(operation);
        ACTIVE.set(operation);
        return boundary;
    }

    /** Correlates the exact pre-hook candidate before a listener can mutate it. */
    public static void observeTossCandidate(
            net.minecraft.world.entity.player.Player player,
            ItemStack candidateStack) {
        ActiveOperation operation = ACTIVE.get();
        if (operation == null) return;

        try {
            ActorProvenance candidateActor = player == operation.player ? operation.actor() : null;
            if (operation.forcedClose()) {
                if (operation.closeIo instanceof ScopedDropIo && CommandPresence.inCommand()) {
                    candidateActor = null;
                }
                operation.closeSession.acceptCandidate(candidateActor, candidateStack);
            } else {
                operation.session.acceptCandidate(candidateActor, candidateStack);
            }
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("correlate item-discard candidate", failure);
        }
    }

    /**
     * Observes CommonHooks only after its toss hook and addFreshEntity call
     * return. A non-null entity is still rejected unless the exact instance is
     * registered in the operation's ServerLevel.
     * FU-417: every returned toss is first offered to the pickup bridge, which marks it only while a command runs
     * (/give's overflow), so the player's pickup of it writes no row. A command's toss opens no operation here, so it
     * writes no drop row either (neither /give's overflow nor its short-lived pickup-animation item).
     */
    public static void observeTossResult(net.minecraft.world.entity.player.Player player, ItemEntity entity) {
        NeoForgeItemPickupAuditBridge.observeCommandToss(entity);
        ActiveOperation operation = ACTIVE.get();
        if (operation == null) return;

        try {
            boolean actorMatches = player == operation.player;
            boolean admitted = actorMatches
                    && entity != null
                    && entity.level() == operation.level
                    && entity.isAddedToLevel()
                    && !entity.isRemoved()
                    && operation.level.getEntity(entity.getUUID()) == entity;
            ActorProvenance observedActor = actorMatches ? operation.actor() : null;
            UUID entityId = entity == null ? null : entity.getUUID();
            ResourceLocation dimension = entity == null ? null : entity.level().dimension().location();
            BlockPos position = entity == null ? null : entity.blockPosition();
            ItemStack admittedStack = entity == null ? ItemStack.EMPTY : entity.getItem();
            if (operation.forcedClose()) {
                operation.closeSession.observe(
                        observedActor, entityId, dimension, position, admittedStack, admitted);
            } else {
                operation.session.observe(
                        observedActor, entityId, dimension, position, admittedStack, admitted);
            }
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("observe admitted item discard", failure);
        }
    }

    /**
     * fu324-dropwin-01: CommonHooks threw for this toss, so there is no result to observe. A drop window closes the
     * toss's open candidate (refused and counted) so its later tosses are not taken for tosses nested inside it. An
     * explicit discard is left to its own rules, as before (its one candidate never gets an observation).
     */
    public static void observeTossFailure(net.minecraft.world.entity.player.Player player) {
        ActiveOperation operation = ACTIVE.get();
        if (operation == null || !operation.forcedClose()) return;

        try {
            operation.closeSession.tossFailed();
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("close a failed item toss", failure);
        }
    }

    /** Finishes only after the enclosing packet/menu operation returns normally. */
    public static void finish(Boundary boundary) {
        ActiveOperation operation = boundary == null ? null : boundary.operation;
        if (operation == null) return;

        try {
            if (ACTIVE.get() != operation) {
                operation.abortSession();
                return;
            }
            if (operation.closeIo instanceof ScopedDropIo scoped) {
                finishScopedDrop(operation, scoped);
                return;
            }
            if (operation.forcedClose()) {
                finishForcedClose(operation);
                return;
            }
            boolean succeeded = operation.player.level() == operation.level
                    && operation.level.getServer().isSameThread()
                    && EventTrailManager.getInstance().admitCapture();
            ItemDropAuditSession.Completion completion = operation.session.complete(
                    succeeded,
                    operation.session.actor(),
                    operation.level.dimension().location());

            ACTIVE.remove();
            completion.evidence().ifPresent(evidence -> EventTrailManager.getInstance().log(
                    ItemDropEvidenceNormalizer.toAuditRecord(
                            evidence,
                            EventTrailManager.getInstance().canAcceptAuditWrite())));
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("finalize admitted item discard", failure);
        } finally {
            if (ACTIVE.get() == operation) {
                ACTIVE.remove();
            }
        }
    }

    /**
     * One plain drop row per admitted toss of the window, in toss order, written after ACTIVE is cleared. The capture
     * gate is asked once, and only when the window holds a drop, so a close that tossed nothing is never counted.
     */
    private static void finishForcedClose(ActiveOperation operation) {
        boolean succeeded = operation.player.level() == operation.level
                && operation.level.getServer().isSameThread()
                && (!operation.closeSession.hasEvidence() || operation.closeIo.admitCapture());
        ForcedCloseDropAuditSession.Completion completion = operation.closeSession.complete(
                succeeded,
                operation.closeSession.actor(),
                operation.level.dimension().location());

        ACTIVE.remove();
        for (CommittedItemDropEvidence evidence : completion.evidence()) {
            operation.closeIo.write(evidence);
        }
    }

    private static void finishScopedDrop(ActiveOperation operation, ScopedDropIo scoped) {
        boolean completedNormally = operation.player.level() == operation.level
                && operation.level.getServer().isSameThread()
                && operation.player.containerMenu == scoped.menu;
        ForcedCloseDropAuditSession.Completion completion = operation.closeSession.complete(
                completedNormally,
                operation.closeSession.actor(),
                operation.level.dimension().location());
        ACTIVE.remove();
        if (completion.evidence().isEmpty()) return;

        ScopedDropCustody.Decision decision = ScopedDropCustody.decide(
                scoped.before, possession(operation.player, scoped.menu), completion.evidence());
        if (decision.kept().isEmpty() || !scoped.admitCapture()) return;
        for (CommittedItemDropEvidence evidence : decision.kept()) {
            scoped.write(evidence);
        }
    }

    /** Expires an input operation whose enclosing call did not return normally. */
    public static void abort(Boundary boundary) {
        ActiveOperation operation = boundary == null ? null : boundary.operation;
        if (operation == null) return;
        try {
            operation.abortSession();
        } catch (RuntimeException | LinkageError failure) {
            logFailure("abort item discard", failure);
        } finally {
            if (ACTIVE.get() == operation) {
                ACTIVE.remove();
            }
        }
    }

    /** Mirrors the two vanilla menu branches that explicitly discard items. */
    public static boolean isExplicitMenuDiscard(
            AbstractContainerMenu menu,
            int slot,
            int button,
            ClickType clickType) {
        if (menu == null || clickType == null || (button != 0 && button != 1)) {
            return false;
        }
        if (clickType == ClickType.THROW) {
            return slot >= 0
                    && slot < menu.slots.size()
                    && menu.getCarried().isEmpty();
        }
        return slot == -999
                && (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE)
                && !menu.getCarried().isEmpty();
    }

    private static void logFailure(String phase, Throwable failure) {
        LOGGER.error("Could not {} ({})", phase, EventTrailDiagnostics.safeFailureSummary(failure));
    }

    /** Opaque token bound to one exact synchronous player-input operation. */
    public static final class Boundary {
        private final ActiveOperation operation;

        private Boundary(ActiveOperation operation) {
            this.operation = operation;
        }
    }

    /** deathdrop-fix-01: the forced-close window's capture gate and row writer (a test seam; production below). */
    interface ForcedCloseIo {
        /** The capture gate, asked once when a window that holds a drop ends. */
        boolean admitCapture();

        /** Writes one plain ITEM_DROP row for one admitted toss. */
        void write(CommittedItemDropEvidence evidence);
    }

    private static final ForcedCloseIo PRODUCTION_CLOSE_IO = new ForcedCloseIo() {
        @Override
        public boolean admitCapture() {
            return EventTrailManager.getInstance().admitCapture();
        }

        @Override
        public void write(CommittedItemDropEvidence evidence) {
            EventTrailManager.getInstance().log(ItemDropEvidenceNormalizer.toAuditRecord(
                    evidence,
                    EventTrailManager.getInstance().canAcceptAuditWrite()));
        }
    };

    /**
     * The scoped window's holder: the menu that must still be open when the window ends, the custody snapshot taken
     * when it opened, and the capture gate and row writer every kept toss is handed to.
     */
    private static final class ScopedDropIo implements ForcedCloseIo {
        private final AbstractContainerMenu menu;
        private final ScopedDropCustody.Snapshot before;
        private final ForcedCloseIo delegate;

        private ScopedDropIo(AbstractContainerMenu menu, ScopedDropCustody.Snapshot before, ForcedCloseIo delegate) {
            this.menu = menu;
            this.before = before;
            this.delegate = delegate;
        }

        @Override
        public boolean admitCapture() {
            return delegate.admitCapture();
        }

        @Override
        public void write(CommittedItemDropEvidence evidence) {
            delegate.write(evidence);
        }
    }

    /**
     * One active operation: an explicit discard for one expected stack, or a screen close or scoped window with any
     * number of tosses. Exactly one session is set.
     */
    private record ActiveOperation(
            ServerPlayer player,
            ServerLevel level,
            ItemDropAuditSession session,
            ForcedCloseDropAuditSession closeSession,
            ForcedCloseIo closeIo) {
        private boolean forcedClose() {
            return closeSession != null;
        }

        private ActorProvenance actor() {
            return forcedClose() ? closeSession.actor() : session.actor();
        }

        private void rejectNested() {
            if (forcedClose()) {
                closeSession.rejectNestedOperation();
            } else {
                session.rejectNestedOperation();
            }
        }

        private void abortSession() {
            if (forcedClose()) {
                closeSession.abort();
            } else {
                session.abort();
            }
        }
    }
}
