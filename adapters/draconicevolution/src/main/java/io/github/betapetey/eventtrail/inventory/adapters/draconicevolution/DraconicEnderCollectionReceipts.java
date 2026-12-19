package io.github.betapetey.eventtrail.inventory.adapters.draconicevolution;

import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.lang.StackWalker.StackFrame;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/** Correlates the pinned mining tool's own harvested buffer with personal Ender Chest custody. */
public final class DraconicEnderCollectionReceipts {
    private static final String TOOL = "com.brandon3055.draconicevolution.items.equipment.IModularMiningTool";
    private static final String MODULES = "com.brandon3055.draconicevolution.api.modules.";
    private static final String BUFFER = "com.brandon3055.brandonscore.inventory.InventoryDynamic";
    private static final StackWalker WALKER = StackWalker.getInstance();
    private static final TransactionDirection DEPOSIT = TransactionDirection.DEPOSIT;
    private static final ThreadLocal<Mining> MINING = new ThreadLocal<>();
    private static final AtomicLong ACTIONS = new AtomicLong();

    private DraconicEnderCollectionReceipts() {}

    public static boolean nativeMiningCall() {
        return WALKER.walk(stream -> {
            var path = stream.dropWhile(frame -> !at(frame,
                    "com.brandon3055.draconicevolution.handlers.ModularArmorEventHandler", "blockBreakEvent"))
                    .skip(1).dropWhile(frame -> frame.getClassName().startsWith("net.neoforged.bus.")).iterator();
            if (!path.hasNext() || !at(path.next(), "net.neoforged.neoforge.common.CommonHooks", "fireBlockBreak")) {
                return false;
            }
            boolean sawGameMode = false;
            boolean sawFrameBreak = false;
            boolean destroying = false;
            while (path.hasNext()) {
                var frame = path.next();
                if (!frame.getClassName().equals("net.minecraft.server.level.ServerPlayerGameMode")) {
                    // Our game-mode mixin brackets fireBlockBreak with this one call before destroyBlock.
                    if (!sawGameMode || sawFrameBreak || destroying
                            || !at(frame, "io.github.betapetey.eventtrail.events.platform.PlayerActionScopes",
                                    "observeFrameBreak")) return false;
                    sawFrameBreak = true;
                    continue;
                }
                sawGameMode = true;
                if (frame.getMethodName().equals("destroyBlock")) destroying = true;
                if (destroying && (frame.getMethodName().equals("handleBlockBreakAction")
                        || frame.getMethodName().equals("tick"))) return true;
            }
            return false;
        });
    }

    public static boolean nativeReceiptCall() {
        return WALKER.walk(stream -> {
            var frames = stream.dropWhile(frame -> !at(frame, MODULES + "entities.EnderCollectionEntity", "insertStacks"))
                    .limit(3).toList();
            return frames.size() == 3
                    && at(frames.get(1), MODULES + "ModuleHelper", "handleItemCollection")
                    && at(frames.get(2), TOOL, "breakAOEBlocks");
        });
    }

    private static boolean at(StackFrame frame, String owner, String method) {
        return owner.equals(frame.getClassName()) && method.equals(frame.getMethodName());
    }

    public static boolean watchingMining() {
        return MINING.get() != null;
    }

    /**
     * The pinned List.forEach consumer closes over the fresh native buffer. Its type is intentionally absent from
     * EventTrail's compile classpath. Read only the uniquely typed field on that exact hidden native lambda.
     */
    public static Field findBufferCapture(Object consumer) {
        Class<?> type = consumer.getClass();
        if (!type.isHidden() || !TOOL.equals(type.getNestHost().getName())) return null;
        Field capture = null;
        for (Field field : type.getDeclaredFields()) {
            if (!BUFFER.equals(field.getType().getName())) continue;
            if (capture != null || !Container.class.isAssignableFrom(field.getType())) return null;
            capture = field;
        }
        return capture;
    }

