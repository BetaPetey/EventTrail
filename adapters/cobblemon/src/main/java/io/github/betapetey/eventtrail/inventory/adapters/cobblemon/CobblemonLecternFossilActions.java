package io.github.betapetey.eventtrail.inventory.adapters.cobblemon;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Snapshot;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Records exact player custody changes during Cobblemon lectern and fossil machine right-clicks. Creative-mode clicks
 * are recorded like survival ones. In Cobblemon 1.8.4 a take puts the Pokedex into the player's empty main hand, so the
 * ordinary exact rule writes its withdrawal; a defensive path also credits the clicking player when the lectern instead
 * spills that exact Pokedex at the block during the click (Owner Q527).
 */
public final class CobblemonLecternFossilActions {
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final AtomicLong NEXT_PACKET = new AtomicLong();
    private static final String PROVIDER = "cobblemon-direct-1.8.4";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final String POKEDEX_ITEM = "com.cobblemon.mod.common.item.PokedexItem";
    private static final String LECTERN_BLOCK = "com.cobblemon.mod.common.block.LecternBlock";
    private static final String LECTERN_ENTITY = "com.cobblemon.mod.common.block.entity.LecternBlockEntity";
    private static final String MULTIBLOCK_ENTITY = "com.cobblemon.mod.common.api.multiblock.MultiblockEntity";
    private static final String STRUCTURE_DESCRIPTOR = "Lcom/cobblemon/mod/common/api/multiblock/MultiblockStructure;";
    private static final String FOSSIL_STRUCTURE = "com.cobblemon.mod.common.block.multiblock.FossilMultiblockStructure";

