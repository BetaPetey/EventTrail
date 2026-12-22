package io.github.betapetey.eventtrail.inventory.adapters.integrated;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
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
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;

import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/** Evidence from the placed machines' native click, item operations, and single owned cell. */
public final class IntegratedDirectMachineActions {
    public enum Machine {
        DRYING_BASIN("drying_basin", "BlockEntityDryingBasin"),
        SQUEEZER("squeezer", "BlockEntitySqueezer");

        private final ResourceLocation blockId;
        private final String tileClass;

        Machine(String path, String tileClass) {
            this.blockId = ResourceLocation.fromNamespaceAndPath("integrateddynamics", path);
            this.tileClass = "org.cyclops.integrateddynamics.blockentity." + tileClass;
        }

        private Container ownedCell(BlockEntity tile) throws ReflectiveOperationException {
            if (!tileClass.equals(tile.getClass().getName())) return null;
            var field = tile.getClass().getDeclaredField("inventory");
            if (!field.getType().getName().equals("org.cyclops.cyclopscore.inventory.SimpleInventory")
                    || !Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(field.getModifiers())
                    || !field.trySetAccessible() || !(field.get(tile) instanceof Container cell)
                    || !cell.getClass().getName().equals(tileClass + "$1") || cell.getContainerSize() != 1) {
                return null;
            }
            var owner = cell.getClass().getDeclaredField("this$0");
            return owner.getType() == tile.getClass() && !Modifier.isStatic(owner.getModifiers())
                    && owner.trySetAccessible() && owner.get(cell) == tile
                    ? cell : null;
        }
    }

    private static final AdapterKey KEY = AdapterKey.INTEGRATED_DIRECT_MACHINES;
    private static final String PROVIDER = "integrated-direct-machines";
    private static final ThreadLocal<IntegratedDirectMachineActions> ACTIVE = new ThreadLocal<>();
    private static final AtomicLong NEXT_ACTION = new AtomicLong();

    private final Machine machine;
    private final ServerLevel level;
    private final BlockPos position;
    private final Block block;
    private final BlockEntity tile;
    private final Container cell;
    private final ServerPlayer actor;
    private final Inventory inventory;
    private final int selected;
    private final AbstractContainerMenu menu;
    private final ItemStack cursor;
    private final AuditBlockLocations.Frame location;
    private final ItemStack[] before;
    private final ItemStack selectedStack;
    private final ItemStack source;
    private final ItemStack stored;
    private final TransactionDirection direction;
    private final long commandCount;
    private final long when = System.currentTimeMillis();

    private boolean invalid;
    private boolean cellTouched;
    private boolean cellWritten;
    private ItemStack split;
    private ItemStack[] receipt;
    private int received;

    private IntegratedDirectMachineActions(Machine machine, ServerLevel level, BlockPos position, Block block,
            BlockEntity tile, Container cell, ServerPlayer actor, AuditBlockLocations.Frame location, long commandCount) {
        this.machine = machine;
        this.level = level;
        this.position = position.immutable();
        this.block = block;
        this.tile = tile;
        this.cell = cell;
        this.actor = actor;
        this.inventory = actor.getInventory();
        this.selected = inventory.selected;
        this.menu = actor.containerMenu;
        this.cursor = menu.getCarried().copy();
        this.location = location;
        this.commandCount = commandCount;
        this.before = snapshot(inventory);
        this.selectedStack = inventory.getSelected();
        this.source = cell.getItem(0);
        this.stored = source.copy();
        this.direction = stored.isEmpty() ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
    }

    public static void observe(Machine machine, Block block, Level level, BlockPos position, Player player,
            BlockHitResult hit, Optional<?> resolvedTile, HookGuard.Original<?> original)
            throws ReflectiveOperationException {
        long commandCount = CommandEntryCount.count();
        var outer = ACTIVE.get();
        if (outer != null) {
            outer.invalid = true;
            original.call();
            return;
        }
        if (!(level instanceof ServerLevel serverLevel) || !(player instanceof ServerPlayer actor)
                || !(resolvedTile.orElse(null) instanceof BlockEntity tile)
                || hit == null || !position.equals(hit.getBlockPos()) || !serverLevel.hasChunkAt(position)
                || serverLevel.getBlockState(position).getBlock() != block
                || !machine.blockId.equals(BuiltInRegistries.BLOCK.getKey(block))
                || !currentTile(serverLevel, position, tile)
                || PlayerActionScopes.useOnPlayerAt(serverLevel, position) != actor || CommandPresence.inCommand()) {
            original.call();
            return;
        }
        var cell = machine.ownedCell(tile);
        var location = AuditBlockLocations.capture(serverLevel, position).orElse(null);
        if (cell == null || location == null || !location.isCurrent()
                || !EventTrailManager.getInstance().admitCapture()) {
            original.call();
            return;
        }

        var custody = new IntegratedDirectMachineActions(machine, serverLevel, position, block, tile, cell, actor,
                location, commandCount);
        if (!ContainerTransactionRecordingPolicy.enabled(custody.direction)) {
            original.call();
            return;
        }
        var claim = DirectStoreClaims.claim(serverLevel, position);
        ACTIVE.set(custody);
        try {
            original.call();
        } finally {
            ACTIVE.remove();
            claim.close();
        }
        custody.finish();
    }

