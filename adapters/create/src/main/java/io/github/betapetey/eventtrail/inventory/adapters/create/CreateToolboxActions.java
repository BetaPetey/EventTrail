package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.equipment.toolbox.ToolboxBlockEntity;
import com.simibubi.create.content.equipment.toolbox.ToolboxInventory;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/** Records changes to Create's toolbox stores during a synchronous toolbox packet. */
public final class CreateToolboxActions {
    private static final String PROVIDER = "create-toolbox";
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ThreadLocal<Packet> CURRENT = new ThreadLocal<>();

    private CreateToolboxActions() {}

    public static void equip(ServerPlayer player, BlockPos pressed, int hotbarSlot, Runnable original) {
        measure(player, () -> {
            ServerLevel level = player.serverLevel();
            var linkedEntry = player.getPersistentData().getCompound("CreateToolboxData")
                    .getCompound(String.valueOf(hotbarSlot));
            BlockPos linked = NbtUtils.readBlockPos(linkedEntry, "Pos").orElse(null);

            var toolboxes = new ArrayList<Toolbox>(2);
            Toolbox pressedToolbox = resolve(level, pressed);
            if (pressedToolbox != null) toolboxes.add(pressedToolbox);
            if (linked != null && !linked.equals(pressed)) {
                Toolbox linkedToolbox = resolve(level, linked);
                if (linkedToolbox != null) toolboxes.add(linkedToolbox);
            }
            return toolboxes;
        }, original);
    }

    public static void disposeAll(ServerPlayer player, BlockPos pressed, Runnable original) {
        measure(player, () -> {
            Toolbox toolbox = resolve(player.serverLevel(), pressed);
            return toolbox == null ? List.of() : List.of(toolbox);
        }, original);
    }

