package io.github.betapetey.eventtrail.inventory.adapters.plonk;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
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
import net.minecraft.world.Container;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Records a Plonk deposit when the pile's growth matches what left the player's held stack. */
public final class PlonkPlacedItemsActions {
    private static final String PROVIDER = "plonk-placed-items-10.0.6";
    private static final String PLACED_ITEMS_TILE = "com.breakinblocks.plonk.common.tile.TilePlacedItems";
    private static final String PLACED_ITEMS_ITEM = "com.breakinblocks.plonk.common.item.ItemBlockPlacedItems";
    private static final String HELD_DESCRIPTOR = "(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;";
    private static final ThreadLocal<Use> USE = new ThreadLocal<>();
    private static final AtomicLong NEXT_USE = new AtomicLong();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private PlonkPlacedItemsActions() {}

    public static InteractionResult use(ItemStack stack, UseOnContext context, Supplier<InteractionResult> call) {
        Use previous = USE.get();
        if (previous != null) {
            previous.valid = false;
            return call.get();
        }

        Use use;
        try {
            use = open(stack, context);
        } catch (InvocationTargetException failure) {
            failed("adapter:PlonkPlacedItemsActions.use", failure.getTargetException());
            use = null;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:PlonkPlacedItemsActions.use", failure);
            use = null;
        }

        if (use == null) return call.get();
        USE.set(use);
        try {
            InteractionResult result = call.get();
            try {
                finish(use, stack, result);
            } catch (InvocationTargetException failure) {
                actionNotRecorded(failure.getTargetException());
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                actionNotRecorded(failure);
            }
            return result;
        } finally {
            use.valid = false;
            if (USE.get() == use) USE.remove();
        }
    }

    private static Use open(ItemStack wrapper, UseOnContext context) throws InvocationTargetException {
        if (CommandPresence.inCommand() || !(context.getPlayer() instanceof ServerPlayer player) || !eligible(player)
                || !(context.getLevel() instanceof ServerLevel level) || level != player.serverLevel()
                || wrapper == null || wrapper.isEmpty() || !EventTrailManager.getInstance().admitCapture()) return null;

        ItemStack held = heldOf(wrapper);
        if (held == null || held.isEmpty()) return null;
        long id = NEXT_USE.incrementAndGet();
        if (id <= 0) return null;

        ItemStack heldBefore = held.copy();
        GameType mode = player.gameMode.getGameModeForPlayer();
        long commandEntries = CommandEntryCount.count();
        long when = System.currentTimeMillis();
        BlockPos clicked = context.getClickedPos().immutable();
        BlockPos placed = clicked.relative(context.getClickedFace());
        return new Use(player, level, mode, commandEntries, when, id, heldBefore,
                candidate(level, clicked), candidate(level, placed));
    }