    private static boolean currentTile(ServerLevel level, BlockPos position, BlockEntity tile) {
        return level.getBlockEntity(position) == tile && tile.getLevel() == level && !tile.isRemoved()
                && position.equals(tile.getBlockPos()) && tile.getBlockState().getBlock() == level.getBlockState(position).getBlock();
    }

    private boolean liveActor() {
        return !invalid && !CommandPresence.inCommand() && commandCount == CommandEntryCount.count()
                && PlayerActionScopes.useOnPlayerAt(level, position) == actor && actor.getInventory() == inventory
                && inventory.selected == selected && actor.containerMenu == menu
                && ItemStack.matches(cursor, menu.getCarried());
    }

    public static void split(ItemStack stack, int count, HookGuard.Original<ItemStack> original) {
        var custody = ACTIVE.get();
        if (custody == null || !custody.liveActor() || !custody.stored.isEmpty()
                || stack != custody.selectedStack || count != 1 || custody.split != null
                || !custody.unchanged(custody.before) || !custody.cell.getItem(0).isEmpty()) {
            original.call();
            return;
        }
        ItemStack result = original.call();
        ItemStack heldBefore = custody.before[custody.selected];
        if (!result.isEmpty() && result.getCount() == 1 && ItemStack.isSameItemSameComponents(heldBefore, result)
                && custody.depositDebit()) {
            custody.split = result;
        }
    }

    public static void setSelected(Inventory inventory, int slot, ItemStack stack, HookGuard.Original<Void> original) {
        var custody = ACTIVE.get();
        boolean taking = custody != null && custody.canReceive(inventory, stack)
                && slot == custody.selected && custody.before[slot].isEmpty();
        original.call();
        if (taking && inventory.getItem(slot) == stack && ItemStack.matches(custody.stored, stack)) {
            custody.captureReceipt();
        }
    }

    public static void add(Inventory inventory, ItemStack stack, HookGuard.Original<Boolean> original) {
        var custody = ACTIVE.get();
        boolean taking = custody != null && custody.canReceive(inventory, stack)
                && !custody.before[custody.selected].isEmpty();
        original.call();
        if (taking) {
            custody.captureReceipt();
            // In creative this very call throws away what does not fit: it left the machine by this click all the same.
            if (custody.receipt != null && custody.actor.hasInfiniteMaterials() && stack.isEmpty()) {
                custody.received = custody.stored.getCount();
            }
        }
    }

    private boolean canReceive(Inventory receiving, ItemStack stack) {
        if (!liveActor() || receiving != inventory || stack != source || stored.isEmpty()
                || cell.getItem(0) != source || !ItemStack.matches(stored, source)
                || !unchanged(before) || receipt != null) return false;
        for (int slot = 0; slot < before.length; slot++) {
            if (inventory.getItem(slot) == source) return false;
        }
        return true;
    }

    private void captureReceipt() {
        var after = snapshot(inventory);
        int gain = 0;
        for (int slot = 0; slot < after.length; slot++) {
            ItemStack old = before[slot];
            ItemStack now = after[slot];
            if (ItemStack.matches(old, now)) continue;
            // Inventory.add can merge into the offhand, but cannot put a stack into an armor slot.
            if ((slot >= Inventory.INVENTORY_SIZE && slot != Inventory.SLOT_OFFHAND)
                    || !ItemStack.isSameItemSameComponents(stored, now)
                    || (!old.isEmpty() && !ItemStack.isSameItemSameComponents(stored, old))
                    || now.getCount() <= old.getCount()) return;
            int added = now.getCount() - old.getCount();
            if (added > stored.getCount() - gain) return;
            gain += added;
        }
        receipt = after;
        received = gain;
    }

