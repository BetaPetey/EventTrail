package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.logistics.packager.PackagerBlockEntity;
import com.simibubi.create.content.logistics.packager.PackagerItemHandler;
import com.simibubi.create.content.logistics.packager.PackagingRequest;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import io.github.betapetey.eventtrail.EventTrailIds;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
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
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.items.IItemHandler;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Records stock withdrawals during the synchronous lifetime of a Create order packet.
 *
 * <p>The amount is what the Packager packed: Create lowers its own requests by exactly that. What the store shows less
 * of has to cover it. The store alone can't say it: where several forms of one material share one stock (a Compacting
 * Drawer), taking one Iron Ingot also shows 9 Iron Nuggets less.</p>
 */
public final class CreateLogisticsActions {
    private static final String PROVIDER = "create-stock-order";
    private static final TransactionDirection DIRECTION = TransactionDirection.WITHDRAWAL;
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ThreadLocal<Packet> CURRENT = new ThreadLocal<>();
    /**
     * False once this Create has shown that its requests can't be read: until the restart an order then counts what the store
     * lost, where that is sure ({@link #byLoss}). Its own switch, so that this never turns off anything else of
     * {@link AdapterKey#CREATE}.
     */
    private static volatile boolean requestsReadable = true;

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
            } else if (order.measuring) {
                remember(order, requests);
            }
            original.run();
            return;
        }

        order.measuring = true;
        order.interrupted = false;
        order.open.clear();
        try {
            remember(order, requests);
            Pass pass = beginPass(order, locate);
            original.run();
            if (pass != null && !order.interrupted) finishPass(order, pass);
        } finally {
            order.measuring = false;
            order.interrupted = false;
        }
    }

    /** Keeps each request with the amount still open: Create lowers it by what it packs, and drops it from its list. */
    private static void remember(Order order, List<?> requests) {
        if (!requestsReadable) return;
        try {
            for (Object entry : requests) {
                PackagingRequest request = (PackagingRequest) entry;
                order.open.putIfAbsent(request, request.getCount());
            }
        } catch (LinkageError | ClassCastException missing) {
            unreadable(missing);
        } catch (RuntimeException | StackOverflowError failure) {
            order.interrupted = true;
            failed("requests", failure);
        }
    }

    private static void unreadable(Throwable missing) {
        requestsReadable = false;
        LogManager.getLogger(EventTrailIds.MOD_ID).warn("This version of Create, or a mod that changes it, keeps EventTrail"
                + " from reading what an order packed"
                + " ({}). Orders are recorded by what the store has less. Where that can't tell the ordered items apart, such as"
                + " ingots and nuggets out of one Compacting Drawer, the order has no entry there and counts as a recording gap.",
                EventTrailDiagnostics.sanitizeLogValue(missing.getMessage(), 200));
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
            long[] lost = new long[after.length];
            for (int kind = 0; kind < after.length; kind++) lost[kind] = Math.max(0L, pass.before()[kind] - after[kind]);
            long[] packed = packed(order, pass, lost);
            var address = new Address(packager.level(), packager.position());
            var total = order.withdrawals.computeIfAbsent(address,
                    ignored -> new Withdrawal(pass.store(), new long[after.length], new long[after.length]));
            if (total.store() != pass.store()) return;
            if (packed == null) {
                order.unclear.add(address);
                return;
            }
            for (int kind = 0; kind < after.length; kind++) {
                total.packed()[kind] += packed[kind];
                total.lost()[kind] += lost[kind];
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("readAfter", failure);
        }
    }

    /** What this pass packed of each kind, by Create's own requests; {@link #byLoss} when those can't be read. */
    private static long[] packed(Order order, Pass pass, long[] lost) {
        if (!requestsReadable) return byLoss(pass, lost);
        try {
            long[] result = new long[order.kinds.size()];
            // No lambda: its hidden method would name Create's class in this class's own signatures.
            for (var open : order.open.entrySet()) {
                PackagingRequest request = open.getKey();
                for (int kind = 0; kind < result.length; kind++) {
                    if (ItemStack.isSameItemSameComponents(request.item(), order.kinds.get(kind))) {
                        result[kind] += Math.max(0, open.getValue() - request.getCount());
                        break;
                    }
                }
            }
            return result;
        } catch (LinkageError missing) {
            unreadable(missing);
            return byLoss(pass, lost);
        }
    }

    /** What the store lost; null if it showed several of the ordered kinds, and they may all come out of one stock. */
    private static long[] byLoss(Pass pass, long[] lost) {
        int shown = 0;
        boolean moved = false;
        for (int kind = 0; kind < lost.length; kind++) {
            if (pass.before()[kind] > 0) shown++;
            if (lost[kind] > 0) moved = true;
        }
        return !moved || shown < 2 || separateSlots(pass) ? lost : null;
    }

    /** The game's or Create's own store behind NeoForge's or Create's own handler: each slot holds its own items. */
    private static boolean separateSlots(Pass pass) {
        String store = pass.store().owner().getClass().getName();
        String handler = pass.packager().handler().getClass().getName();
        return (store.startsWith("net.minecraft.") || store.startsWith("com.simibubi.create."))
                && (handler.startsWith("net.neoforged.neoforge.items.") || handler.startsWith("com.simibubi.create."));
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

    /**
     * One withdrawal per store and kind. {@code whole}: null instead of leaving out a store that cannot be named.
     * A kind of which the store shows less gone than was packed is one gap; a store that shows nothing gone (a Creative
     * Crate) stays silent. Stores where nobody can say what was packed have no withdrawal, and are one gap for the order.
     */
    private static List<InventoryTransactionEvidence> evidence(Order order, boolean whole) {
        ServerPlayer player = order.player;
        var rows = new ArrayList<InventoryTransactionEvidence>();
        long sequence = 0;
        boolean unclear = false;
        for (var entry : order.withdrawals.entrySet()) {
            if (order.unclear.contains(entry.getKey())) {
                unclear = true;
                continue;
            }
            Withdrawal withdrawal = entry.getValue();
            ContainerTarget target = withdrawal.store().binding().currentTarget().orElse(null);
            if (target == null) {
                if (whole) return null;
                continue;
            }
            for (int kind = 0; kind < order.kinds.size(); kind++) {
                long amount = withdrawal.packed()[kind];
                long lost = withdrawal.lost()[kind];
                if (amount <= 0 || lost <= 0) continue;
                if (amount > lost) {
                    if (ContainerTransactionRecordingPolicy.enabled(DIRECTION)) {
                        RecordingGaps.drop(AdapterKey.CREATE, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                                "stock order: store lost less than packed");
                    }
                    continue;
                }
                rows.add(new InventoryTransactionEvidence(order.when, player.getUUID(),
                        player.getGameProfile().getName(), false, order.id, ++sequence, DIRECTION,
                        InventoryItemIdentity.of(order.kinds.get(kind)), amount, target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE));
            }
        }
        if (unclear && ContainerTransactionRecordingPolicy.enabled(DIRECTION)) {
            RecordingGaps.drop(AdapterKey.CREATE, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                    "stock order: several forms from one stock");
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
    private record Withdrawal(Store store, long[] packed, long[] lost) {}

    private static final class Order {
        final ServerPlayer player;
        final List<ItemStack> kinds;
        final long id;
        final long when;
        final Map<Address, Store> stores = new LinkedHashMap<>();
        final Map<Address, Withdrawal> withdrawals = new LinkedHashMap<>();
        /** Packagers of which a pass couldn't be told ({@link #byLoss}): their other passes alone would be too few. */
        final Set<Address> unclear = new HashSet<>();
        /** The measured pass's requests, each with its amount before the pass. By identity: Create changes them. */
        final Map<PackagingRequest, Integer> open = new IdentityHashMap<>();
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
