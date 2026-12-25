package io.github.betapetey.eventtrail.inventory.adapters.sgjourney;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.adapters.hooks.HookGuard;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.UnprovenOwner;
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
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Records player cover transfers for Stargate Journey 0.6.54. */
public final class SgJourneyCoverActions {
    private static final String STARGATE_BLOCK =
            "net.povstalec.sgjourney.common.blocks.stargate.AbstractStargateBlock";
    private static final String STARGATE_COVER = "net.povstalec.sgjourney.common.sgjourney.StargateBlockCover";
    private static final String PART_DESCRIPTOR = "Lnet/minecraft/world/level/block/state/properties/EnumProperty;";
    private static final String COVER_DESCRIPTOR = "(Lnet/minecraft/world/level/BlockGetter;"
            + "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)Ljava/util/Optional;";
    private static final String STATES_DESCRIPTOR = "Ljava/util/HashMap;";
    private static final String PROVIDER = "sgjourney-cover-0.6.54";
    private static final String READ_SITE = "adapter:SgJourneyCoverActions.read";
    private static final String PLACE_SITE = "adapter:SgJourneyCoverActions.place";
    private static final String MINE_SITE = "adapter:SgJourneyCoverActions.mine";
    private static final int MAX_DROP_STACKS = 64;
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final ThreadLocal<Action> OPEN = new ThreadLocal<>();
    private static final AtomicLong NEXT_ACTION = new AtomicLong();

    private SgJourneyCoverActions() {
    }

    public static boolean place(Player player, ItemStack stack, BlockState state, Level level, BlockPos pos,
                                InteractionHand hand, HookGuard.Original<Boolean> once) {
        return place(player, stack, state, level, pos, hand, once::call);
    }

    static boolean place(Player player, ItemStack stack, BlockState state, Level level, BlockPos pos,
                         InteractionHand hand, Supplier<Boolean> original) {
        Placement placement = beginPlacement(player, stack, state, level, pos, hand);
        if (placement == null) return original.get();
        Action action = placement.action();
        try {
            boolean result = original.get();
            if (result) finishPlacement(placement, stack);
            return result;
        } finally {
            close(action);
        }
    }

    public static void mine(BlockEvent.BreakEvent event, Runnable original) {
        Mining mining = beginMining(event);
        if (mining == null) {
            original.run();
            return;
        }
        Action action = mining.action();
        try {
            original.run();
            finishMining(mining);
        } finally {
            close(action);
        }
    }

    private static Placement beginPlacement(Player player, ItemStack stack, BlockState state, Level level,
                                            BlockPos pos, InteractionHand hand) {
        if (invalidateOpen()) return null;
        try {
            if (!(player instanceof ServerPlayer actor) || !eligible(actor) || level != actor.serverLevel()
                    || state == null || stack == null || stack.isEmpty() || hand == null
                    || actor.getItemInHand(hand) != stack || !(stack.getItem() instanceof BlockItem item)) return null;
            if (!isStargate(state.getBlock())) return null;
            Action action = capture(actor, actor.serverLevel(), pos, state, TransactionDirection.DEPOSIT);
            if (action == null) return null;
            ItemStack handBefore = action.creative() ? stack.copy() : null;
            var placement = new Placement(action, item, stack.getCount(), stack.copyWithCount(1), hand, handBefore);
            OPEN.set(action);
            return placement;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(PLACE_SITE, failure);
            return null;
        }
    }

    private static Mining beginMining(BlockEvent.BreakEvent event) {
        try {
            if (event == null) return null;
            BlockState state = event.getState();
            if (state == null || !isStargate(state.getBlock())) return null;
            if (invalidateOpen()) return null;
            if (!(event.getPlayer() instanceof ServerPlayer actor) || !eligible(actor)
                    || event.getLevel() != actor.serverLevel()) return null;
            Action action = capture(actor, actor.serverLevel(), event.getPos(), state, TransactionDirection.WITHDRAWAL);
            if (action == null) return null;
            Set<UUID> beforeDrops = new HashSet<>();
            for (ItemEntity entity : action.level.getEntitiesOfClass(ItemEntity.class, new AABB(action.pos))) {
                beforeDrops.add(entity.getUUID());
            }
            ItemStack handBefore = action.creative() ? actor.getMainHandItem().copy() : null;
            var mining = new Mining(action, beforeDrops, handBefore);
            OPEN.set(action);
            return mining;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(MINE_SITE, failure);
            return null;
        }
    }