    public static boolean mine(Player player, ItemStack tool, BlockPos trigger, BooleanSupplier original) {
        Mining previous = MINING.get();
        if (previous != null) {
            previous.valid = false;
            return original.getAsBoolean();
        }
        if (!(player instanceof ServerPlayer miner) || !(miner.level() instanceof ServerLevel level)
                || miner.isRemoved() || miner.isSpectator() || miner.getMainHandItem() != tool || tool.isEmpty()
                || CommandPresence.inCommand()) return original.getAsBoolean();

        var actor = NeoForgePlayerProvenance.capture(miner, ActorProvenance.Causality.DIRECT, null).orElse(null);
        if (actor == null) return original.getAsBoolean();
        var frame = AuditBlockLocations.capture(level, trigger).orElse(null);
        if (frame == null) return original.getAsBoolean();

        Mining action = new Mining(miner, actor, level, tool, trigger.immutable(), frame);
        MINING.set(action);
        try {
            boolean result = original.getAsBoolean();
            if (action.current() && !action.deposits.isEmpty()) write(action);
            return result;
        } finally {
            MINING.remove();
        }
    }

    public static void beginHarvest(Player player, ItemStack tool, BlockPos trigger, Container buffer) {
        Mining action = MINING.get();
        if (action == null) return;
        if (action.buffer != null || action.player != player || action.tool != tool
                || !action.trigger.equals(trigger) || !counts(buffer).isEmpty()) {
            action.valid = false;
            return;
        }
        action.buffer = buffer;
    }

    public static void harvestBlock(Container buffer, BlockPos pos, Runnable original) {
        Mining action = MINING.get();
        if (action == null || !action.current() || action.ready || action.buffer != buffer) {
            original.run();
            return;
        }

        // A failed observation can never leave a previously measured harvest open for later custody.
        action.valid = false;
        var state = action.level.getBlockState(pos);
        var where = AuditBlockLocations.capture(action.level, pos).orElse(null);
        var before = counts(buffer);
        action.valid = true;
        original.run();
        if (!action.current()) return;
        action.valid = false;
        var after = counts(buffer);
        boolean removed = !state.isAir() && action.level.getBlockState(pos) != state;
        before.forEach((item, count) -> {
            if (after.getOrDefault(item, 0L) < count) action.unproven.add(item);
        });
        after.forEach((item, count) -> {
            long gained = count - before.getOrDefault(item, 0L);
            if (gained <= 0) return;
            if (!removed || where == null) {
                action.unproven.add(item);
                return;
            }
            action.harvested.merge(item, new Harvested(gained, where), (first, next) ->
                    new Harvested(first.units + next.units,
                            first.where.nativePosition().equals(next.where.nativePosition()) ? first.where : action.origin));
        });
        action.valid = true;
    }

    public static void finishHarvest(Container buffer) {
        Mining action = MINING.get();
        if (action != null && action.current() && action.buffer == buffer) action.ready = true;
    }

    public static int sweep(Container buffer, ItemStack ground, boolean simulate, IntSupplier original) {
        Mining action = MINING.get();
        if (action == null || !action.current() || !action.ready || action.buffer != buffer || simulate
                || ground.isEmpty()) return original.getAsInt();
        action.valid = false;
        InventoryItemIdentity item = InventoryItemIdentity.of(ground);
        long before = count(buffer, item);
        // An indistinguishable ground credit in the same buffer cannot be assigned back to the mined units.
        boolean newlyUnproven = action.unproven.add(item);
        action.valid = true;
        int remainder = original.getAsInt();
        if (newlyUnproven && action.current() && count(buffer, item) == before) action.unproven.remove(item);
        return remainder;
    }

    public static int receive(Player player, Container backing, ItemStack offered, boolean simulate,
                              IntSupplier original) {
        Mining action = MINING.get();
        if (action == null || !action.current() || !action.ready || action.player != player || simulate
                || backing == null || backing != player.getEnderChestInventory() || offered.isEmpty()
                || !containsOffer(action.buffer, offered)) return original.getAsInt();

        InventoryItemIdentity item = InventoryItemIdentity.of(offered);
        Harvested source = action.harvested.get(item);
        long alreadyCounted = action.deposits.getOrDefault(item, 0L);
        int offeredCount = offered.getCount();
        if (source == null || action.unproven.contains(item) || offeredCount > source.units - alreadyCounted
                || !action.offered.add(offered)) return original.getAsInt();

        long before = count(backing, item);
        int remainder = original.getAsInt();
        int accepted = offeredCount - remainder;
        if (remainder >= 0 && accepted > 0 && action.current() && backing == player.getEnderChestInventory()
                && count(backing, item) - before == accepted) {
            action.deposits.merge(item, (long) accepted, Long::sum);
        }
        return remainder;
    }

