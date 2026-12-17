package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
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
import net.minecraft.world.entity.player.Player;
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
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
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
    private static final int TWILIGHT_RESULT_SLOT = 1;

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
     * player's inventory, cursor or vanilla crafting grid during the click. The one narrow exception is a QUICK_MOVE
     * of slot 1: the exact entity a hooked native result spill returns (only Twilight Forest's Uncrafting Table
     * supplies one, through {@link #twilightResultSpill}), proved there by identity, matching stack and world
     * admission, is kept once without such a loss, and never spends custody that belongs to another toss.
     */
    public static Boundary beginMenuDiscard(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int slot,
            int button,
            ClickType clickType) {
        if (!isExplicitMenuDiscard(menu, slot, button, clickType)) {
            return beginScopedDrop(player, menu, PRODUCTION_CLOSE_IO,
                    clickType == ClickType.QUICK_MOVE && slot == TWILIGHT_RESULT_SLOT);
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
     * scoped holder, so at the end a toss is kept only when custody pays for it. The one narrow exception is the
     * slot-1 QUICK_MOVE window {@link #beginMenuDiscard} opens: there the exact result entity proved by
     * {@link #twilightResultSpill} is kept once without custody, and any other observation of that same entity
     * instance is never credited again.
     */
    static Boundary beginScopedDrop(ServerPlayer player, AbstractContainerMenu menu, ForcedCloseIo io) {
        return beginScopedDrop(player, menu, io, false);
    }

    private static Boundary beginScopedDrop(
            ServerPlayer player, AbstractContainerMenu menu, ForcedCloseIo io, boolean resultQuickMove) {
        if (ACTIVE.get() != null || player == null || menu == null || menu != player.containerMenu || io == null) {
            return INACTIVE;
        }
        try {
            long commandEntries = resultQuickMove ? CommandEntryCount.count() : 0;
            if (!(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()
                    || !EventTrailConfig.TRACK_ITEM_DROPS.get()
                    || CommandPresence.inCommand()
                    || NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null).isEmpty()) {
                return INACTIVE;
            }
            Slot resultSlot = resultQuickMove && menu.slots.size() > TWILIGHT_RESULT_SLOT
                    ? menu.getSlot(TWILIGHT_RESULT_SLOT) : null;
            return beginForcedCloseDrop(player,
                    new ScopedDropIo(menu, possession(player, menu), io, resultSlot, commandEntries));
        } catch (RuntimeException | LinkageError failure) {
            ACTIVE.remove();
            logFailure("begin scoped item drop", failure);
            return INACTIVE;
        }
    }

    /**
     * Twilight Forest calls this at the result-only tail of quickMoveStack, after the inventory accepted part
     * of the result and Slot.onTake committed the craft. The ordinary toss observer still establishes admission.
     * A failure of EventTrail's own work is logged and the native result is returned; the native call runs at most
     * once, and its own failure passes on unchanged.
     */
    public static ItemEntity twilightResultSpill(
            AbstractContainerMenu menu, Player player, ItemStack residual, Supplier<ItemEntity> original) {
        NativeSpill call = new NativeSpill(original);
        ActiveOperation operation = ACTIVE.get();
        try {
            return resultSpill(menu, player, residual, operation, call);
        } catch (RuntimeException | LinkageError failure) {
            if (failure == call.failure) throw failure;
            if (operation != null) operation.abortSession();
            logFailure("observe Twilight Forest result spill", failure);
            return call.get();
        }
    }

    private static ItemEntity resultSpill(
            AbstractContainerMenu menu, Player player, ItemStack residual, ActiveOperation operation,
            NativeSpill original) {
        if (residual.isEmpty() || !(player instanceof ServerPlayer serverPlayer)
                || serverPlayer.containerMenu != menu) {
            return original.get();
        }
        if (operation == null) {
            // A command at entry could not open a drop window. Count an actual spill from that refused action.
            boolean commandAtEntry = CommandPresence.inCommand()
                    && EventTrailConfig.TRACK_ITEM_DROPS.get()
                    && NeoForgePlayerProvenance.isAdmittedPlayer(serverPlayer);
            if (!commandAtEntry) return original.get();
            ItemStack expected = residual.copy();
            ItemEntity entity = original.get();
            if (serverPlayer.level() instanceof ServerLevel level
                    && worldAdmitted(level, entity) && ItemStack.matches(expected, entity.getItem())) {
                commandResultGap();
            }
            return entity;
        }
        if (operation.player != serverPlayer || !(operation.closeIo instanceof ScopedDropIo scoped)
                || scoped.menu != menu || !scoped.isResultClick() || scoped.spill != null) {
            return original.get();
        }

        ResultSpill spill = new ResultSpill(residual);
        scoped.spill = spill;
        ItemEntity entity;
        try {
            entity = original.get();
        } finally {
            scoped.spill = null;
        }
        if (ACTIVE.get() == operation && spill.admitted != null) {
            boolean proved = entity == spill.admitted && spill.matchedAtAdmission
                    && worldAdmitted(operation.level, entity) && ItemStack.matches(spill.expected, entity.getItem());
            scoped.resultAdmitted |= proved;
            scoped.resultCommand |= spill.commandObserved || CommandPresence.inCommand();
            if (proved && spill.evidenceIndex >= 0) scoped.nativeTosses.put(spill.evidenceIndex, entity);
        }
        return entity;
    }

    private static boolean worldAdmitted(ServerLevel level, ItemEntity entity) {
        return entity != null && entity.level() == level && entity.isAddedToLevel() && !entity.isRemoved()
                && level.getEntity(entity.getUUID()) == entity;
    }

    private static void commandResultGap() {
        RecordingGaps.drop(AdapterKey.TWILIGHT_FOREST, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                "command-during-result-spill");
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
            Player player,
            ItemStack candidateStack) {
        ActiveOperation operation = ACTIVE.get();
        if (operation == null) return;

        try {
            ActorProvenance candidateActor = player == operation.player ? operation.actor() : null;
            if (operation.forcedClose()) {
                if (operation.closeIo instanceof ScopedDropIo scoped) {
                    if (scoped.spill != null) scoped.spill.beginToss(player, operation.player, candidateStack);
                    if (CommandPresence.inCommand()) candidateActor = null;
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
    public static void observeTossResult(Player player, ItemEntity entity) {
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
                boolean recorded = operation.closeSession.observe(
                        observedActor, entityId, dimension, position, admittedStack, admitted);
                if (operation.closeIo instanceof ScopedDropIo scoped && scoped.resultSlot != null) {
                    int evidenceIndex = recorded ? scoped.evidenceCount++ : -1;
                    if (evidenceIndex >= 0) {
                        // The exact instance behind each recorded index, so a repeat of a proved result is found.
                        if (scoped.observedEntities == null) scoped.observedEntities = new HashMap<>();
                        scoped.observedEntities.put(evidenceIndex, entity);
                    }
                    if (scoped.spill != null
                            && scoped.spill.endToss(admitted ? entity : null, admittedStack, evidenceIndex)
                            && evidenceIndex >= 0) {
                        // Reserve this observation before the native call returns. It must never spend generic custody.
                        if (scoped.nativeTosses == null) scoped.nativeTosses = new HashMap<>();
                        scoped.nativeTosses.put(evidenceIndex, null);
                    }
                }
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
    public static void observeTossFailure(Player player) {
        ActiveOperation operation = ACTIVE.get();
        if (operation == null || !operation.forcedClose()) return;

        try {
            operation.closeSession.tossFailed();
            if (operation.closeIo instanceof ScopedDropIo scoped && scoped.spill != null) {
                scoped.spill.endToss(null, ItemStack.EMPTY, -1);
            }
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
        boolean commandDuringResult = scoped.resultSlot != null
                && (scoped.resultCommand || CommandPresence.inCommand()
                        || CommandEntryCount.count() != scoped.commandEntries);
        if (scoped.resultAdmitted && commandDuringResult) commandResultGap();
        if (completion.evidence().isEmpty()) return;

        List<CommittedItemDropEvidence> kept = reconcileScopedDrop(
                scoped, possession(operation.player, scoped.menu), completion.evidence(), commandDuringResult);
        if (kept.isEmpty() || !scoped.admitCapture()) return;
        for (CommittedItemDropEvidence evidence : kept) {
            scoped.write(evidence);
        }
    }

    private static List<CommittedItemDropEvidence> reconcileScopedDrop(
            ScopedDropIo scoped, ScopedDropCustody.Snapshot after, List<CommittedItemDropEvidence> tosses,
            boolean commandDuringResult) {
        if (scoped.nativeTosses == null) {
            return ScopedDropCustody.decide(scoped.before, after, tosses).kept();
        }

        // Split by observation index, because a UUID or an equal stack is not proof of the source call.
        // Even a refused native result cannot spend custody that belongs to a different toss.
        // Another observation that returned the very instance of a proved result (identity, never an equal stack)
        // is that one entity again: it never enters generic custody, so only the native observation can keep it.
        Set<ItemEntity> provedResults = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ItemEntity result : scoped.nativeTosses.values()) {
            if (result != null) provedResults.add(result);
        }
        List<CommittedItemDropEvidence> generic = new ArrayList<>();
        for (int index = 0; index < tosses.size(); index++) {
            if (scoped.nativeTosses.containsKey(index)) continue;
            ItemEntity observed = scoped.observedEntities == null ? null : scoped.observedEntities.get(index);
            if (observed != null && provedResults.contains(observed)) continue;
            generic.add(tosses.get(index));
        }
        Set<CommittedItemDropEvidence> custody = Collections.newSetFromMap(new IdentityHashMap<>());
        custody.addAll(ScopedDropCustody.decide(scoped.before, after, generic).kept());
        Set<ItemEntity> resultEntities = Collections.newSetFromMap(new IdentityHashMap<>());
        List<CommittedItemDropEvidence> kept = new ArrayList<>();
        for (int index = 0; index < tosses.size(); index++) {
            CommittedItemDropEvidence toss = tosses.get(index);
            ItemEntity result = scoped.nativeTosses.get(index);
            if (custody.contains(toss) || (!commandDuringResult && result != null && resultEntities.add(result))) {
                kept.add(toss);
            }
        }
        return kept;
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
        private final Slot resultSlot;
        private final long commandEntries;

        private int evidenceCount;
        private ResultSpill spill;
        private Map<Integer, ItemEntity> nativeTosses;
        private Map<Integer, ItemEntity> observedEntities;
        private boolean resultAdmitted;
        private boolean resultCommand;

        private ScopedDropIo(
                AbstractContainerMenu menu, ScopedDropCustody.Snapshot before, ForcedCloseIo delegate,
                Slot resultSlot, long commandEntries) {
            this.menu = menu;
            this.before = before;
            this.delegate = delegate;
            this.resultSlot = resultSlot;
            this.commandEntries = commandEntries;
        }

        private boolean isResultClick() {
            return resultSlot != null && menu.slots.size() > TWILIGHT_RESULT_SLOT
                    && menu.getSlot(TWILIGHT_RESULT_SLOT) == resultSlot;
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

    /** The native spill call, made at most once. Its own failure is kept so that it passes on unchanged. */
    private static final class NativeSpill {
        private final Supplier<ItemEntity> original;
        private boolean called;
        private ItemEntity result;
        private Throwable failure;

        private NativeSpill(Supplier<ItemEntity> original) {
            this.original = original;
        }

        private ItemEntity get() {
            if (!called) {
                called = true;
                try {
                    result = original.get();
                } catch (RuntimeException | Error thrown) {
                    failure = thrown;
                    throw thrown;
                }
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            return result;
        }
    }

    /** The first direct toss reached by this one native invocation, with its pre-listener stack. */
    private static final class ResultSpill {
        private final ItemStack source;
        private final ItemStack expected;
        private boolean entered;
        private boolean ownCandidate;
        private int depth;
        private ItemEntity admitted;
        private boolean matchedAtCandidate;
        private boolean matchedAtAdmission;
        private boolean commandObserved;
        private int evidenceIndex = -1;

        private ResultSpill(ItemStack source) {
            this.source = source;
            this.expected = source.copy();
            this.commandObserved = CommandPresence.inCommand();
        }

        private void beginToss(Player actor, Player owner, ItemStack stack) {
            depth++;
            if (!entered) {
                entered = true;
                ownCandidate = actor == owner && stack == source;
                matchedAtCandidate = ownCandidate && ItemStack.matches(expected, stack);
            }
        }

        private boolean endToss(ItemEntity entity, ItemStack stack, int index) {
            if (depth == 0 || --depth != 0 || !ownCandidate) return false;
            ownCandidate = false;
            admitted = entity;
            matchedAtAdmission = matchedAtCandidate && entity != null && ItemStack.matches(expected, stack);
            commandObserved |= CommandPresence.inCommand();
            evidenceIndex = index;
            return true;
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