    private static Action capture(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state,
                                  TransactionDirection direction) {
        if (pos == null) return null;
        GameType mode = player.gameMode.getGameModeForPlayer();
        if (mode == null) return null;
        long commandCount = 0L;
        if (mode == GameType.CREATIVE) {
            if (CommandPresence.inCommand()) return null;
            commandCount = CommandEntryCount.count();
        }
        BlockPos point = pos.immutable();
        if (!level.hasChunkAt(point) || !player.canInteractWithBlock(point, 1.0)) return null;
        AuditBlockLocations.Frame frame = AuditBlockLocations.capture(level, point).orElse(null);
        if (frame == null || !frame.isCurrent() || !ContainerTransactionRecordingPolicy.enabled(direction)
                || !EventTrailManager.getInstance().admitCapture()) return null;
        Block block = state.getBlock();
        Cover before = read(block, level, state, point);
        if (before == null || (before.state() == null) != (direction == TransactionDirection.DEPOSIT)) return null;
        long id = NEXT_ACTION.incrementAndGet();
        if (id <= 0) return null;
        String label = level.getBlockState(point).getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.SGJOURNEY.displayName();
        if (mode == GameType.CREATIVE && direction == TransactionDirection.DEPOSIT
                && before.states().containsKey(before.part())) return null;
        return new Action(player, level, point, block, frame, before, System.currentTimeMillis(), id, label, mode,
                commandCount);
    }

    private static void finishPlacement(Placement placement, ItemStack stack) {
        Action action = placement.action();
        try {
            if (!current(action, TransactionDirection.DEPOSIT)) return;
            if (!action.creative() && stack.getCount() != placement.count() - 1) return;
            Cover after = coverAfter(action);
            if (after == null || after.state() == null || after.state().getBlock() != placement.item().getBlock()) return;
            if (action.creative() && (!action.onlyObservedPartChanged(after, 1)
                    || !ItemStack.matches(placement.handBefore(), action.player.getItemInHand(placement.hand())))) return;
            publish(action, TransactionDirection.DEPOSIT, List.of(placement.oneItem()));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(PLACE_SITE, failure);
        }
    }

    private static void finishMining(Mining mining) {
        Action action = mining.action();
        try {
            if (!current(action, TransactionDirection.WITHDRAWAL)) return;
            Cover after = coverAfter(action);
            if (after == null || after.state() != null) return;
            if (action.creative()) {
                finishCreativeMining(mining, after);
                return;
            }
            List<ItemStack> drops = action.level.getEntitiesOfClass(ItemEntity.class, new AABB(action.pos)).stream()
                    .filter(entity -> !entity.isRemoved() && !mining.beforeDrops().contains(entity.getUUID()))
                    .sorted(Comparator.comparingInt(ItemEntity::getId))
                    .map(ItemEntity::getItem)
                    .filter(stack -> !stack.isEmpty())
                    .limit(MAX_DROP_STACKS + 1L)
                    .map(ItemStack::copy)
                    .toList();
            if (drops.size() > MAX_DROP_STACKS) {
                warnNotRecorded("more than " + MAX_DROP_STACKS + " drop stacks in the cover's cell");
                return;
            }
            if (!drops.isEmpty()) publish(action, TransactionDirection.WITHDRAWAL, drops);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(MINE_SITE, failure);
        }
    }