    private static boolean containsOffer(Container buffer, ItemStack offered) {
        for (int i = 0; i < buffer.getContainerSize(); i++) {
            if (buffer.getItem(i) == offered) return true;
        }
        return false;
    }

    private static Map<InventoryItemIdentity, Long> counts(Container store) {
        Map<InventoryItemIdentity, Long> counts = new HashMap<>();
        for (int i = 0; i < store.getContainerSize(); i++) {
            ItemStack stack = store.getItem(i);
            if (stack != null && !stack.isEmpty()) {
                counts.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Long::sum);
            }
        }
        return counts;
    }

    private static long count(Container store, InventoryItemIdentity item) {
        ItemStack identity = item.stackWithCount(1);
        long units = 0;
        for (int i = 0; i < store.getContainerSize(); i++) {
            ItemStack stack = store.getItem(i);
            if (stack != null && ItemStack.isSameItemSameComponents(stack, identity)) units += stack.getCount();
        }
        return units;
    }

    private static void write(Mining action) {
        if (!ContainerTransactionRecordingPolicy.enabled(DEPOSIT)) return;
        EventTrailManager manager = EventTrailManager.getInstance();
        if (!manager.admitCapture()) return;
        boolean captureFullMetadata = manager.canAcceptAuditWrite();
        long session = ACTIONS.incrementAndGet();
        ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            long sequence = 0;
            for (var deposit : action.deposits.entrySet()) {
                if (action.unproven.contains(deposit.getKey())) continue;
                var where = action.harvested.get(deposit.getKey()).where.currentLocation().orElse(null);
                if (where == null) continue;
                BlockPos pos = where.position();
                var target = new ContainerTarget(where.dimensionId().toString(), pos.getX(), pos.getY(), pos.getZ(),
                        "Ender Chest", AccessKind.DIRECT_INTERACTION, BackingContextKind.PLAYER_BOUND,
                        "minecraft:ender_chest:" + action.actor.playerId());
                var evidence = new InventoryTransactionEvidence(action.timestamp, action.actor.playerId(),
                        action.actor.displayName(), false, session, ++sequence, DEPOSIT, deposit.getKey(),
                        deposit.getValue(), target, "draconic-evolution-ender-collection",
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, captureFullMetadata));
            }
        });
    }

    private record Harvested(long units, AuditBlockLocations.Frame where) {}

    private static final class Mining {
        final ServerPlayer player;
        final ActorProvenance actor;
        final ServerLevel level;
        final ItemStack tool;
        final BlockPos trigger;
        final AuditBlockLocations.Frame origin;
        final long commandCount = CommandEntryCount.count();
        final long timestamp = System.currentTimeMillis();
        final Map<InventoryItemIdentity, Harvested> harvested = new HashMap<>();
        final Set<InventoryItemIdentity> unproven = new HashSet<>();
        final Map<InventoryItemIdentity, Long> deposits = new LinkedHashMap<>();
        final Set<ItemStack> offered = Collections.newSetFromMap(new IdentityHashMap<>());
        Container buffer;
        boolean ready;
        boolean valid = true;

        Mining(ServerPlayer player, ActorProvenance actor, ServerLevel level, ItemStack tool, BlockPos trigger,
               AuditBlockLocations.Frame origin) {
            this.player = player;
            this.actor = actor;
            this.level = level;
            this.tool = tool;
            this.trigger = trigger;
            this.origin = origin;
        }

        boolean current() {
            return valid && player.level() == level && !player.isRemoved() && player.getMainHandItem() == tool
                    && CommandEntryCount.count() == commandCount && !CommandPresence.inCommand();
        }
    }
}