    private CobblemonLecternFossilActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet open = PACKET.get();
        if (open != null) {
            open.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null || player.containerMenu != player.inventoryMenu) {
                return null;
            }
            ServerLevel level = player.serverLevel();
            Inventory inventory = player.getInventory();
            if (!level.hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0) || !ordinary(inventory)) return null;

            ItemStack handStack = player.getItemInHand(hand);
            Device device = device(level, pos, handStack, false);
            if (device == null || !level.hasChunkAt(device.rowPos())) return null;
            var frame = AuditBlockLocations.capture(level, device.rowPos()).orElse(null);
            if (frame == null || !frame.isCurrent() || !EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_PACKET.incrementAndGet();
            if (id <= 0) return null;

            BlockPos clicked = pos.immutable();
            Set<UUID> spillsBefore = device.kind() == Kind.LECTERN && device.totals().size() == 1
                    ? itemEntitiesAt(level, clicked) : Set.of();
            Packet packet = new Packet(player, level, inventory, clicked, hand, device.kind(), device.rowPos(),
                    frame, System.currentTimeMillis(), id, snapshot(device, inventory), player.isCreative(),
                    handStack.copy(), CommandEntryCount.count(), spillsBefore);
            PACKET.set(packet);
            // The general direct-store rule sees the analyzer's fossils too, and closes before this packet does.
            if (device.kind() == Kind.FOSSIL) packet.claim = DirectStoreClaims.claim(level, device.rowPos());
            packet.holder = device.holder();
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CobblemonLecternFossilActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean normalReturn) {
        if (packet == null) return;
        // Whether a move of the claimed machine's fossils still has no entry, and nothing else has counted it.
        boolean open = packet.claim != null;
        try {
            ServerPlayer player = packet.player;
            ServerLevel level = packet.level;
            if (PACKET.get() != packet || !normalReturn || !packet.valid || !eligible(player)
                    || player.serverLevel() != level || player.getInventory() != packet.inventory
                    || !ordinary(packet.inventory) || player.containerMenu != player.inventoryMenu
                    || !level.hasChunkAt(packet.pos) || player.isCreative() != packet.creative) return;
            if (!EventTrailManager.getInstance().admitCapture()) {
                open = false; // counted there
                return;
            }

            // The lectern swaps its block entity. Resolve both sides from the world, without retaining the old entity.
            Device device = device(level, packet.pos, player.getItemInHand(packet.hand), packet.lecternTake());
            if (device == null || device.kind() != packet.kind || !device.rowPos().equals(packet.rowPos)) return;
            Snapshot after = snapshot(device, packet.inventory);
            if (packet.before.equals(after)) return;
            List<Transfer> transfers = transfers(packet, after);
            if (transfers.isEmpty() || transfers.size() > 16) return;

            if (!level.hasChunkAt(packet.rowPos) || !packet.frame.isCurrent()) return;
            var frame = AuditBlockLocations.capture(level, packet.rowPos).orElse(null);
            if (frame == null || !frame.isCurrent()) return;
            AuditLocation location = frame.currentLocation().orElse(null);
            if (location == null) return;
            ContainerTarget target = target(level, packet.rowPos, packet.kind, location);
            if (!packet.valid) return;
            EventTrailManager manager = EventTrailManager.getInstance();
            ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                for (var transfer : transfers) {
                    if (!ContainerTransactionRecordingPolicy.enabled(transfer.direction())) continue;
                    var evidence = new InventoryTransactionEvidence(
                            packet.when, player.getUUID(), player.getGameProfile().getName(), false, packet.id, 1L,
                            transfer.direction(), transfer.item(), transfer.quantity(), target, PROVIDER,
                            EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            });
            open = false; // written, or refused and counted by the storage
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            open = false; // counted there
            actionNotRecorded(failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) PACKET.remove();
            if (packet.claim != null) packet.claim.close();
            if (open && fossilsMoved(packet)) {
                RecordingGaps.drop(AdapterKey.COBBLEMON, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                        "Fossil machine click that was not one finished move");
            }
        }
    }

    /** Whether the machine holds other fossils than when the click began, or is gone, or another one stands there. */
    private static boolean fossilsMoved(Packet packet) {
        Map<InventoryItemIdentity, Long> now = null;
        try {
            Device device = packet.level.hasChunkAt(packet.rowPos)
                    ? device(packet.level, packet.rowPos, ItemStack.EMPTY, false) : null;
            if (device != null && device.holder() == packet.holder) now = device.totals();
        } catch (RuntimeException | LinkageError | StackOverflowError unreadable) {
            // Nobody can say: it counts as moved.
        }
        Map<InventoryItemIdentity, Long> before = packet.before.device();
        if (now == null) {
            return ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)
                    || !before.isEmpty() && ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL);
        }
        Set<InventoryItemIdentity> items = new HashSet<>(before.keySet());
        items.addAll(now.keySet());
        for (InventoryItemIdentity item : items) {
            long change = now.getOrDefault(item, 0L) - before.getOrDefault(item, 0L);
            if (change != 0 && ContainerTransactionRecordingPolicy.enabled(
                    change > 0 ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL)) return true;
        }
        return false;
    }

    /**
     * The click's transfers: the exact custody change first; in Cobblemon 1.8.4 every put and take, the lectern take
     * into the empty main hand included, is decided there. Only a change the exact check calls non-conserving is tried
     * against the two shapes below, each giving exactly one row: the defensive Owner Q527 path, where the lectern spills
     * its Pokedex at the block during the click (a withdrawal by the clicking player), and a creative-mode put, which
     * the mod does without using up the held item (a deposit, the same row as in survival).
     */
    private static List<Transfer> transfers(Packet packet, Snapshot after) {
        var result = PhysicalInventoryActionCorrelator.correlateExact(packet.before, after, Optional.empty());
        if (result.accepted()) return result.nextEscrow().isPresent() ? List.of() : result.transfers();
        if (result.failureReason() != PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION) {
            return List.of();
        }
        Transfer spilled = lecternTakeSpilledAtTheBlock(packet, after);
        if (spilled != null) return List.of(spilled);
        Transfer put = creativePut(packet, after);
        return put == null ? List.of() : List.of(put);
    }

    /**
     * Defensive Owner Q527 path ("When a player's own click takes items out of a block that stays in place and the mod
     * spills them at the block, they count as withdrawn by that player."). Cobblemon 1.8.4 does not spill: its take puts
     * the Pokedex into the empty main hand, which the exact rule records. Proved only when the click began at the
     * Pokedex lectern, the lectern is now empty, the player's items are unchanged, no command ran during the click, and
     * exactly one item entity that was not at the lectern when the click began now holds that exact Pokedex (same item,
     * same components, same count).
     */
    private static Transfer lecternTakeSpilledAtTheBlock(Packet packet, Snapshot after) {
        if (!packet.lecternTake() || !after.device().isEmpty() || !after.player().equals(packet.before.player())) {
            return null;
        }
        if (CommandPresence.inCommand() || CommandEntryCount.count() != packet.commandCount) return null;
        var stored = packet.before.device().entrySet().iterator().next();
        int spills = 0;
        for (ItemEntity entity : packet.level.getEntitiesOfClass(ItemEntity.class, new AABB(packet.pos))) {
            if (entity.isRemoved() || packet.spillsBefore.contains(entity.getUUID())) continue;
            ItemStack stack = entity.getItem();
            if (stack.isEmpty() || stack.getCount() != stored.getValue()
                    || !InventoryItemIdentity.of(stack).equals(stored.getKey())) continue;
            spills++;
        }
        if (spills != 1) return null;
        return new Transfer(TransactionDirection.WITHDRAWAL, stored.getKey(), stored.getValue());
    }

    private static Set<UUID> itemEntitiesAt(ServerLevel level, BlockPos pos) {
        Set<UUID> present = new HashSet<>();
        for (ItemEntity entity : level.getEntitiesOfClass(ItemEntity.class, new AABB(pos))) {
            present.add(entity.getUUID());
        }
        return Set.copyOf(present);
    }

    /**
     * A creative-mode put: the mod puts one of the held item into the lectern or the fossil machine without using it
     * up. Proved only when the player stayed in creative mode, the player's items are unchanged, the held stack is
     * unchanged, the device gained exactly one of the held item and lost nothing, and no command ran during the click.
     */
    private static Transfer creativePut(Packet packet, Snapshot after) {
        if (!packet.creative || packet.handBefore.isEmpty() || !after.player().equals(packet.before.player())) {
            return null;
        }
        InventoryItemIdentity held = InventoryItemIdentity.of(packet.handBefore);
        Map<InventoryItemIdentity, Long> expected = new HashMap<>(packet.before.device());
        expected.merge(held, 1L, Math::addExact);
        if (!expected.equals(after.device())) return null;
        if (!ItemStack.matches(packet.handBefore, packet.player.getItemInHand(packet.hand))) return null;
        if (CommandPresence.inCommand() || CommandEntryCount.count() != packet.commandCount) return null;
        return new Transfer(TransactionDirection.DEPOSIT, held, 1L);
    }

    /**
     * The device at the clicked position. A vanilla lectern counts as the empty Pokedex lectern when a Pokedex is in
     * hand (a put), or, at the end of a click that began as a take from the Cobblemon lectern, whatever is in hand: the
     * mod turns the lectern back into the vanilla block when its Pokedex is taken.
     */
    private static Device device(ServerLevel level, BlockPos pos, ItemStack handStack, boolean afterLecternTake) {
        try {
            var block = level.getBlockState(pos).getBlock();
            BlockEntity entity = level.getBlockEntity(pos);
            if (block instanceof LecternBlock && (afterLecternTake || isPokedex(handStack))) {
                return new Device(Kind.LECTERN, entity, pos.immutable(), Map.of());
            }
            if (entity == null) return null;
            if (block.getClass().getName().equals(LECTERN_BLOCK)
                    && entity.getClass().getName().equals(LECTERN_ENTITY)) {
                var stack = (ItemStack) readMember(entity, "getItemStack", "()Lnet/minecraft/world/item/ItemStack;");
                if (!stack.isEmpty() && !isPokedex(stack)) return null;
                Map<InventoryItemIdentity, Long> totals = new HashMap<>();
                addStack(totals, stack);
                return new Device(Kind.LECTERN, entity, pos.immutable(), totals);
            }
            if (!isMultiblockEntity(entity)) return null;
            Object structure = readMember(entity, "getMultiblockStructure", "()" + STRUCTURE_DESCRIPTOR);
            if (structure == null || !structure.getClass().getName().equals(FOSSIL_STRUCTURE)) return null;
            var controller = (BlockPos) readMember(structure, "getControllerBlockPos", "()Lnet/minecraft/core/BlockPos;");
            if (controller == null) return null;
            var stacks = (List<?>) readMember(structure, "getFossilInventory", "()Ljava/util/List;");
            if (stacks.size() > 64) return null;
            Map<InventoryItemIdentity, Long> totals = new HashMap<>();
            for (Object stack : stacks) {
                addStack(totals, ((ItemStack) stack).copy());
            }
            return new Device(Kind.FOSSIL, structure, controller.immutable(), totals);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:CobblemonLecternFossilActions.device", failure);
            return null;
        }
    }

    private static Object readMember(Object receiver, String name, String descriptor) throws InvocationTargetException {
        Class<?> owner = receiver.getClass();
        try {
            var method = owner.getMethod(name);
            Class<?> returnType = method.getReturnType();
            // getMethod can select a covariant override of the abstract multiblock getter.
            boolean matchingReturn = descriptor.equals("()" + returnType.descriptorString())
                    || (descriptor.equals("()" + STRUCTURE_DESCRIPTOR) && implementsStructure(returnType));
            if (Modifier.isStatic(method.getModifiers()) || !matchingReturn) {
                throw new NoSuchMethodException(name + descriptor);
            }
            return method.invoke(receiver);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, descriptor, failure);
        }
    }

    private static boolean implementsStructure(Class<?> type) {
        if (type == null) return false;
        if (type.descriptorString().equals(STRUCTURE_DESCRIPTOR)) return true;
        for (Class<?> parent : type.getInterfaces()) {
            if (implementsStructure(parent)) return true;
        }
        return implementsStructure(type.getSuperclass());
    }

    private static boolean isPokedex(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem().getClass().getName().equals(POKEDEX_ITEM);
    }

    private static boolean isMultiblockEntity(BlockEntity entity) {
        for (Class<?> type = entity.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(MULTIBLOCK_ENTITY)) return true;
        }
        return false;
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean ordinary(Inventory inventory) {
        return inventory.getClass() == Inventory.class && inventory.getContainerSize() == 41;
    }

    private static Snapshot snapshot(Device device, Inventory inventory) {
        Map<InventoryItemIdentity, Long> playerTotals = new HashMap<>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            addStack(playerTotals, inventory.getItem(slot));
        }
        return Snapshot.withoutCursor(device.totals(), playerTotals);
    }

    private static void addStack(Map<InventoryItemIdentity, Long> totals, ItemStack stack) {
        if (stack == null || stack.getCount() < 0) throw new IllegalArgumentException("Invalid item stack");
        if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
    }

    private static ContainerTarget target(ServerLevel level, BlockPos rowPos, Kind kind, AuditLocation location) {
        var state = level.getBlockState(rowPos);
        String label = state.isAir() ? "" : state.getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.COBBLEMON.displayName();
        String dimension = location.dimensionId().toString();
        BlockPos pos = location.position();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|cobblemon:"
                + (kind == Kind.LECTERN ? "lectern" : "fossil-machine");
        return ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:CobblemonLecternFossilActions.finishPacket", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Cobblemon lectern or fossil machine action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics must not interrupt the interaction.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.COBBLEMON, site, failure);
    }

    private enum Kind { LECTERN, FOSSIL }

    /** {@code holder}: the lectern's block entity, or the fossil machine itself, which all its blocks share. */
    private record Device(Kind kind, Object holder, BlockPos rowPos, Map<InventoryItemIdentity, Long> totals) {}

    public static final class Packet {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final Inventory inventory;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final Kind kind;
        private final BlockPos rowPos;
        private final AuditBlockLocations.Frame frame;
        private final long when;
        private final long id;
        private final Snapshot before;
        /** Creative mode when the click began; a click that ends in another mode writes nothing. */
        private final boolean creative;
        /** A copy of the used hand's stack when the click began. */
        private final ItemStack handBefore;
        /** The command runner's entry count when the click began. */
        private final long commandCount;
        /** Item entities already at the lectern when a take began; empty for every other click. */
        private final Set<UUID> spillsBefore;
        /** The fossil machine's analyzer, claimed from the general direct-store rule; null at a lectern. */
        private DirectStoreClaims.Claim claim;
        /** {@link Device#holder} when the click began. */
        private Object holder;
        private boolean valid = true;

        private Packet(ServerPlayer player, ServerLevel level, Inventory inventory, BlockPos pos, InteractionHand hand,
                       Kind kind, BlockPos rowPos, AuditBlockLocations.Frame frame, long when, long id, Snapshot before,
                       boolean creative, ItemStack handBefore, long commandCount, Set<UUID> spillsBefore) {
            this.player = player;
            this.level = level;
            this.inventory = inventory;
            this.pos = pos;
            this.hand = hand;
            this.kind = kind;
            this.rowPos = rowPos;
            this.frame = frame;
            this.when = when;
            this.id = id;
            this.before = before;
            this.creative = creative;
            this.handBefore = handBefore;
            this.commandCount = commandCount;
            this.spillsBefore = spillsBefore;
        }

        /** The click began at the Cobblemon lectern holding its Pokedex. */
        private boolean lecternTake() {
            return kind == Kind.LECTERN && before.device().size() == 1;
        }
    }
}