    private static void finishCreativeMining(Mining mining, Cover after) {
        Action action = mining.action();
        if (after.states().containsKey(after.part()) || !action.onlyObservedPartChanged(after, -1)
                || !ItemStack.matches(mining.handBefore(), action.player.getMainHandItem())) return;
        for (ItemEntity entity : action.level.getEntitiesOfClass(ItemEntity.class, new AABB(action.pos))) {
            if (!entity.isRemoved() && !mining.beforeDrops().contains(entity.getUUID())) return;
        }
        Block coveredBlock = action.before.state().getBlock();
        if (!(coveredBlock.asItem() instanceof BlockItem item) || item.getBlock() != coveredBlock) return;
        ItemStack withdrawn = new ItemStack(item);
        if (!withdrawn.isEmpty()) publish(action, TransactionDirection.WITHDRAWAL, List.of(withdrawn));
    }

    private static Cover coverAfter(Action action) {
        BlockState state = action.level.getBlockState(action.pos);
        if (state.getBlock() != action.block) return null;
        Cover after = read(action.block, action.level, state, action.pos);
        // An absent cover object or a replaced map does not prove that the observed entry was removed.
        return after != null && after.states() == action.before.states()
                && after.part().equals(action.before.part()) ? after : null;
    }

    private static boolean current(Action action, TransactionDirection direction) {
        return isOpen(action) && action.player.serverLevel() == action.level && action.level.hasChunkAt(action.pos)
                && ContainerTransactionRecordingPolicy.enabled(direction) && enabled(action.player)
                && action.player.gameMode.getGameModeForPlayer() == action.mode && action.commandWindowClear();
    }