    static ItemStack heldOf(ItemStack wrapper) throws InvocationTargetException {
        if (wrapper == null || wrapper.isEmpty()) return null;
        var item = wrapper.getItem();
        Class<?> owner = item.getClass();
        if (!PLACED_ITEMS_ITEM.equals(owner.getName())) return null;

        try {
            var method = owner.getMethod("getHeldStack", ItemStack.class);
            if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != ItemStack.class) {
                throw MissingAdapterMemberException.missing(owner.getName(), "getHeldStack", HELD_DESCRIPTOR, null);
            }
            ItemStack held = (ItemStack) method.invoke(item, wrapper);
            return held == null ? ItemStack.EMPTY : held;
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), "getHeldStack", HELD_DESCRIPTOR, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), "getHeldStack", HELD_DESCRIPTOR, failure);
        }
    }

    private static Candidate candidate(ServerLevel level, BlockPos position) {
        return new Candidate(position, AuditBlockLocations.capture(level, position), totals(level, position));
    }

    private static Map<InventoryItemIdentity, PileCount> totals(ServerLevel level, BlockPos position) {
        var tile = level.getBlockEntity(position);
        if (!(tile instanceof Container pile) || !PLACED_ITEMS_TILE.equals(tile.getClass().getName())) return Map.of();

        Map<InventoryItemIdentity, PileCount> totals = new HashMap<>();
        for (int slot = 0; slot < pile.getContainerSize(); slot++) {
            ItemStack stack = pile.getItem(slot);
            if (stack.isEmpty()) continue;
            InventoryItemIdentity item = InventoryItemIdentity.of(stack);
            totals.compute(item, (identity, previous) -> previous == null
                    ? new PileCount(stack.getCount(), stack)
                    : new PileCount(previous.count + stack.getCount(), previous.sample));
        }
        return totals;
    }

    private static void finish(Use use, ItemStack wrapper, InteractionResult result) throws InvocationTargetException {
        var player = use.player;
        if (!isOpen(use) || result == null || !result.consumesAction() || commandSince(use)
                || player.gameMode.getGameModeForPlayer() != use.mode || !enabled(player)
                || player.serverLevel() != use.level
                || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)) return;

        var clickedAfter = totals(use.level, use.clicked.position);
        var placedAfter = totals(use.level, use.placed.position);
        boolean clickedChanged = changed(use.clicked.before, clickedAfter);
        boolean placedChanged = changed(use.placed.before, placedAfter);
        if (clickedChanged == placedChanged) return;

        Candidate grown = clickedChanged ? use.clicked : use.placed;
        Growth growth = singleGrowth(grown.before, clickedChanged ? clickedAfter : placedAfter);
        if (growth == null || grown.frame.isEmpty() || !grown.frame.get().isCurrent()) return;
        var location = grown.frame.get().currentLocation();
        if (location.isEmpty()) return;

        // Vanilla consumes the wrapper on a fresh survival pile. There is no held component to read then.
        ItemStack heldAfter = wrapper.isEmpty() ? ItemStack.EMPTY : heldOf(wrapper);
        if (!balances(use.heldBefore, heldAfter, growth)) return;

        // The reflective read can reenter this hook. Do not publish an invalidated observation.
        String label = pileLabel(use.level, grown.position);
        if (!isOpen(use) || commandSince(use) || player.gameMode.getGameModeForPlayer() != use.mode) return;
        publish(use, growth, label, location.get());
    }

    private static boolean changed(Map<InventoryItemIdentity, PileCount> before,
                                   Map<InventoryItemIdentity, PileCount> after) {
        if (before.size() != after.size()) return true;
        for (var entry : before.entrySet()) {
            if (entry.getValue().count != count(after, entry.getKey())) return true;
        }
        return false;
    }

    private static Growth singleGrowth(Map<InventoryItemIdentity, PileCount> before,
                                       Map<InventoryItemIdentity, PileCount> after) {
        for (var entry : before.entrySet()) {
            if (count(after, entry.getKey()) < entry.getValue().count) return null;
        }

        Growth growth = null;
        for (var entry : after.entrySet()) {
            var contents = entry.getValue();
            long delta = contents.count - count(before, entry.getKey());
            if (delta == 0) continue;
            if (growth != null || delta > contents.sample.getMaxStackSize()) return null;
            growth = new Growth(entry.getKey(), (int) delta);
        }
        return growth;
    }

    private static long count(Map<InventoryItemIdentity, PileCount> contents, InventoryItemIdentity item) {
        PileCount stored = contents.get(item);
        return stored == null ? 0 : stored.count;
    }

    private static boolean balances(ItemStack before, ItemStack after, Growth growth) {
        return after != null && (after.isEmpty() || ItemStack.isSameItemSameComponents(before, after))
                && InventoryItemIdentity.of(before).equals(growth.item)
                && before.getCount() - (after.isEmpty() ? 0 : after.getCount()) == growth.delta;
    }

    private static void publish(Use use, Growth growth, String label, AuditLocation location) {
        BlockPos position = location.position();
        String dimension = location.dimensionId().toString();
        ContainerTarget target = ContainerTarget.block(dimension, position, label, BackingContextKind.WORLD_BLOCK,
                dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ() + "|plonk");
        EventTrailManager manager = EventTrailManager.getInstance();
        ActionRecordBatch.collect(manager::tryLogAll, batch -> {
            var evidence = new InventoryTransactionEvidence(use.when, use.player.getUUID(),
                    use.player.getGameProfile().getName(), false, use.id, 1L, TransactionDirection.DEPOSIT,
                    growth.item, growth.delta, target, PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                    InventorySlotRole.STORAGE);
            batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
        });
    }

    private static String pileLabel(ServerLevel level, BlockPos position) {
        var state = level.getBlockState(position);
        if (state.isAir()) return AdapterKey.PLONK.displayName();
        String name = state.getBlock().getName().getString();
        return name.isBlank() ? AdapterKey.PLONK.displayName() : name;
    }

    private static boolean isOpen(Use use) {
        return USE.get() == use && use.valid;
    }

    private static boolean commandSince(Use use) {
        return CommandPresence.inCommand() || CommandEntryCount.count() != use.commandEntries;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator() && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:PlonkPlacedItemsActions.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Plonk placed-items deposit ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning must never affect the mod's interaction outcome.
        }
    }

    private static void failed(String site, Throwable failure) {
        try {
            AdapterFailSafe.report(AdapterKey.PLONK, site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // The mod's operation must still run if the fail-safe itself is unavailable.
        }
    }

    private record PileCount(long count, ItemStack sample) {}
    private record Candidate(BlockPos position, Optional<AuditBlockLocations.Frame> frame,
                             Map<InventoryItemIdentity, PileCount> before) {}
    private record Growth(InventoryItemIdentity item, int delta) {}

    private static final class Use {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final GameType mode;
        private final long commandEntries;
        private final long when;
        private final long id;
        private final ItemStack heldBefore;
        private final Candidate clicked;
        private final Candidate placed;
        private boolean valid = true;

        private Use(ServerPlayer player, ServerLevel level, GameType mode, long commandEntries, long when, long id,
                    ItemStack heldBefore, Candidate clicked, Candidate placed) {
            this.player = player;
            this.level = level;
            this.mode = mode;
            this.commandEntries = commandEntries;
            this.when = when;
            this.id = id;
            this.heldBefore = heldBefore;
            this.clicked = clicked;
            this.placed = placed;
        }
    }
}