    private static Toolbox resolve(ServerLevel level, BlockPos pos) {
        if (pos == null || !(level.getBlockEntity(pos) instanceof ToolboxBlockEntity owner)) return null;
        var handler = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, level.getBlockState(pos), owner, null);
        if (!(handler instanceof ToolboxInventory inventory)) return null;
        return new Toolbox(level, pos.immutable(), owner, inventory, CreateToolboxActions::sameKind);
    }

    static boolean sameKind(ItemStack first, ItemStack second) {
        return ItemStack.isSameItemSameComponents(first, second)
                || (first.isStackable() && second.isStackable()
                    && ToolboxInventory.canItemsShareCompartment(first, second));
    }

    static void measure(ServerPlayer player, Supplier<List<Toolbox>> candidates, Runnable original) {
        Packet outer = CURRENT.get();
        if (outer != null) {
            outer.interrupted = true;
            original.run();
            return;
        }
        Packet packet = new Packet();
        CURRENT.set(packet);
        try {
            List<Snapshot> before = begin(player, candidates);
            original.run();
            if (!packet.interrupted && !before.isEmpty()) finish(packet, player, before);
        } finally {
            CURRENT.remove();
        }
    }

    private static List<Snapshot> begin(ServerPlayer player, Supplier<List<Toolbox>> candidates) {
        try {
            if (CommandPresence.inCommand() || !CreateOpeningScope.human(player)
                    || !EventTrailManager.getInstance().admitCapture()
                    || (!ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)
                        && !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL))) {
                return List.of();
            }

            var seen = new HashSet<Address>();
            var snapshots = new ArrayList<Snapshot>(2);
            for (Toolbox toolbox : candidates.get()) {
                if (seen.add(new Address(toolbox.level(), toolbox.pos()))) {
                    snapshots.add(new Snapshot(toolbox, counts(toolbox)));
                }
            }
            return snapshots;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("begin", failure);
            return List.of();
        }
    }

    private static List<KindCount> counts(Toolbox toolbox) {
        var counts = new ArrayList<KindCount>();
        IItemHandler handler = toolbox.handler();
        for (int slot = 0; slot < handler.getSlots(); slot++) {
            ItemStack stack = handler.getStackInSlot(slot);
            if (stack.isEmpty()) continue;

            KindCount count = find(counts, stack, toolbox.sameKind());
            if (count == null) counts.add(new KindCount(stack.copyWithCount(1), stack.getCount()));
            else count.amount += stack.getCount();
        }
        return counts;
    }

    private static KindCount find(List<KindCount> counts, ItemStack kind, BiPredicate<ItemStack, ItemStack> sameKind) {
        for (KindCount count : counts) {
            if (sameKind.test(count.kind, kind)) return count;
        }
        return null;
    }

    private static List<KindCount> differences(Snapshot before) {
        var deltas = new ArrayList<KindCount>();
        List<KindCount> after = counts(before.toolbox());
        var sameKind = before.toolbox().sameKind();
        for (KindCount old : before.counts()) {
            KindCount now = find(after, old.kind, sameKind);
            if (now == null) deltas.add(new KindCount(old.kind, -old.amount));
            else {
                long delta = now.amount - old.amount;
                deltas.add(new KindCount(delta > 0 ? now.kind : old.kind, delta));
            }
        }
        for (KindCount now : after) {
            if (find(before.counts(), now.kind, sameKind) == null) deltas.add(now);
        }
        return deltas;
    }

    private static ContainerTarget bind(Toolbox toolbox) {
        ServerLevel level = toolbox.level();
        BlockPos pos = toolbox.pos();
        String dimension = level.dimension().location().toString();
        String label = level.getBlockState(pos).getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.CREATE.displayName();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|" + PROVIDER;
        ContainerTarget nativeTarget = ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
        return PhysicalContainerLocationBinding.capture(level, nativeTarget, List.of(toolbox.owner()), () -> true)
                .flatMap(PhysicalContainerLocationBinding::currentTarget).orElse(null);
    }

    private static void finish(Packet packet, ServerPlayer player, List<Snapshot> before) {
        try {
            if (CommandPresence.inCommand() || !CreateOpeningScope.human(player)) return;
            EventTrailManager manager = EventTrailManager.getInstance();
            if (!manager.admitCapture()) return;

            var rows = new ArrayList<AuditRecord>();
            long sequence = 0;
            for (Snapshot snapshot : before) {
                Toolbox toolbox = snapshot.toolbox();
                if (toolbox.level().getBlockEntity(toolbox.pos()) != toolbox.owner()) continue;
                ContainerTarget target = bind(toolbox);
                if (target == null) continue;
                for (KindCount delta : differences(snapshot)) {
                    if (delta.amount == 0) continue;
                    TransactionDirection direction = delta.amount > 0
                            ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
                    if (!ContainerTransactionRecordingPolicy.enabled(direction)) continue;

                    var evidence = new InventoryTransactionEvidence(packet.when, player.getUUID(),
                            player.getGameProfile().getName(), false, packet.id, ++sequence, direction,
                            InventoryItemIdentity.of(delta.kind), Math.abs(delta.amount), target, PROVIDER,
                            EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    rows.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            }
            if (!packet.interrupted && !rows.isEmpty()
                    && !ActionRecordBatch.collect(manager::tryLogAll, batch -> batch.addAll(rows))) {
                failed("finish", new IllegalStateException("Create toolbox transfer batch was refused"));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("finish", failure);
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE, "adapter:CreateToolboxActions." + site, failure);
    }

    record Toolbox(ServerLevel level, BlockPos pos, BlockEntity owner, IItemHandler handler,
            BiPredicate<ItemStack, ItemStack> sameKind) {}
    private record Address(ServerLevel level, BlockPos pos) {}
    private record Snapshot(Toolbox toolbox, List<KindCount> counts) {}

    private static final class Packet {
        final long when = System.currentTimeMillis();
        final long id = NEXT_ID.incrementAndGet();
        boolean interrupted;
    }

    private static final class KindCount {
        final ItemStack kind;
        long amount;

        KindCount(ItemStack kind, long amount) {
            this.kind = kind;
            this.amount = amount;
        }
    }
}
