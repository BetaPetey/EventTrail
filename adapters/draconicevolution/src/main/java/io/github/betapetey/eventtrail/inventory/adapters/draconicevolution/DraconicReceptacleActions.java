package io.github.betapetey.eventtrail.inventory.adapters.draconicevolution;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.CreativeSkips;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.items.IItemHandlerModifiable;

import java.lang.StackWalker.StackFrame;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Evidence collected around the native helper, before the tile does its subsequent link work. */
public final class DraconicReceptacleActions {
    private static final String TILE = "com.brandon3055.draconicevolution.blocks.tileentity.TileDislocatorReceptacle";
    private static final String HANDLER = "com.brandon3055.brandonscore.inventory.TileItemStackHandler";
    private static final String UTILS = "com.brandon3055.brandonscore.utils.InventoryUtils";
    private static final String TRANSFER = "(ILnet/neoforged/neoforge/items/IItemHandlerModifiable;"
            + "Lnet/minecraft/world/entity/player/Player;)V";
    private static final String GIVE = "(Lnet/minecraft/world/entity/player/Player;Lnet/minecraft/world/item/ItemStack;)V";
    private static final String DROP = "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/Level;"
            + "Lcodechicken/lib/vec/Vector3;)V";
    private static final ResourceLocation BLOCK_ID =
            ResourceLocation.fromNamespaceAndPath("draconicevolution", "dislocator_receptacle");
    private static final AdapterKey KEY = AdapterKey.DRACONIC_RECEPTACLE;
    private static final ThreadLocal<DraconicReceptacleActions> ACTIVE = new ThreadLocal<>();
    private static final StackWalker CALLER = StackWalker.getInstance();
    private static final AtomicLong NEXT_ACTION = new AtomicLong();
    static {
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, EntityJoinLevelEvent.class, DraconicReceptacleActions::onJoin);
    }

    private final BlockEntity tile;
    private final IItemHandlerModifiable handler;
    private final ServerLevel level;
    private final BlockPos position;
    private final Block block;
    private final AuditBlockLocations.Frame location;
    private final ServerPlayer actor;
    private final AbstractContainerMenu menu;
    private final ItemStack cursor;
    private final Inventory inventory;
    private final int mainSlot;
    private final ItemStack[] inventoryBefore;
    private final ItemStack main;
    private final ItemStack off;
    private final ItemStack source;
    private final ItemStack stored;
    private final Vec3 actorPosition;
    private final boolean maySpill;
    private final TransactionDirection direction;
    private final long commandCount = CommandEntryCount.count();
    private final long when = System.currentTimeMillis();
    private boolean invalid;
    private ItemEntity remainder;
    /** What the game itself deleted for the actor inside the native call: creative, and no room. */
    private Map<InventoryItemIdentity, Long> discarded = Map.of();

    private DraconicReceptacleActions(BlockEntity tile, IItemHandlerModifiable handler, ServerLevel level, BlockPos position,
                    Block block, AuditBlockLocations.Frame location, ServerPlayer actor, ItemStack source) {
        this.tile = tile;
        this.handler = handler;
        this.level = level;
        this.position = position;
        this.block = block;
        this.location = location;
        this.actor = actor;
        this.menu = actor.containerMenu;
        this.cursor = menu.getCarried().copy();
        this.inventory = actor.getInventory();
        this.mainSlot = inventory.selected;
        this.main = actor.getMainHandItem();
        this.off = actor.getOffhandItem();
        this.source = source;
        this.stored = source.copy();
        this.direction = source.isEmpty() ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
        this.maySpill = direction == TransactionDirection.WITHDRAWAL && !main.isEmpty();
        this.actorPosition = actor.position();
        this.inventoryBefore = new ItemStack[inventory.getContainerSize()];
        for (int slot = 0; slot < inventoryBefore.length; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (!source.isEmpty() && item == source) invalid = true;
            inventoryBefore[slot] = item.copy();
        }
    }

    public static void observe(BlockEntity tile, BlockPos clicked, int slot, IItemHandlerModifiable handler,
                               Player player, HookGuard.Original<Void> original) throws ReflectiveOperationException {
        DraconicReceptacleActions outer = ACTIVE.get();
        if (outer != null) {
            outer.invalid = true;
            original.call();
            return;
        }
        DraconicReceptacleActions custody = begin(tile, clicked, slot, handler, player);
        if (custody == null) {
            original.call();
            return;
        }
        ACTIVE.set(custody);
        try (var skips = CreativeSkips.open(custody.actor)) {
            original.call();
            custody.discarded = skips.changes();
        } finally {
            ACTIVE.remove();
        }
        custody.finish();
    }

    private static DraconicReceptacleActions begin(BlockEntity tile, BlockPos clicked, int slot, IItemHandlerModifiable handler,
                                 Player player) throws ReflectiveOperationException {
        if (slot != 0 || !(tile.getLevel() instanceof ServerLevel level)
                || !(player instanceof ServerPlayer actor) || !tile.getBlockPos().equals(clicked)
                || !TILE.equals(tile.getClass().getName()) || !level.hasChunkAt(clicked)
                || !sameStore(level, clicked, tile, handler)) return null;
        Block block = level.getBlockState(clicked).getBlock();
        if (!BLOCK_ID.equals(BuiltInRegistries.BLOCK.getKey(block))) return null;
        if (CommandPresence.inCommand()) {
            // A command's move is nobody's: the general by-hand rule, which can read this store too, stays out as well.
            DirectStoreClaims.claimForAction(level, clicked);
            return null;
        }
        if (PlayerActionScopes.useOnPlayerAt(level, clicked) != actor) return null;
        DirectStoreClaims.claimForAction(level, clicked);
        ItemStack source = handler.getStackInSlot(0);
        TransactionDirection direction = source.isEmpty() ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
        if (!EventTrailManager.getInstance().admitCapture() || !ContainerTransactionRecordingPolicy.enabled(direction)
                || CommandPresence.inCommand()) return null;
        var frame = AuditBlockLocations.capture(level, clicked).orElse(null);
        return frame == null || !frame.isCurrent() ? null
                : new DraconicReceptacleActions(tile, handler, level, clicked.immutable(), block, frame, actor, source);
    }

    private static boolean sameStore(ServerLevel level, BlockPos position, BlockEntity tile,
                                     IItemHandlerModifiable handler) throws ReflectiveOperationException {
        if (level.getBlockEntity(position) != tile || tile.isRemoved() || tile.getLevel() != level
                || handler == null || !HANDLER.equals(handler.getClass().getName()) || handler.getSlots() != 1) {
            return false;
        }
        var field = tile.getClass().getDeclaredField("itemHandler");
        if (field.getType() != handler.getClass() || Modifier.isStatic(field.getModifiers())
                || !field.trySetAccessible() || field.get(tile) != handler) return false;
        var owner = handler.getClass().getDeclaredField("tile");
        return owner.getType() == BlockEntity.class && !Modifier.isStatic(owner.getModifiers())
                && owner.trySetAccessible() && owner.get(handler) == tile;
    }

    private void finish() throws ReflectiveOperationException {
        if (!level.hasChunkAt(position) || level.getBlockState(position).getBlock() != block
                || !sameStore(level, position, tile, handler)) return;
        ItemStack after = handler.getStackInSlot(0);
        if (CommandPresence.inCommand() || commandCount != CommandEntryCount.count()) {
            if (!ItemStack.matches(stored, after)) gap("Dislocator Receptacle transfer during command");
            return;
        }
        if (invalid || actor != PlayerActionScopes.useOnPlayerAt(level, position)
                || actor.containerMenu != menu || !ItemStack.matches(cursor, menu.getCarried())
                || actor.getInventory() != inventory || inventory.selected != mainSlot) return;
        if (direction == TransactionDirection.DEPOSIT) {
            recordDeposit(after);
        } else if (after.isEmpty()) {
            recordWithdrawal();
        }
    }

    private void recordDeposit(ItemStack after) {
        if (after.isEmpty() || main == off) return;
        int slot = after == main ? mainSlot : after == off ? Inventory.SLOT_OFFHAND : -1;
        if (slot >= 0 && ItemStack.matches(inventoryBefore[slot], after) && inventoryMatches(slot, ItemStack.EMPTY)) {
            record(after, after.getCount());
        }
    }

    private void recordWithdrawal() {
        if (!maySpill) {
            if (actor.getMainHandItem() == source && inventoryMatches(mainSlot, stored)) {
                record(stored, stored.getCount());
            }
            return;
        }
        int received = inventoryReceipt();
        int left = source.getCount();
        // Creative with no room: the game deleted the rest, noted by its own hook for this player. The block gave it all.
        if (received >= 0 && received < stored.getCount() && left == 0 && remainder == null && discarded.equals(
                Map.of(InventoryItemIdentity.of(stored), (long) stored.getCount() - received))) {
            record(stored, stored.getCount());
            return;
        }
        if (received < 0 || left > stored.getCount() || received != stored.getCount() - left) {
            gap("Dislocator Receptacle inventory receipt did not balance");
            return;
        }
        int grounded = acceptedRemainder() ? left : 0;
        if (grounded != left) gap("Dislocator Receptacle remainder was not confirmed");
        record(stored, received + grounded);
    }

    private boolean inventoryMatches(int changedSlot, ItemStack expected) {
        for (int slot = 0; slot < inventoryBefore.length; slot++) {
            if (!ItemStack.matches(slot == changedSlot ? expected : inventoryBefore[slot], inventory.getItem(slot))) {
                return false;
            }
        }
        return true;
    }

    private int inventoryReceipt() {
        int received = 0;
        for (int slot = 0; slot < inventoryBefore.length; slot++) {
            ItemStack before = inventoryBefore[slot];
            ItemStack after = inventory.getItem(slot);
            if (ItemStack.matches(before, after)) continue;
            // Inventory.add may fill the selected slot or merge into offhand; it cannot add to armor.
            if (!(slot < Inventory.INVENTORY_SIZE || slot == Inventory.SLOT_OFFHAND)
                    || !ItemStack.isSameItemSameComponents(stored, after)
                    || (!before.isEmpty() && !ItemStack.isSameItemSameComponents(stored, before))
                    || after.getCount() <= before.getCount()) return -1;
            int gain = after.getCount() - before.getCount();
            if (gain > stored.getCount() - received) return -1;
            received += gain;
        }
        return received;
    }

    private boolean acceptedRemainder() {
        return remainder != null && remainder.isAddedToLevel() && !remainder.isRemoved()
                && level.getEntity(remainder.getUUID()) == remainder && remainder.level() == level
                && remainder.position().equals(actorPosition) && remainder.getItem() == source
                && ItemStack.isSameItemSameComponents(stored, source) && source.getCount() > 0;
    }

    private static void onJoin(EntityJoinLevelEvent event) {
        DraconicReceptacleActions custody = ACTIVE.get();
        if (custody == null || !custody.maySpill || event.getLevel() != custody.level
                || !(event.getEntity() instanceof ItemEntity item) || item.getItem() != custody.source) return;
        try {
            if (CommandPresence.inCommand() || !custody.nativeDrop()
                    || custody.handler.getStackInSlot(0) != custody.source
                    || !sameStore(custody.level, custody.position, custody.tile, custody.handler)) return;
            if (custody.remainder != null) {
                custody.invalid = true;
            } else if (custody.actor == PlayerActionScopes.useOnPlayerAt(custody.level, custody.position)
                    && item.level() == custody.level && item.position().equals(custody.actorPosition)) {
                custody.remainder = item;
            }
        } catch (Throwable failure) {
            custody.invalid = true;
            AdapterFailSafe.report(KEY, "bridge:DraconicReceptacleActions.onJoin", failure);
        }
    }

    // Observe just the innermost add on the native three-call chain. The event alone does not prove admission.
    private boolean nativeDrop() {
        return CALLER.walk(frames -> {
            List<StackFrame> chain = frames.dropWhile(frame -> !frame.getMethodName().equals("addFreshEntity"))
                    .toList();
            if (chain.size() < 4) return false;
            StackFrame add = chain.getFirst();
            return (add.getClassName().equals(ServerLevel.class.getName())
                    || add.getClassName().equals(level.getClass().getName()))
                    && add.getDescriptor().equals("(Lnet/minecraft/world/entity/Entity;)Z")
                    && utility(chain.get(1), "dropItemNoDelay", DROP)
                    && utility(chain.get(2), "givePlayerStack", GIVE)
                    && utility(chain.get(3), "handleHeldStackTransfer", TRANSFER)
                    && chain.subList(4, chain.size()).stream()
                            .noneMatch(frame -> utility(frame, "handleHeldStackTransfer", TRANSFER));
        });
    }

    private static boolean utility(StackFrame frame, String name, String descriptor) {
        return frame.getClassName().equals(UTILS) && frame.getMethodName().equals(name)
                && frame.getDescriptor().equals(descriptor);
    }

    private void record(ItemStack moved, int quantity) {
        if (quantity <= 0 || !ContainerTransactionRecordingPolicy.enabled(direction)) return;
        var current = location.currentLocation().orElse(null);
        var manager = EventTrailManager.getInstance();
        if (current == null || !manager.admitCapture()) return;
        BlockPos pos = current.position();
        String dim = current.dimensionId().toString();
        var target = ContainerTarget.block(dim, pos, DisplayNameResolver.blockDisplayName(block), BackingContextKind.WORLD_BLOCK,
                dim + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|" + BLOCK_ID);
        var evidence = new InventoryTransactionEvidence(when, actor.getUUID(), actor.getGameProfile().getName(),
                false, NEXT_ACTION.incrementAndGet(), 1L, direction, InventoryItemIdentity.of(moved), quantity,
                target, "draconic-dislocator-receptacle", EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                InventorySlotRole.STORAGE);
        if (!ActionRecordBatch.collect(manager::tryLogAll, batch ->
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite())))) {
            AdapterFailSafe.report(KEY, "bridge:DraconicReceptacleActions.record",
                    new IllegalStateException("Dislocator Receptacle transfer batch was refused"));
        }
    }

    private static void gap(String detail) {
        RecordingGaps.drop(KEY, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, detail);
    }
}
