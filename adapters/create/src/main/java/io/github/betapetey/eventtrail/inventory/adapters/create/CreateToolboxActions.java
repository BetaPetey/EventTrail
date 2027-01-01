package io.github.betapetey.eventtrail.inventory.adapters.create;

import com.simibubi.create.content.equipment.toolbox.ToolboxBlockEntity;
import com.simibubi.create.content.equipment.toolbox.ToolboxInventory;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.TrailEntry;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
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
            List<Snapshot> before = begin(packet, player, candidates);
            original.run();
            if (!packet.interrupted && !before.isEmpty()) finish(packet, player, before);
        } finally {
            CURRENT.remove();
        }
    }

    private static List<Snapshot> begin(Packet packet, ServerPlayer player, Supplier<List<Toolbox>> candidates) {
        try {
            if (CommandPresence.inCommand() || !CreateOpeningScope.human(player)
                    || !RecordingGate.get().admitCapture()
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
            if (!snapshots.isEmpty()) {
                Inventory inventory = player.getInventory();
                for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                    packet.carried.add(inventory.getItem(slot).copy());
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
            if (count == null) counts.add(count = new KindCount(stack.copyWithCount(1), new LinkedHashMap<>()));
            count.forms().merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
        }
        return counts;
    }

    private static KindCount find(List<KindCount> counts, ItemStack kind, BiPredicate<ItemStack, ItemStack> sameKind) {
        for (KindCount count : counts) {
            if (sameKind.test(count.kind(), kind)) return count;
        }
        return null;
    }

    private static List<Delta> differences(Snapshot before) {
        var deltas = new ArrayList<Delta>();
        List<KindCount> after = counts(before.toolbox());
        var sameKind = before.toolbox().sameKind();
        for (KindCount old : before.counts()) {
            KindCount now = find(after, old.kind(), sameKind);
            deltas.add(new Delta(old.kind(), old.forms(), now == null ? Map.of() : now.forms()));
        }
        for (KindCount now : after) {
            if (find(before.counts(), now.kind(), sameKind) != null) continue;
            deltas.add(new Delta(now.kind(), Map.of(), now.forms()));
        }
        return deltas;
    }

    /**
     * One change as the player's own slots show it, or nothing. A row never says more than the player gave or got: the
     * Toolboxes' changes of one kind all go the same way, and the player's slots changed by at least their sum.
     *
     * <p>Belts share a compartment whatever their names are, and Create then often gives the whole compartment the name of
     * the last ones, so the Toolbox can't tell which belts came in. The player's slots can. If they gave one name only, that
     * is the name, whatever else lies in the Toolbox. If they gave several, they must have lost exactly what one Toolbox
     * got. Either way, the belts with these names must account for all that is new in the Toolbox.</p>
     */
    private static List<Moved> named(List<ItemStack> carried, Inventory inventory, List<Change> changes, Change change) {
        Delta delta = change.delta();
        int way = delta.amount() > 0 ? 1 : -1;
        // What the player's slots lost; for a take, what they got.
        var slots = new LinkedHashMap<InventoryItemIdentity, Long>();
        for (int slot = 0; slot < carried.size(); slot++) {
            ItemStack was = carried.get(slot);
            ItemStack now = inventory.getItem(slot);
            if (shares(change, was)) slots.merge(InventoryItemIdentity.of(was), (long) way * was.getCount(), Long::sum);
            if (shares(change, now)) slots.merge(InventoryItemIdentity.of(now), (long) -way * now.getCount(), Long::sum);
        }
        // By name only: Create takes a half-laid belt's mark off before a part of the stack comes back.
        var names = new LinkedHashMap<String, Long>();
        slots.forEach((form, amount) -> names.merge(form.displayName(), amount, Long::sum));
        names.values().removeIf(amount -> amount == 0);

        long put = 0;
        int toolboxes = 0;
        for (Change other : changes) {
            if (!shares(change, other.delta().kind())) continue;
            if ((other.delta().amount() > 0) != (way > 0)) return List.of();
            put += Math.abs(other.delta().amount());
            toolboxes++;
        }
        long given = names.values().stream().mapToLong(Long::longValue).sum();
        if (given < put) return List.of();
        if (names.values().stream().anyMatch(amount -> amount < 0)) return List.of();
        boolean several = names.size() > 1;
        if (several && (given != put || toolboxes > 1)) return List.of();

        long accounted = 0;
        for (var name : names.entrySet()) {
            long moved = way * delta.amount(name.getKey());
            // No packet takes two names out. Should one do so, each name has to have left the Toolbox just as it came.
            if (several && way < 0 && moved != name.getValue()) return List.of();
            accounted += moved;
        }
        if (accounted < Math.abs(delta.amount())) return List.of();

        var inside = (way > 0 ? delta.now() : delta.was()).keySet();
        var rows = new ArrayList<Moved>(names.size());
        names.forEach((name, amount) ->
                rows.add(new Moved(form(name, inside, slots), several ? amount : Math.abs(delta.amount()))));
        return rows;
    }

    /** The stack that a row shows for a name: as it lies in the Toolbox, or the player's own if Create renamed it there. */
    private static InventoryItemIdentity form(String name, Iterable<InventoryItemIdentity> inside,
            Map<InventoryItemIdentity, Long> slots) {
        InventoryItemIdentity found = null;
        for (InventoryItemIdentity form : inside) {
            if (form.displayName().equals(name) && (found == null || slots.getOrDefault(form, 0L) > 0)) found = form;
        }
        if (found != null) return found;
        return slots.entrySet().stream().filter(own -> own.getValue() > 0 && own.getKey().displayName().equals(name))
                .findFirst().orElseThrow().getKey();
    }

    private static boolean shares(Change change, ItemStack stack) {
        ItemStack kind = change.delta().kind();
        return stack.is(kind.getItem()) && change.toolbox().sameKind().test(kind, stack);
    }

    private static void finish(Packet packet, ServerPlayer player, List<Snapshot> before) {
        try {
            if (CommandPresence.inCommand() || !CreateOpeningScope.human(player)) return;
            RecordingGate manager = RecordingGate.get();
            if (!manager.admitCapture()) return;

            var changes = new ArrayList<Change>();
            for (Snapshot snapshot : before) {
                Toolbox toolbox = snapshot.toolbox();
                if (toolbox.level().getBlockEntity(toolbox.pos()) != toolbox.owner()) continue;
                ContainerTarget target = CreateBlockTargets.of(toolbox.level(), toolbox.pos(), toolbox.owner(), PROVIDER);
                if (target == null) continue;
                for (Delta delta : differences(snapshot)) {
                    if (delta.amount() != 0) changes.add(new Change(toolbox, target, delta));
                }
            }

            var rows = new ArrayList<TrailEntry>();
            long sequence = 0;
            for (Change change : changes) {
                TransactionDirection direction = change.delta().amount() > 0
                        ? TransactionDirection.DEPOSIT : TransactionDirection.WITHDRAWAL;
                if (!ContainerTransactionRecordingPolicy.enabled(direction)) continue;

                List<Moved> named = named(packet.carried, player.getInventory(), changes, change);
                if (named.isEmpty()) {
                    UniversalContainerTracker.reportUnattributableAction(null,
                            "Create Toolbox: not what the player gave or got");
                }
                for (Moved moved : named) {
                    var evidence = new InventoryTransactionEvidence(packet.when, player.getUUID(),
                            player.getGameProfile().getName(), false, packet.id, ++sequence, direction,
                            moved.form(), moved.amount(), change.target(), PROVIDER,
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
    private record Change(Toolbox toolbox, ContainerTarget target, Delta delta) {}
    private record Moved(InventoryItemIdentity form, long amount) {}

    /** All that a Toolbox holds of one kind, by its exact forms: belts of one kind can have several names. */
    private record KindCount(ItemStack kind, Map<InventoryItemIdentity, Long> forms) {}

    /** One kind in one Toolbox before and after the packet. */
    private record Delta(ItemStack kind, Map<InventoryItemIdentity, Long> was, Map<InventoryItemIdentity, Long> now) {
        long amount() {
            return count(now, form -> true) - count(was, form -> true);
        }

        long amount(String name) {
            return count(now, form -> form.displayName().equals(name)) - count(was, form -> form.displayName().equals(name));
        }

        private static long count(Map<InventoryItemIdentity, Long> forms, Predicate<InventoryItemIdentity> wanted) {
            return forms.entrySet().stream().filter(form -> wanted.test(form.getKey())).mapToLong(Map.Entry::getValue).sum();
        }
    }

    private static final class Packet {
        final long when = System.currentTimeMillis();
        final long id = NEXT_ID.incrementAndGet();
        /** The player's own slots before the packet. */
        final List<ItemStack> carried = new ArrayList<>();
        boolean interrupted;
    }
}
