package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker.ActionToken;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker.RobitDropRoute;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker.RobitDropScope;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemDropEvidence;
import io.github.betapetey.eventtrail.events.evidence.ForcedCloseDropAuditSession;
import io.github.betapetey.eventtrail.events.evidence.ItemDropAuditSession;
import io.github.betapetey.eventtrail.events.evidence.ItemDropEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.ScopedDropCustody;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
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
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.common.CommonHooks;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * NeoForge 1.21.1 boundary for world-admitted player drops. One synchronous
 * server-thread operation owns each window: an explicit discard, a screen
 * close, a non-discard menu click, or the player's payload work.
 */
public final class NeoForgeItemDropAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final ThreadLocal<ActiveOperation> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<RollingMillDelivery> MILL_DELIVERY = new ThreadLocal<>();
    private static final ThreadLocal<CannonBoatThrow> ACTIVE_CANNON_BOAT_THROW = new ThreadLocal<>();
    private static final Boundary INACTIVE = new Boundary(null);
    private static final int TWILIGHT_RESULT_SLOT = 1;
    private static final StackWalker DROP_CALLER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String ROBIT_MENU_PACKAGE = "mekanism.common.inventory.container.entity.robit.";
    private static final String ROBIT_CRAFTING = ROBIT_MENU_PACKAGE + "CraftingRobitContainer";

    private NeoForgeItemDropAuditBridge() {
    }

    /** Packet-owned native THROW proof, used even when ground drop logging is disabled. */
    public static CannonBoatThrow beginCannonBoatThrow(
            ServerPlayer player, AbstractContainerMenu menu, int slot, int button) {
        CannonBoatThrow enclosing = ACTIVE_CANNON_BOAT_THROW.get();
        if (enclosing != null) {
            enclosing.invalid = true;
            return null;
        }
        var proof = new CannonBoatThrow(player, player.serverLevel(), menu, slot, button);
        ACTIVE_CANNON_BOAT_THROW.set(proof);
        return proof;
    }

    /**
     * Observes only the THROW branch's use of the exact result of its native Slot.safeTake: for the drop row of any
     * screen's cell, and for a Cannon Boat's own proof.
     */
    public static ItemEntity cannonBoatThrow(AbstractContainerMenu menu, int slot, int button,
            Player player, ItemStack extracted, Supplier<ItemEntity> original) {
        takenForTheThrow(menu, slot, button, player, extracted);
        CannonBoatThrow proof = ACTIVE_CANNON_BOAT_THROW.get();
        if (proof == null || !proof.matches(menu, slot, button, player)) return original.get();
        if (proof.seen) {
            proof.invalid = true;
            return original.get();
        }
        proof.seen = true;
        proof.nativeStack = extracted;
        try {
            if (!extracted.isEmpty()) {
                proof.item = InventoryItemIdentity.of(extracted);
                proof.removed = extracted.getCount();
            }
        } catch (RuntimeException | LinkageError failure) {
            proof.invalid = true;
            logFailure("read native cannon boat extraction", failure);
        }
        try {
            ItemEntity result = original.get();
            if (proof.nativeObserved && proof.tossDepth == 0 && result == proof.nativeResult) {
                proof.completed = result;
            }
            return result;
        } finally {
            proof.nativeStack = null;
        }
    }

    private static void takenForTheThrow(
            AbstractContainerMenu menu, int slot, int button, Player player, ItemStack extracted) {
        ActiveOperation operation = ACTIVE.get();
        ThrownCell cell = operation == null ? null : operation.thrownCell;
        if (cell == null || operation.player != player || cell.menu != menu || cell.slot != slot
                || cell.button != button) return;
        try {
            operation.session.takenFromTheCell(extracted, cell.shown);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("read the thrown stack", failure);
        }
    }

    /** Consumes the same packet's proof once and rechecks the admitted entity in the live level. */
    public static Optional<CannonBoatToss> finishCannonBoatThrow(CannonBoatThrow proof, boolean succeeded) {
        if (proof == null || ACTIVE_CANNON_BOAT_THROW.get() != proof) return Optional.empty();
        ACTIVE_CANNON_BOAT_THROW.remove();
        if (!succeeded || proof.invalid || proof.item == null || proof.completed == null) return Optional.empty();
        try {
            int admitted = proof.admittedCount(proof.completed);
            if (admitted == 0 || admitted != proof.admittedAtReturn) return Optional.empty();
            return Optional.of(new CannonBoatToss(proof.item, proof.removed, admitted));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("verify admitted cannon boat toss", failure);
            return Optional.empty();
        }
    }

    public record CannonBoatToss(InventoryItemIdentity item, int removedCount, int admittedCount) {}

    public static final class CannonBoatThrow {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final AbstractContainerMenu menu;
        private final int slot;
        private final int button;
        private boolean seen;
        private boolean invalid;
        private ItemStack nativeStack;
        private InventoryItemIdentity item;
        private int removed;
        private int tossDepth;
        private boolean nativeObserved;
        private ItemEntity nativeResult;
        private ItemEntity completed;
        private int admittedAtReturn;

        private CannonBoatThrow(ServerPlayer player, ServerLevel level, AbstractContainerMenu menu, int slot, int button) {
            this.player = player;
            this.level = level;
            this.menu = menu;
            this.slot = slot;
            this.button = button;
        }

        private boolean matches(AbstractContainerMenu actualMenu, int actualSlot, int actualButton, Player actor) {
            return player == actor && menu == actualMenu && slot == actualSlot && button == actualButton;
        }

        private void candidate(Player actor, ItemStack stack) {
            if (nativeStack == null || ++tossDepth != 1) return;
            if (nativeObserved || actor != player || stack != nativeStack) invalid = true;
            else nativeObserved = true;
        }

        private void returned(Player actor, ItemEntity entity) {
            if (nativeStack == null || tossDepth <= 0) return;
            if (--tossDepth == 0) {
                if (actor != player || !nativeObserved) {
                    invalid = true;
                    return;
                }
                nativeResult = entity;
                try {
                    admittedAtReturn = admittedCount(entity);
                } catch (RuntimeException | LinkageError failure) {
                    invalid = true;
                    logFailure("capture admitted cannon boat toss", failure);
                }
            }
        }

        private int admittedCount(ItemEntity entity) {
            if (item == null || entity == null || entity.level() != level || !entity.isAddedToLevel()
                    || entity.isRemoved() || level.getEntity(entity.getUUID()) != entity) return 0;
            ItemStack stack = entity.getItem();
            return stack != null && !stack.isEmpty() && stack.getCount() <= removed
                    && item.equals(InventoryItemIdentity.of(stack)) ? stack.getCount() : 0;
        }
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
        return beginMenuDiscard(player, menu, slot, button, clickType, null);
    }

    public static Boundary beginMenuDiscard(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int slot,
            int button,
            ClickType clickType,
            ActionToken action) {
        if (player != null && isRobitMenu(menu) && clickType == ClickType.THROW
                && isExplicitMenuDiscard(menu, slot, button, clickType)
                && menu.getSlot(slot).container != player.getInventory()) {
            return beginRobitDrop(player, menu, RobitDropRoute.THROW, slot, button);
        }
        if (player != null && isRobitCrafting(menu) && clickType == ClickType.QUICK_MOVE && slot == 0) {
            return beginRobitDrop(player, menu, RobitDropRoute.CRAFT_SPILL, slot, button);
        }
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
        if (source.isEmpty()) return INACTIVE;
        ItemStack expected = source.copyWithCount(count);
        StockToss stockToss = clickType == ClickType.THROW && action != null
                ? stockToss(player, menu, slot, action, source, expected) : null;
        return beginExplicitDiscard(player, expected, stockToss, clickType == ClickType.THROW
                ? new ThrownCell(menu, slot, button, source.getCount()) : null);
    }

    private static StockToss stockToss(
            ServerPlayer player, AbstractContainerMenu menu, int slot, ActionToken action,
            ItemStack source, ItemStack expected) {
        try {
            var access = action.machineThrowCell(player, menu, slot);
            if (access.isEmpty()) return null;
            ItemStack before = access.orElseThrow().stackReader().get();
            if (before == null || !ItemStack.matches(before, source)) return null;
            return new StockToss(menu, slot, action, access.orElseThrow(), before.getCount(), expected);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("prove the AE2 machine discard cell", failure);
            return null;
        }
    }

    private static boolean isRobitCrafting(AbstractContainerMenu menu) {
        return menu != null && ROBIT_CRAFTING.equals(menu.getClass().getName());
    }

    private static boolean isRobitMenu(AbstractContainerMenu menu) {
        if (menu == null) return false;
        return switch (menu.getClass().getName()) {
            case ROBIT_MENU_PACKAGE + "MainRobitContainer", ROBIT_MENU_PACKAGE + "RobitContainer",
                    ROBIT_CRAFTING, ROBIT_MENU_PACKAGE + "RepairRobitContainer" -> true;
            default -> false;
        };
    }

    private static Boundary beginRobitDrop(ServerPlayer player, AbstractContainerMenu menu,
            RobitDropRoute route, int slot, int button) {
        ActiveOperation existing = ACTIVE.get();
        if (route == RobitDropRoute.THROW) {
            existing = stepAside(existing);
            if (existing != null) existing.rejectNested();
        }
        if (existing != null) return INACTIVE;
        try {
            if (!(player.level() instanceof ServerLevel level) || !level.getServer().isSameThread()) return INACTIVE;
            return activateRobitDrop(player, level, menu, route, slot, button);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("begin Robit item drop", failure);
            return INACTIVE;
        }
    }

    private static Boundary activateRobitDrop(ServerPlayer player, ServerLevel level, AbstractContainerMenu menu,
            RobitDropRoute route, int slot, int button) {
        long commands = CommandEntryCount.count();
        boolean commandAtEntry = CommandPresence.inCommand();
        var actor = NeoForgePlayerProvenance.capture(player, ActorProvenance.Causality.DIRECT, null);
        if (actor.isEmpty()) return INACTIVE;
        var proof = UniversalContainerTracker.captureRobitDrop(player, menu, route, slot, button).orElse(null);
        boolean genericClose = route == RobitDropRoute.GRID_CLOSE && EventTrailConfig.RECORD_DROPS.get();
        if (proof == null && !genericClose) return INACTIVE;
        var io = new RobitDropIo(route, proof, genericClose, commands, commandAtEntry);
        var drops = new ForcedCloseDropAuditSession(System.currentTimeMillis(), actor.orElseThrow(),
                level.dimension().location(), CommandPresence.inCommand());
        return activate(new ActiveOperation(player, level, null, drops, io));
    }

    /** The replaced throws of the drop window open on this thread, or null when none is open. */
    static List<ReplacedToss> openReplacements() {
        ActiveOperation operation = ACTIVE.get();
        return operation == null ? null : operation.replaced;
    }

    /**
     * Writes one kept drop. A throw whose item swapped its ground entity is written when the new entity has entered
     * the world, which is after this window ends, and names the place where it did.
     */
    private static void write(
            ActiveOperation operation, CommittedItemDropEvidence evidence, Consumer<CommittedItemDropEvidence> row) {
        for (ReplacedToss toss : operation.replaced) {
            if (toss.replacement().getUUID().equals(evidence.itemEntityId())) {
                toss.keep(() -> row.accept(toss.placed(evidence)));
                return;
            }
        }
        row.accept(evidence);
    }

    /** Called by the tracker while the close event still names the exact live menu. */
    public static void observeMenuClosed(ServerPlayer player, AbstractContainerMenu menu) {
        ActiveOperation operation = ACTIVE.get();
        if (operation == null || !(operation.closeIo instanceof RobitDropIo robit) || robit.proof == null) return;
        try {
            robit.proof.observeClose(player, menu);
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("observe Robit menu close", failure);
        }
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
     * inventory cannot take. Each admitted toss the close itself makes is then one plain "dropped" row by that player,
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
            if (existing.forcedClose() && existing.player == player
                    && (!(existing.closeIo instanceof RobitDropIo robit) || robit.route == RobitDropRoute.GRID_CLOSE)) {
                return INACTIVE; // joins the outer window, which owns every toss until it ends
            }
            if (allLeftoversFall(player)) existing.rejectNested();
            return INACTIVE;
        }

        try {
            if (!(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()) {
                return INACTIVE;
            }
            if (io == PRODUCTION_CLOSE_IO && isRobitCrafting(player.containerMenu)) {
                return activateRobitDrop(player, level, player.containerMenu, RobitDropRoute.GRID_CLOSE, -1, -1);
            }
            if (!EventTrailConfig.RECORD_DROPS.get()) return INACTIVE;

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
                    level.dimension().location(),
                    CommandPresence.inCommand());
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
        return beginExplicitDiscard(player, expectedStack, null, null);
    }

    private static Boundary beginExplicitDiscard(
            ServerPlayer player,
            ItemStack expectedStack,
            StockToss stockToss,
            ThrownCell thrownCell) {
        ActiveOperation existing = ACTIVE.get();
        existing = stepAside(existing);
        if (existing != null) {
            existing.rejectNested();
            return INACTIVE;
        }

        try {
            if (player == null
                    || !(player.level() instanceof ServerLevel level)
                    || !level.getServer().isSameThread()) {
                return INACTIVE;
            }
            boolean logWorldDrop = EventTrailConfig.RECORD_DROPS.get();
            if ((!logWorldDrop && stockToss == null) || !RecordingGate.get().admitCapture()) return INACTIVE;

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
            return activate(new ActiveOperation(
                    player, level, session, null, null, stockToss, thrownCell, logWorldDrop));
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
                    || !EventTrailConfig.RECORD_DROPS.get()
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
                    && EventTrailConfig.RECORD_DROPS.get()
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

    static RollingMillDelivery beginRollingMillDelivery(ServerPlayer player, ServerLevel level, ItemStack supplied) {
        if (MILL_DELIVERY.get() != null || ACTIVE.get() != null) return null;
        RollingMillDelivery delivery = new RollingMillDelivery(player, level, supplied);
        MILL_DELIVERY.set(delivery);
        return delivery;
    }

    static void endRollingMillDelivery(RollingMillDelivery delivery) {
        if (MILL_DELIVERY.get() == delivery) MILL_DELIVERY.remove();
    }

    static void noteRollingMillJoin(ItemEntity entity, Object level, boolean masked) {
        RollingMillDelivery delivery = MILL_DELIVERY.get();
        if (delivery == null || delivery.depth != 1 || !delivery.rootOpen || entity == null
                || entity.getItem() != delivery.supplied) return;
        if (masked || level != delivery.level || entity.level() != level || delivery.join != null
                || entity.isAddedToLevel() || delivery.level.getEntity(entity.getUUID()) != null) {
            delivery.failed = true;
        } else {
            delivery.join = entity;
        }
    }

    static final class RollingMillDelivery {
        private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
        private static final String STACK_TYPE = "Lnet/minecraft/world/item/ItemStack;";
        private static final String ENTITY_TYPE = "Lnet/minecraft/world/entity/item/ItemEntity;";
        private static final String TOSS_DESCRIPTOR =
                "(Lnet/minecraft/world/entity/player/Player;" + STACK_TYPE + "Z)" + ENTITY_TYPE;

        private final ServerPlayer player;
        private final ServerLevel level;
        private final ItemStack supplied;
        private final ItemStack offered;
        private int depth;
        private boolean seen;
        private boolean rootOpen;
        private boolean failed;
        private ItemStack remainder;
        private ItemEntity join;
        private ItemEntity admitted;

        private RollingMillDelivery(ServerPlayer player, ServerLevel level, ItemStack supplied) {
            this.player = player;
            this.level = level;
            this.supplied = supplied;
            this.offered = supplied.copy();
        }

        private void candidate(Player actor, ItemStack stack) {
            depth++;
            if (stack != supplied) return;
            if (depth != 1 || actor != player || !nativeRoot()) {
                failed = true;
                return;
            }
            if (seen || stack.isEmpty() || stack.getCount() > offered.getCount()
                    || !ItemStack.isSameItemSameComponents(offered, stack)) {
                failed = true;
                return;
            }
            seen = true;
            rootOpen = true;
            remainder = stack.copy();
        }

        private void result(Player actor, ItemEntity entity) {
            if (depth == 0 || depth-- != 1 || !rootOpen) return;
            rootOpen = false;
            if (actor == player && entity == join && worldAdmitted(level, entity)
                    && entity.getItem() == supplied && ItemStack.matches(remainder, supplied)) {
                admitted = entity;
            } else {
                failed = true;
            }
        }

        boolean unresolved() {
            return failed || depth != 0 || seen && spill().isEmpty();
        }

        ItemStack spill() {
            return !failed && depth == 0 && worldAdmitted(level, admitted)
                    && admitted.getItem() == supplied && ItemStack.matches(remainder, supplied)
                    ? remainder : ItemStack.EMPTY;
        }

        /**
         * The mapped call chain forwards the exact mutable remainder through both Inventory overloads and Player.drop.
         * Take the nearest CommonHooks frame so a listener's own toss cannot borrow the older delivery on the stack.
         */
        private static boolean nativeRoot() {
            return STACK.walk(frames -> {
                var route = frames.dropWhile(frame -> !frame(frame, CommonHooks.class,
                                "onPlayerTossEvent", TOSS_DESCRIPTOR))
                        .limit(4).toList();
                return route.size() == 4
                        && frame(route.get(1), Player.class, "drop", "(" + STACK_TYPE + "Z)" + ENTITY_TYPE)
                        && frame(route.get(2), Inventory.class, "placeItemBackInInventory", "(" + STACK_TYPE + "Z)V")
                        && frame(route.get(3), Inventory.class, "placeItemBackInInventory", "(" + STACK_TYPE + ")V");
            });
        }

        private static boolean frame(StackWalker.StackFrame frame, Class<?> owner, String name, String descriptor) {
            return frame.getDeclaringClass() == owner && frame.getMethodName().equals(name)
                    && frame.getDescriptor().equals(descriptor);
        }
    }

    static boolean worldAdmitted(ServerLevel level, ItemEntity entity) {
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
        if (existing != null && (existing.closeIo instanceof ScopedDropIo
                || existing.closeIo instanceof RobitDropIo robit && robit.route == RobitDropRoute.CRAFT_SPILL)) {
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

    /**
     * The toss is about to begin. The note of who is given the item comes last: when the correlation fails, the toss is
     * never made and nothing would end the note.
     */
    public static void observeTossCandidate(Player player, ItemStack candidateStack) {
        correlateToss(player, candidateStack);
        PlayerActionScopes.giveBegins(player, null);
    }

    /** Correlates the exact pre-hook candidate before a listener can mutate it. */
    private static void correlateToss(
            Player player,
            ItemStack candidateStack) {
        RollingMillDelivery delivery = MILL_DELIVERY.get();
        if (delivery != null) {
            try {
                delivery.candidate(player, candidateStack);
            } catch (RuntimeException | LinkageError failure) {
                delivery.failed = true;
                logFailure("correlate Rolling Mill toss candidate", failure);
            }
        }
        UniversalContainerTracker.observeCursorToss(player, candidateStack);
        CannonBoatThrow boat = ACTIVE_CANNON_BOAT_THROW.get();
        if (boat != null) boat.candidate(player, candidateStack);
        ActiveOperation operation = ACTIVE.get();
        var take = PlayerActionScopes.activeAmendmentsTake();
        if (take != null) {
            try {
                take.tossCandidate(player, candidateStack, operation != null);
            } catch (RuntimeException | LinkageError failure) {
                take.invalidate();
                logFailure("correlate lectern toss candidate", failure);
            }
        }
        if (operation == null) return;

        try {
            ActorProvenance candidateActor = player == operation.player ? operation.actor() : null;
            if (operation.forcedClose()) {
                // A command that began during the close throws this (/give always throws one), not the player. What falls
                // because a command closed the screen is still the player's: a command inside that one waits for its end.
                if (!operation.closeSession.openedInCommand() && CommandPresence.knownInCommand()) candidateActor = null;
                if (operation.closeIo instanceof ScopedDropIo scoped) {
                    if (scoped.spill != null) scoped.spill.beginToss(player, operation.player, candidateStack);
                    if (CommandPresence.inCommand()) candidateActor = null;
                }
                if (operation.closeIo instanceof RobitDropIo robit && !robit.begin(candidateActor, candidateStack)) {
                    candidateActor = null;
                }
                operation.closeSession.acceptCandidate(candidateActor, candidateStack);
            } else if (!CommandPresence.knownInCommand()) {
                // A toss made while a command runs is the command's own (/give always makes one), so it neither
                // replaces nor spoils the one item the player throws.
                operation.session.acceptCandidate(candidateActor, candidateStack);
                if (operation.stockToss != null && player == operation.player) {
                    try {
                        operation.stockToss.observeCandidate(operation.player);
                    } catch (RuntimeException | LinkageError failure) {
                        logFailure("read the Interface stock discard cell", failure);
                    }
                }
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
     *
     * <p>An item that swaps its ground entity (see {@link ReplacedToss}) returns the discarded entity here. It counts
     * as admitted under the new entity's id when NeoForge queued a faithful replacement of that exact entity; the row
     * is still written only once the new entity is in the world.</p>
     */
    public static void observeTossResult(Player player, ItemEntity entity) {
        PlayerActionScopes.giveEnds(player);
        CannonBoatThrow boat = ACTIVE_CANNON_BOAT_THROW.get();
        if (boat != null) boat.returned(player, entity);
        NeoForgeItemPickupAuditBridge.observeCommandToss(entity);
        NeoForgeItemPickupAuditBridge.observeBossGift(player, entity);
        finishRollingMillToss(player, entity);
        ActiveOperation operation = ACTIVE.get();
        var take = PlayerActionScopes.activeAmendmentsTake();
        if (take != null) {
            try {
                take.tossResult(player, entity, operation != null);
            } catch (RuntimeException | LinkageError failure) {
                take.invalidate();
                logFailure("observe lectern toss result", failure);
            }
        }
        if (operation == null) return;

        try {
            boolean actorMatches = player == operation.player;
            boolean admitted = actorMatches
                    && entity != null
                    && entity.level() == operation.level
                    && entity.isAddedToLevel()
                    && !entity.isRemoved()
                    && operation.level.getEntity(entity.getUUID()) == entity;
            ReplacedToss replaced = admitted || !actorMatches || entity == null
                    ? null : ReplacedToss.of(operation.replaced, entity, operation.level);
            ItemEntity admittedEntity = admitted ? entity : null;
            admitted |= replaced != null;
            ActorProvenance observedActor = actorMatches ? operation.actor() : null;
            UUID entityId = replaced != null ? replaced.replacement().getUUID()
                    : entity == null ? null : entity.getUUID();
            ResourceLocation dimension = entity == null ? null : entity.level().dimension().location();
            BlockPos position = entity == null ? null : entity.blockPosition();
            ItemStack admittedStack = entity == null ? ItemStack.EMPTY : entity.getItem();
            if (operation.forcedClose()) {
                RobitToss source = operation.closeIo instanceof RobitDropIo robit
                        ? robit.end(admittedStack) : null;
                if (operation.closeIo instanceof RobitDropIo && source == null) admitted = false;
                boolean recorded = operation.closeSession.observe(
                        observedActor, entityId, dimension, position, admittedStack, admitted);
                if (recorded && operation.closeIo instanceof RobitDropIo robit) {
                    robit.receipts.putIfAbsent(entityId, source);
                }
                if (operation.closeIo instanceof ScopedDropIo scoped && scoped.resultSlot != null) {
                    int evidenceIndex = recorded ? scoped.evidenceCount++ : -1;
                    if (evidenceIndex >= 0) {
                        // The exact instance behind each recorded index, so a repeat of a proved result is found.
                        if (scoped.observedEntities == null) scoped.observedEntities = new HashMap<>();
                        scoped.observedEntities.put(evidenceIndex, entity);
                    }
                    if (scoped.spill != null
                            && scoped.spill.endToss(admittedEntity, admittedStack, evidenceIndex)
                            && evidenceIndex >= 0) {
                        // Reserve this observation before the native call returns. It must never spend generic custody.
                        if (scoped.nativeTosses == null) scoped.nativeTosses = new HashMap<>();
                        scoped.nativeTosses.put(evidenceIndex, null);
                    }
                }
            } else if (!CommandPresence.knownInCommand()) {
                operation.session.observe(
                        observedActor, entityId, dimension, position, admittedStack, admitted);
                if (operation.stockToss != null && admitted) operation.stockToss.entity = entity;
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
        PlayerActionScopes.giveEnds(player);
        finishRollingMillToss(player, null);
        var take = PlayerActionScopes.activeAmendmentsTake();
        if (take != null) take.invalidate();
        CannonBoatThrow boat = ACTIVE_CANNON_BOAT_THROW.get();
        if (boat != null) boat.returned(player, null);
        ActiveOperation operation = ACTIVE.get();
        if (operation == null || !operation.forcedClose()) return;

        try {
            operation.closeSession.tossFailed();
            if (operation.closeIo instanceof RobitDropIo robit) robit.pending.poll();
            if (operation.closeIo instanceof ScopedDropIo scoped && scoped.spill != null) {
                scoped.spill.endToss(null, ItemStack.EMPTY, -1);
            }
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("close a failed item toss", failure);
        }
    }

    private static void finishRollingMillToss(Player player, ItemEntity entity) {
        RollingMillDelivery delivery = MILL_DELIVERY.get();
        if (delivery == null) return;
        try {
            delivery.result(player, entity);
        } catch (RuntimeException | LinkageError failure) {
            delivery.failed = true;
            logFailure("correlate Rolling Mill toss result", failure);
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
            if (operation.closeIo instanceof RobitDropIo robit) {
                finishRobitDrop(operation, robit);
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
                    && RecordingGate.get().admitCapture();
            ItemDropAuditSession.Completion completion = operation.session.complete(
                    succeeded,
                    operation.session.actor(),
                    operation.level.dimension().location());

            ACTIVE.remove();
            if (operation.stockToss != null) {
                try {
                    completion.evidence().ifPresent(evidence -> operation.stockToss.commit(operation, evidence));
                } catch (RuntimeException | LinkageError failure) {
                    logFailure("finalize Interface stock discard", failure);
                }
            }
            if (operation.logWorldDrop) {
                completion.evidence().ifPresent(evidence -> write(operation, evidence,
                        drop -> RecordingGate.get().take(ItemDropEvidenceNormalizer.toAuditRecord(
                                drop,
                                RecordingGate.get().canAcceptAuditWrite()))));
            }
        } catch (RuntimeException | LinkageError failure) {
            operation.abortSession();
            logFailure("finalize admitted item discard", failure);
        } finally {
            if (ACTIVE.get() == operation) {
                ACTIVE.remove();
            }
        }
    }

    /** Takes the completed, native admission only for the tracker action that opened this drop boundary. */
    public static Optional<StockTossReceipt> takeStockToss(Boundary boundary, ActionToken action) {
        if (boundary == null || boundary.operation == null) return Optional.empty();
        StockToss toss = boundary.operation.stockToss;
        if (toss == null || toss.action != action) return Optional.empty();
        StockTossReceipt receipt = toss.receipt;
        toss.receipt = null;
        return Optional.ofNullable(receipt);
    }

    public record StockTossReceipt(ItemStack stack, int beforeCount) {
        public StockTossReceipt {
            stack = stack.copy();
        }

        @Override public ItemStack stack() { return stack.copy(); }
    }

    private static final class StockToss {
        final AbstractContainerMenu menu;
        final int slot;
        final ActionToken action;
        final MenuSlotAccess cell;
        final int beforeCount;
        final ItemStack expected;
        boolean sawNativeTake;
        ItemEntity entity;
        StockTossReceipt receipt;

        StockToss(AbstractContainerMenu menu, int slot, ActionToken action, MenuSlotAccess cell,
                int beforeCount, ItemStack expected) {
            this.menu = menu;
            this.slot = slot;
            this.action = action;
            this.cell = cell;
            this.beforeCount = beforeCount;
            this.expected = expected.copy();
        }

        void observeCandidate(ServerPlayer player) {
            var current = action.machineThrowCell(player, menu, slot);
            if (current.isEmpty() || current.orElseThrow() != cell) return;
            ItemStack remaining = cell.stackReader().get();
            // The native click takes from this cell before entering CommonHooks. A listener's
            // subsequent matching loss can't supply this pre-toss custody fact.
            int count = beforeCount - expected.getCount();
            sawNativeTake = remaining != null && remaining.getCount() == count
                    && (count == 0 || ItemStack.isSameItemSameComponents(remaining, expected));
        }

        void commit(ActiveOperation operation, CommittedItemDropEvidence evidence) {
            if (sawNativeTake && operation.player.containerMenu == menu && entity != null
                    && entity.level() == operation.level && entity.isAddedToLevel() && !entity.isRemoved()
                    && operation.level.getEntity(evidence.itemEntityId()) == entity
                    && ItemStack.matches(expected, evidence.stack()) && ItemStack.matches(expected, entity.getItem())) {
                receipt = new StockTossReceipt(expected, beforeCount);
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
            write(operation, evidence, operation.closeIo::write);
        }
    }

    private static void finishRobitDrop(ActiveOperation operation, RobitDropIo robit) {
        boolean sameWorld = operation.player.level() == operation.level && operation.level.getServer().isSameThread();
        var completion = operation.closeSession.complete(sameWorld, operation.actor(),
                operation.level.dimension().location());
        ACTIVE.remove();
        boolean command = robit.commandObserved || CommandPresence.inCommand()
                || CommandEntryCount.count() != robit.commandEntries;
        boolean countedGap = false;
        if (completion.rejectionReason() == ItemDropAuditSession.RejectionReason.NONE
                && robit.throwAttempt != null && robit.proof.committed(robit.throwAttempt)) {
            // Cancelling or refusing the spawn does not restore a stack already removed by this native click.
            robit.proof.accountForClickRefusal();
        }
        Set<UUID> seen = new HashSet<>();
        List<CommittedItemDropEvidence> rows = new ArrayList<>();
        Set<CommittedItemDropEvidence> atTheRobit = Collections.newSetFromMap(new IdentityHashMap<>());
        for (var drop : completion.evidence()) {
            if (!seen.add(drop.itemEntityId())) continue;
            RobitToss toss = robit.receipts.get(drop.itemEntityId());
            if (toss == null) continue;
            if (toss.candidate() == null) {
                rows.add(drop); // Preserve the ordinary carried-stack close drop.
            } else if (robit.proof.committed(toss.candidate())) {
                if (command) {
                    if (!countedGap) {
                        RecordingGaps.drop(AdapterKey.MEKANISM, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                                "command-during-robit-drop");
                        robit.proof.accountForClickRefusal();
                        countedGap = true;
                    }
                } else {
                    var location = robit.proof.location();
                    var own = new CommittedItemDropEvidence(drop.timestamp(), drop.operationId(), drop.itemEntityId(),
                            drop.actor(), location.dimensionId(), location.position(), drop.stack());
                    rows.add(own);
                    atTheRobit.add(own);
                }
            }
            if (command && !robit.commandAtEntry && robit.route == RobitDropRoute.THROW
                    && EventTrailConfig.RECORD_DROPS.get()) {
                // The Robit's part is unproven beside a command, but the thrown item still names itself.
                rows.add(drop);
            }
        }
        if (!rows.isEmpty() && robit.admitCapture()) {
            // The Robit's own row stays at the Robit, wherever the item fell.
            rows.forEach(row -> write(operation, row, drop -> robit.write(atTheRobit.contains(row) ? row : drop)));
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
            write(operation, evidence, scoped::write);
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

        /** Writes one plain "dropped" row for one admitted toss. */
        void write(CommittedItemDropEvidence evidence);
    }

    private static final ForcedCloseIo PRODUCTION_CLOSE_IO = new ForcedCloseIo() {
        @Override
        public boolean admitCapture() {
            return RecordingGate.get().admitCapture();
        }

        @Override
        public void write(CommittedItemDropEvidence evidence) {
            RecordingGate.get().take(ItemDropEvidenceNormalizer.toAuditRecord(
                    evidence,
                    RecordingGate.get().canAcceptAuditWrite()));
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

    private record RobitToss(ItemStack candidate, boolean eligible) {}

    private static final class RobitDropIo implements ForcedCloseIo {
        private final RobitDropRoute route;
        private final RobitDropScope proof;
        private final boolean genericClose;
        private final long commandEntries;
        private final boolean commandAtEntry;
        private final Deque<RobitToss> pending = new ArrayDeque<>();
        private final Map<UUID, RobitToss> receipts = new HashMap<>();
        private ItemStack throwAttempt;
        private boolean commandObserved;

        private RobitDropIo(RobitDropRoute route, RobitDropScope proof, boolean genericClose,
                long commandEntries, boolean commandAtEntry) {
            this.route = route;
            this.proof = proof;
            this.genericClose = genericClose;
            this.commandEntries = commandEntries;
            this.commandAtEntry = commandAtEntry;
            this.commandObserved = commandAtEntry;
        }

        private boolean begin(ActorProvenance actor, ItemStack stack) {
            boolean outer = actor != null && pending.isEmpty();
            boolean nativeSource = outer && nativeCaller(route);
            boolean eligible = nativeSource
                    ? proof != null && proof.reserve(stack)
                    : outer && genericClose;
            ItemStack candidate = nativeSource ? stack.copy() : null;
            if (eligible && nativeSource) {
                commandObserved |= CommandPresence.inCommand();
                if (route == RobitDropRoute.THROW) throwAttempt = candidate;
            }
            pending.push(new RobitToss(candidate, eligible));
            return eligible;
        }

        private RobitToss end(ItemStack admitted) {
            RobitToss toss = pending.poll();
            if (toss == null || !toss.eligible()) return null;
            ItemStack candidate = toss.candidate();
            if (candidate == null) return toss;
            commandObserved |= CommandPresence.inCommand();
            return proof.live() && ItemStack.isSameItemSameComponents(candidate, admitted)
                    && admitted.getCount() <= candidate.getCount() ? toss : null;
        }

        @Override public boolean admitCapture() { return PRODUCTION_CLOSE_IO.admitCapture(); }

        @Override public void write(CommittedItemDropEvidence evidence) { PRODUCTION_CLOSE_IO.write(evidence); }
    }

    /**
     * Require the direct pinned native caller of Player.drop. A callback can run on the same thread with the same
     * actor and stack while this window is open, so the packet kind alone cannot identify the source of a toss.
     */
    private static boolean nativeCaller(RobitDropRoute route) {
        return DROP_CALLER.walk(frames -> {
            var callers = frames.dropWhile(frame -> !playerDropFrame(frame))
                    .dropWhile(NeoForgeItemDropAuditBridge::playerDropFrame).iterator();
            if (!callers.hasNext()) return false;
            var caller = callers.next();
            return switch (route) {
                case THROW -> isCaller(caller, AbstractContainerMenu.class, "doClick");
                case CRAFT_SPILL -> isCaller(caller, CraftingMenu.class, "quickMoveStack");
                case GRID_CLOSE -> {
                    while (isCaller(caller, Inventory.class, "placeItemBackInInventory") && callers.hasNext()) {
                        caller = callers.next();
                    }
                    yield isCaller(caller, AbstractContainerMenu.class, "clearContainer");
                }
            };
        });
    }

    private static boolean playerDropFrame(StackWalker.StackFrame frame) {
        return frame.getMethodName().equals("drop") && Player.class.isAssignableFrom(frame.getDeclaringClass());
    }

    private static boolean isCaller(StackWalker.StackFrame frame, Class<?> owner, String method) {
        return frame.getDeclaringClass() == owner && frame.getMethodName().equals(method);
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

    /** The one cell that a drop key names, and how many items it showed before the click. */
    private record ThrownCell(AbstractContainerMenu menu, int slot, int button, int shown) { }

    /**
     * One active operation: an explicit discard for one expected stack, or a screen close or scoped window with any
     * number of tosses. Exactly one session is set.
     */
    private record ActiveOperation(
            ServerPlayer player,
            ServerLevel level,
            ItemDropAuditSession session,
            ForcedCloseDropAuditSession closeSession,
            ForcedCloseIo closeIo,
            StockToss stockToss,
            ThrownCell thrownCell,
            boolean logWorldDrop,
            List<ReplacedToss> replaced) {
        ActiveOperation(ServerPlayer player, ServerLevel level, ItemDropAuditSession session,
                ForcedCloseDropAuditSession closeSession, ForcedCloseIo closeIo) {
            this(player, level, session, closeSession, closeIo, null, null, true);
        }

        private ActiveOperation(ServerPlayer player, ServerLevel level, ItemDropAuditSession session,
                ForcedCloseDropAuditSession closeSession, ForcedCloseIo closeIo, StockToss stockToss,
                ThrownCell thrownCell, boolean logWorldDrop) {
            this(player, level, session, closeSession, closeIo, stockToss, thrownCell, logWorldDrop, new ArrayList<>(0));
        }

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