    public static void setCell(Container cell, int slot, ItemStack stack, HookGuard.Original<Void> original) {
        var custody = ACTIVE.get();
        if (custody != null && (custody.cellTouched || cell != custody.cell || slot != 0)) custody.invalid = true;
        boolean ownWrite = custody != null && custody.liveActor() && (custody.stored.isEmpty()
                ? cell.getItem(0).isEmpty() && stack == custody.split && custody.depositDebit()
                : cell.getItem(0) == custody.source && stack.isEmpty()
                        && custody.receipt != null && custody.unchanged(custody.receipt));
        if (custody != null) custody.cellTouched = true;
        original.call();
        if (ownWrite) custody.cellWritten = true;
    }

    private void finish() throws ReflectiveOperationException {
        ItemStack after = cell.getItem(0);
        boolean changed = !ItemStack.matches(stored, after);
        if (!liveActor() || !level.hasChunkAt(position) || level.getBlockState(position).getBlock() != block
                || !currentTile(level, position, tile) || machine.ownedCell(tile) != cell) {
            if (changed || cellTouched) gap("Integrated machine cell changed without current click custody");
            return;
        }
        if (direction == TransactionDirection.DEPOSIT) {
            if (cellWritten && split != null && after == split && !after.isEmpty() && after.getCount() == 1
                    && ItemStack.isSameItemSameComponents(before[selected], after) && depositDebit()) {
                record(after, 1);
            } else if (changed || cellTouched || split != null) {
                gap("Integrated machine deposit could not be balanced");
            }
            return;
        }

        // A native add can take the input without giving the player all of it. In creative the whole input counts (see
        // add above); any other missing part is a gap. If the same source stays in the cell, any uncommitted remainder remains there.
        int remaining = after.isEmpty() ? 0 : after.getCount();
        int debit = stored.getCount() - remaining;
        if ((!cellWritten && after != source) || (cellWritten && !after.isEmpty())
                || (!after.isEmpty() && !ItemStack.isSameItemSameComponents(stored, after))
                || receipt == null || !unchanged(receipt) || received > debit) {
            if (changed || cellTouched) gap("Integrated machine withdrawal could not be balanced");
            return;
        }
        if (received < debit) gap("Integrated machine withdrawal remainder did not reach the player");
        if (received > 0) record(stored, received);
    }

    private boolean depositDebit() {
        ItemStack held = before[selected];
        ItemStack expected = held.copyWithCount(held.getCount() - 1);
        for (int slot = 0; slot < before.length; slot++) {
            if (!ItemStack.matches(slot == selected ? expected : before[slot], inventory.getItem(slot))) return false;
        }
        return true;
    }

    private boolean unchanged(ItemStack[] expected) {
        for (int slot = 0; slot < expected.length; slot++) {
            if (!ItemStack.matches(expected[slot], inventory.getItem(slot))) return false;
        }
        return true;
    }

    private static ItemStack[] snapshot(Inventory inventory) {
        ItemStack[] snapshot = new ItemStack[inventory.getContainerSize()];
        for (int slot = 0; slot < snapshot.length; slot++) snapshot[slot] = inventory.getItem(slot).copy();
        return snapshot;
    }

    private void record(ItemStack moved, int quantity) {
        if (!liveActor() || !ContainerTransactionRecordingPolicy.enabled(direction)) return;
        var current = location.currentLocation().orElse(null);
        var manager = EventTrailManager.getInstance();
        if (current == null || !manager.admitCapture()) return;
        BlockPos pos = current.position();
        String dim = current.dimensionId().toString();
        String reference = dim + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|" + machine.blockId;
        var target = ContainerTarget.block(dim, pos, blockName(), BackingContextKind.WORLD_BLOCK, reference);
        var evidence = new InventoryTransactionEvidence(when, actor.getUUID(), actor.getGameProfile().getName(),
                false, NEXT_ACTION.incrementAndGet(), 1L, direction, InventoryItemIdentity.of(moved), quantity,
                target, PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
        if (!ActionRecordBatch.collect(manager::tryLogAll, batch ->
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite())))) {
            AdapterFailSafe.report(KEY, "bridge:IntegratedDirectMachineActions.record",
                    new IllegalStateException("Integrated machine transfer batch was refused"));
        }
    }

    /** The clicked block's own name, such as "Squeezer"; the general name when that cannot be read. */
    private String blockName() {
        try {
            String name = block.getName().getString();
            if (!name.isBlank() && !name.equals(block.getDescriptionId())) return name;
        } catch (RuntimeException unreadable) {
            // The move is still logged, under the general name.
        }
        return KEY.displayName();
    }

    private static void gap(String detail) {
        RecordingGaps.drop(KEY, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, detail);
    }
}
