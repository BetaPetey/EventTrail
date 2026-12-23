package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.PackagerItemHandler;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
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
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Records stock withdrawals during the synchronous lifetime of a Create order packet. */
public final class CreateLogisticsActions {
    private static final String PROVIDER = "create-stock-order";
    private static final TransactionDirection DIRECTION = TransactionDirection.WITHDRAWAL;
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ThreadLocal<Packet> CURRENT = new ThreadLocal<>();

    private CreateLogisticsActions() {}

    public static void packet(ServerPlayer player, PackageOrderWithCrafts order, boolean encodeRequester,
            Runnable original) {
        order(player, encodeRequester,
                () -> order == null ? List.of() : order.stacks().stream().map(entry -> entry.stack).toList(),
                original);
    }

    static void order(ServerPlayer player, boolean encodeRequester, Supplier<List<ItemStack>> requested,
            Runnable original) {
        order(player, encodeRequester, requested, original, null);
    }

    /**
     * With {@code held}, nothing is written on return: the caller gets the order's rows to be, to publish only once
     * its own checks pass. The rows are null when a store that lost goods cannot be named any more.
     */
    static void order(ServerPlayer player, boolean encodeRequester, Supplier<List<ItemStack>> requested,
            Runnable original, Consumer<Supplier<List<InventoryTransactionEvidence>>> held) {
        Packet prior = CURRENT.get();
        Order order = null;
        try {
            if (prior == null && !encodeRequester && !CommandPresence.inCommand()
                    && CreateOpeningScope.human(player) && EventTrailManager.getInstance().admitCapture()) {
                List<ItemStack> kinds = distinctKinds(requested.get());
                long id = NEXT_ID.incrementAndGet();
                if (!kinds.isEmpty() && id > 0) order = new Order(player, kinds, id, System.currentTimeMillis());
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("order", failure);
        }
        if (prior != null && prior.order() != null && prior.order().measuring) {
            // A re-entrant packet may extract from the outer pass's handler under a different actor.
            prior.order().interrupted = true;
        }
        CURRENT.set(new Packet(order));
        try {
            original.run();
        } finally {
            if (prior == null) CURRENT.remove(); else CURRENT.set(prior);
        }
        if (order == null) return;
        if (held == null) write(order);
        else {
            Order done = order;
            held.accept(() -> evidence(done, true));
        }
    }

    public static void packagerPass(PackagerBlockEntity packager, List<?> requests, Runnable original) {
        measure(requests, () -> {
            if (!(packager.getLevel() instanceof ServerLevel level) || packager.isRemoved()) return null;
            IItemHandler handler = packager.targetInventory.getInventory();
            if (handler == null || handler instanceof PackagerItemHandler) return null;
            return new Packager(level, packager.getBlockPos().immutable(), targetPosition(packager), handler);
        }, original);
    }

    static BlockPos targetPosition(PackagerBlockEntity packager) {
        return packager.targetInventory.getTarget().getOpposite().getPos();
    }

    static void measure(List<?> requests, Supplier<Packager> locate, Runnable original) {
        Packet packet = CURRENT.get();
        Order order = packet == null ? null : packet.order();
        if (order == null) {
            original.run();
            return;
        }
        boolean unowned = requests == null || CommandPresence.inCommand();
        if (unowned || order.measuring) {
            if (unowned && order.measuring) {
                order.interrupted = true;
            }
            original.run();
            return;
        }

        order.measuring = true;
        order.interrupted = false;
        try {
            Pass pass = beginPass(order, locate);
            original.run();
            if (pass != null && !order.interrupted) finishPass(order, pass);
        } finally {
            order.measuring = false;
            order.interrupted = false;
        }
    }

    private static Pass beginPass(Order order, Supplier<Packager> locate) {
        try {
            Packager packager = locate.get();
            if (packager == null || packager.handler() == null) return null;
            Address target = new Address(packager.level(), packager.targetPosition());
            var store = order.stores.computeIfAbsent(target, CreateLogisticsActions::bind);
            if (store == null || target.level().getBlockEntity(target.pos()) != store.owner()) return null;
            return new Pass(packager, store, counts(packager.handler(), order.kinds));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("readBefore", failure);
            return null;
        }
    }

    private static void finishPass(Order order, Pass pass) {
        try {
            if (CommandPresence.inCommand()) return;
            Packager packager = pass.packager();
            long[] after = counts(packager.handler(), order.kinds);
            var address = new Address(packager.level(), packager.position());
            var total = order.withdrawals.computeIfAbsent(address,
                    ignored -> new Withdrawal(pass.store(), new long[after.length]));
            if (total.store() != pass.store()) return;
            for (int kind = 0; kind < after.length; kind++) {
                total.amounts()[kind] += Math.max(0L, pass.before()[kind] - after[kind]);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("readAfter", failure);
        }
    }

    private static List<ItemStack> distinctKinds(List<ItemStack> requested) {
        var kinds = new ArrayList<ItemStack>();
        for (ItemStack stack : requested) {
            if (stack == null || stack.isEmpty()
                    || kinds.stream().anyMatch(kind -> ItemStack.isSameItemSameComponents(stack, kind))) continue;
            kinds.add(stack.copyWithCount(1));
        }
        return kinds;
    }

    static long[] counts(IItemHandler handler, List<ItemStack> kinds) {
        long[] result = new long[kinds.size()];
        int slots = handler.getSlots();
        for (int slot = 0; slot < slots; slot++) {
            ItemStack held = handler.getStackInSlot(slot);
            if (held.isEmpty()) continue;
            for (int kind = 0; kind < kinds.size(); kind++) {
                if (ItemStack.isSameItemSameComponents(held, kinds.get(kind))) {
                    result[kind] += held.getCount();
                    break;
                }
            }
        }
        return result;
    }

    private static Store bind(Address target) {
        ServerLevel level = target.level();
        BlockPos pos = target.pos();
        BlockEntity owner = level.getBlockEntity(pos);
        if (owner == null) return null;
        String dimension = level.dimension().location().toString();
        String label = DisplayNameResolver.blockDisplayName(level.getBlockState(pos).getBlock());
        if (label == null || label.isBlank()) label = AdapterKey.CREATE.displayName();
        String key = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|create-stock-order";
        ContainerTarget nativeTarget = ContainerTarget.block(dimension, pos, label, BackingContextKind.WORLD_BLOCK, key);
        return PhysicalContainerLocationBinding.capture(level, nativeTarget, List.of(owner), () -> true)
                .map(binding -> new Store(owner, binding)).orElse(null);
    }

    private static void write(Order order) {
        try {
            ServerPlayer player = order.player;
            if (order.withdrawals.isEmpty() || CommandPresence.inCommand() || !CreateOpeningScope.human(player)
                    || !ContainerTransactionRecordingPolicy.enabled(DIRECTION)) return;
            EventTrailManager manager = EventTrailManager.getInstance();
            if (!manager.admitCapture()) return;
            var rows = new ArrayList<AuditRecord>();
            for (InventoryTransactionEvidence evidence : evidence(order, false)) {
                rows.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            }
            if (!rows.isEmpty() && !ActionRecordBatch.collect(manager::tryLogAll, batch -> batch.addAll(rows))) {
                failed("write", new IllegalStateException("Create stock order withdrawal batch was refused"));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("write", failure);
        }
    }

    /** One withdrawal per store and kind. {@code whole}: null instead of leaving out a store that cannot be named. */
    private static List<InventoryTransactionEvidence> evidence(Order order, boolean whole) {
        ServerPlayer player = order.player;
        var rows = new ArrayList<InventoryTransactionEvidence>();
        long sequence = 0;
        for (Withdrawal withdrawal : order.withdrawals.values()) {
            ContainerTarget target = withdrawal.store().binding().currentTarget().orElse(null);
            if (target == null) {
                if (whole) return null;
                continue;
            }
            for (int kind = 0; kind < order.kinds.size(); kind++) {
                long amount = withdrawal.amounts()[kind];
                if (amount <= 0) continue;
                rows.add(new InventoryTransactionEvidence(order.when, player.getUUID(),
                        player.getGameProfile().getName(), false, order.id, ++sequence, DIRECTION,
                        InventoryItemIdentity.of(order.kinds.get(kind)), amount, target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE));
            }
        }
        return rows;
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.CREATE, "adapter:CreateLogisticsActions." + site, failure);
    }

    record Packager(ServerLevel level, BlockPos position, BlockPos targetPosition, IItemHandler handler) {}
    private record Packet(Order order) {}
    private record Address(ServerLevel level, BlockPos pos) {}
    private record Store(BlockEntity owner, PhysicalContainerLocationBinding binding) {}
    private record Pass(Packager packager, Store store, long[] before) {}
    private record Withdrawal(Store store, long[] amounts) {}

    private static final class Order {
        final ServerPlayer player;
        final List<ItemStack> kinds;
        final long id;
        final long when;
        final Map<Address, Store> stores = new LinkedHashMap<>();
        final Map<Address, Withdrawal> withdrawals = new LinkedHashMap<>();
        boolean measuring;
        boolean interrupted;

        Order(ServerPlayer player, List<ItemStack> kinds, long id, long when) {
            this.player = player;
            this.kinds = kinds;
            this.id = id;
            this.when = when;
        }
    }
}