    private static void publish(Action action, TransactionDirection direction, List<ItemStack> stacks) {
        // The reflective read can reenter a hook. Check the same open action again before assembling rows.
        if (!isOpen(action) || action.player.serverLevel() != action.level
                || !ContainerTransactionRecordingPolicy.enabled(direction)) return;
        var location = action.frame.currentLocation().orElse(null);
        if (location == null || !isOpen(action) || action.player.gameMode.getGameModeForPlayer() != action.mode
                || !action.commandWindowClear()) return;
        BlockPos position = location.position();
        String dimension = location.dimensionId().toString();
        ContainerTarget target = ContainerTarget.block(dimension, position, action.label, BackingContextKind.WORLD_BLOCK,
                dimension + "|" + position.getX() + "," + position.getY() + "," + position.getZ() + "|sgjourney:cover");
        EventTrailManager manager = EventTrailManager.getInstance();
        ActionRecordBatch.collect(rows -> isOpen(action) && action.player.gameMode.getGameModeForPlayer() == action.mode
                && action.commandWindowClear() && manager.tryLogAll(rows), batch -> {
            for (ItemStack stack : stacks) {
                var evidence = new InventoryTransactionEvidence(action.when, action.player.getUUID(),
                        action.player.getGameProfile().getName(), false, action.id, 1L,
                        direction, InventoryItemIdentity.of(stack), stack.getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            }
        });
    }

    private static boolean isStargate(Block block) {
        for (Class<?> type = block.getClass(); type != null; type = type.getSuperclass()) {
            if (STARGATE_BLOCK.equals(type.getName())) return true;
        }
        return false;
    }

    private static Cover read(Block block, Level level, BlockState state, BlockPos pos) {
        try {
            if (!isStargate(block)) return null;
            Class<?> owner = block.getClass();
            var property = (Property<?>) readField(owner, "PART", PART_DESCRIPTOR, EnumProperty.class, null);
            Object part = state.getValue(property);
            Object cover = readCoverObject(block, level, state, pos).orElse(null);
            if (cover == null) return null;
            if (!STARGATE_COVER.equals(cover.getClass().getName())) {
                throw MissingAdapterMemberException.missing(STARGATE_COVER, "blockStates", STATES_DESCRIPTOR, null);
            }
            var states = (HashMap<?, ?>) readField(cover.getClass(), "blockStates", STATES_DESCRIPTOR, HashMap.class, cover);
            return new Cover(states, part, (BlockState) states.get(part));
        } catch (InvocationTargetException failure) {
            actionNotRecorded(READ_SITE, failure.getTargetException());
            return null;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(READ_SITE, failure);
            return null;
        }
    }

    private static Optional<?> readCoverObject(Block block, Level level, BlockState state, BlockPos pos)
            throws InvocationTargetException {
        Class<?> owner = block.getClass();
        try {
            var method = owner.getMethod("getBlockCover", BlockGetter.class, BlockState.class, BlockPos.class);
            if (method.getReturnType() != Optional.class || Modifier.isStatic(method.getModifiers())) {
                throw MissingAdapterMemberException.missing(owner.getName(), "getBlockCover", COVER_DESCRIPTOR, null);
            }
            return (Optional<?>) method.invoke(block, level, state, pos);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), "getBlockCover", COVER_DESCRIPTOR, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), "getBlockCover", COVER_DESCRIPTOR, failure);
        }
    }

    private static Object readField(Class<?> owner, String name, String descriptor, Class<?> type, Object receiver) {
        try {
            var field = owner.getField(name);
            if (field.getType() != type || Modifier.isStatic(field.getModifiers()) != (receiver == null)) {
                throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, null);
            }
            return field.get(receiver);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, descriptor, failure);
        }
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player
                && !UnprovenOwner.names(player);
    }

    private static boolean invalidateOpen() {
        Action previous = OPEN.get();
        if (previous == null) return false;
        previous.valid = false;
        return true;
    }

    private static boolean isOpen(Action action) {
        return action.valid && OPEN.get() == action;
    }

    private static void close(Action action) {
        action.valid = false;
        if (OPEN.get() == action) OPEN.remove();
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.SGJOURNEY, site, failure);
    }

    private static void actionNotRecorded(String site, Throwable failure) {
        failed(site, failure);
        warnNotRecorded(EventTrailDiagnostics.safeFailureSummary(failure));
    }

    private static void warnNotRecorded(String reason) {
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Stargate Journey cover action ({}). None of its rows was written. "
                            + "suppressed {} such failure(s) since the last warning",
                    reason, emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning must never affect the mod's interaction outcome.
        }
    }

    private record Cover(HashMap<?, ?> states, Object part, BlockState state) {
    }

    private record Placement(Action action, BlockItem item, int count, ItemStack oneItem, InteractionHand hand,
                             ItemStack handBefore) {
    }

    private record Mining(Action action, Set<UUID> beforeDrops, ItemStack handBefore) {
    }

    private static final class Action {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final Block block;
        private final AuditBlockLocations.Frame frame;
        private final Cover before;
        private final long when;
        private final long id;
        private final String label;
        private final GameType mode;
        private final long commandCount;
        private final Map<?, ?> beforeStates;
        private boolean valid = true;

        private Action(ServerPlayer player, ServerLevel level, BlockPos pos, Block block, AuditBlockLocations.Frame frame,
                       Cover before, long when, long id, String label, GameType mode, long commandCount) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.block = block;
            this.frame = frame;
            this.before = before;
            this.when = when;
            this.id = id;
            this.label = label;
            this.mode = mode;
            this.commandCount = commandCount;
            this.beforeStates = creative() ? new HashMap<>(before.states()) : null;
        }

        private boolean creative() {
            return mode == GameType.CREATIVE;
        }

        private boolean commandWindowClear() {
            return !creative() || !CommandPresence.inCommand() && CommandEntryCount.count() == commandCount;
        }

        private boolean onlyObservedPartChanged(Cover after, int sizeChange) {
            if (after.states().size() != beforeStates.size() + sizeChange) return false;
            for (var entry : beforeStates.entrySet()) {
                Object part = entry.getKey();
                if (!before.part().equals(part)
                        && (!after.states().containsKey(part) || after.states().get(part) != entry.getValue())) return false;
            }
            return true;
        }
    }
}
