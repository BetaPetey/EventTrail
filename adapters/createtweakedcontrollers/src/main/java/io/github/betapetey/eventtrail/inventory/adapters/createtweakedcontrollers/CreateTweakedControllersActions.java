package io.github.betapetey.eventtrail.inventory.adapters.createtweakedcontrollers;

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
import io.github.betapetey.eventtrail.events.platform.CreativeStoreMoves;
import io.github.betapetey.eventtrail.events.platform.ExplosionRemovalAudit;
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
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Observes controller custody at the mod's own transfer calls during one player use packet. */
public final class CreateTweakedControllersActions {
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "create-tweaked-controllers-1.2.7";
    private static final String LECTERN_BLOCK =
            "com.getitemfromblock.create_tweaked_controllers.block.TweakedLecternControllerBlock";
    private static final String LECTERN_ENTITY =
            "com.getitemfromblock.create_tweaked_controllers.block.TweakedLecternControllerBlockEntity";
    private static final String CONTROLLER_DESCRIPTOR = "()Lnet/minecraft/world/item/ItemStack;";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final ClassValue<MethodHandle> CONTROLLER_GETTER = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> owner) {
            return controllerGetter(owner);
        }
    };

    private CreateTweakedControllersActions() {}

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        if (PACKET.get() != null) {
            invalidateCurrent();
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null || CommandPresence.inCommand()) return null;
            ServerLevel level = player.serverLevel();
            if (!level.hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)) return null;
            BlockState state = level.getBlockState(pos);
            if (!(state.is(Blocks.LECTERN) || tweakedLectern(state.getBlock()))
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            Packet packet = new Packet(player, level, pos.immutable(), hand, System.currentTimeMillis());
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        try {
            if (PACKET.get() != packet || !completed || !packet.valid || INTERACTION.get() != null
                    || CommandPresence.inCommand() || (packet.deposit == null && packet.withdrawal == null)
                    || !enabled(packet.player) || packet.player.serverLevel() != packet.level) return;
            AuditLocation depositLocation = currentLocation(packet.deposit);
            AuditLocation withdrawalLocation = currentLocation(packet.withdrawal);
            if ((packet.deposit != null && depositLocation == null)
                    || (packet.withdrawal != null && withdrawalLocation == null) || !packet.valid
                    || CommandPresence.inCommand() || !packet.modeUnchanged()) return;

            EventTrailManager manager = EventTrailManager.getInstance();
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                addMove(batch, packet, packet.deposit, depositLocation, TransactionDirection.DEPOSIT);
                addMove(batch, packet, packet.withdrawal, withdrawalLocation, TransactionDirection.WITHDRAWAL);
            });
            if (!stored) {
                actionNotRecorded("finishPacket", new IllegalStateException("Controller action batch was refused"));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded("finishPacket", failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) {
                Interaction interaction = INTERACTION.get();
                if (interaction != null) interaction.valid = false;
                INTERACTION.remove();
                PACKET.remove();
            }
        }
    }

    public static InteractionResult itemUse(ItemStack stack, UseOnContext context, Supplier<InteractionResult> call) {
        Interaction interaction = null;
        try {
            interaction = beginItemUse(stack, context);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("itemUse", failure);
        }
        return runInteraction(interaction, call);
    }

    public static void dock(Object block, Level level, BlockPos pos, ItemStack stack, Runnable call) {
        Interaction interaction = INTERACTION.get();
        ItemStack deposit = null;
        try {
            if (interaction != null && interaction.active()) {
                Packet packet = interaction.packet;
                if (interaction.kind == Kind.DOCK && tweakedLectern(block) && level == packet.level
                        && packet.pos.equals(pos) && oneItem(stack) && interaction.deposit == null
                        && !CommandPresence.inCommand()) {
                    deposit = stack.copy();
                } else {
                    interaction.valid = false;
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("dock", failure);
        }
        runOriginal(call);
        if (deposit != null) interaction.recordDeposit(deposit);
    }

    public static void swap(Object entity, ItemStack stack, Player player, InteractionHand hand, Runnable call) {
        Interaction interaction = INTERACTION.get();
        ItemStack deposit = null;
        try {
            if (interaction != null && interaction.active()) {
                Packet packet = interaction.packet;
                if (interaction.kind == Kind.SWAP && entity instanceof BlockEntity source
                        && packet.pos.equals(source.getBlockPos()) && source.getLevel() == packet.level
                        && packet.level.getBlockEntity(packet.pos) == source
                        && stack == interaction.held && player == packet.player && hand == packet.hand
                        && oneItem(stack) && interaction.deposit == null && !interaction.swapOpen
                        && !CommandPresence.inCommand()) {
                    deposit = stack.copy();
                } else {
                    interaction.valid = false;
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("swap", failure);
        }
        if (deposit == null) {
            runOriginal(call);
            return;
        }
        interaction.swapOpen = true;
        try {
            runOriginal(call);
        } finally {
            interaction.swapOpen = false;
        }
        interaction.recordDeposit(deposit);
    }

    public static void handBack(Player player, InteractionHand hand, ItemStack stack, Runnable call) {
        Interaction interaction = INTERACTION.get();
        ItemStack withdrawal = null;
        try {
            if (interaction != null && interaction.active() && interaction.swapOpen) {
                Packet packet = interaction.packet;
                if (interaction.kind == Kind.SWAP && player == packet.player && hand == packet.hand
                        && oneItem(stack) && interaction.withdrawal == null && !interaction.dropOpen
                        && !CommandPresence.inCommand()) {
                    withdrawal = stack.copy();
                } else {
                    interaction.valid = false;
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("handBack", failure);
        }
        runOriginal(call);
        if (withdrawal == null) return;
        try {
            if (player.getItemInHand(hand) == stack) {
                interaction.recordWithdrawal(withdrawal);
            } else {
                interaction.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("handBack", failure);
        }
    }

    public static void dropController(Object entity, Runnable call) {
        Interaction interaction = INTERACTION.get();
        boolean observe = false;
        try {
            if (interaction != null && interaction.active()) {
                observe = mayObserveDrop(interaction, entity);
                if (observe && (CommandPresence.inCommand()
                        || ExplosionRemovalAudit.removingBlocksNow(interaction.packet.level))) {
                    interaction.valid = false;
                    observe = false;
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("dropController", failure);
            observe = false;
        }
        if (!observe) {
            runOriginal(call);
            return;
        }
        interaction.dropOpen = true;
        try {
            runOriginal(call);
        } finally {
            interaction.dropOpen = false;
        }
    }

    public static boolean spawn(Level level, Entity entity, BooleanSupplier call) {
        Interaction interaction = INTERACTION.get();
        ItemStack withdrawal = null;
        try {
            if (interaction != null && interaction.active() && interaction.dropOpen) {
                if ((interaction.kind == Kind.SWAP || interaction.kind == Kind.TAKE)
                        && level == interaction.packet.level && entity instanceof ItemEntity item
                        && interaction.withdrawal == null && !CommandPresence.inCommand()
                        && !ExplosionRemovalAudit.removingBlocksNow(interaction.packet.level)) {
                    ItemStack stack = item.getItem();
                    if (oneItem(stack)) withdrawal = stack.copy();
                }
                if (withdrawal == null) interaction.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("spawn", failure);
        }
        boolean spawned = callOriginal(call::getAsBoolean);
        if (spawned && withdrawal != null) interaction.recordWithdrawal(withdrawal);
        return spawned;
    }

    public static boolean takeReplace(Object block, Level level, BlockPos pos, BlockState replacement,
                                      BooleanSupplier call) {
        Interaction interaction = INTERACTION.get();
        boolean observe = false;
        try {
            if (interaction != null && interaction.active()) {
                Packet packet = interaction.packet;
                observe = interaction.kind == Kind.TAKE && !interaction.replaceOpen && !interaction.replaceDone
                        && tweakedLectern(block) && level == packet.level && packet.pos.equals(pos)
                        && replacement != null && replacement.is(Blocks.LECTERN)
                        && level.getBlockState(pos).getBlock() == block
                        && level.getBlockEntity(pos) == interaction.takeSource && !CommandPresence.inCommand()
                        && !ExplosionRemovalAudit.removingBlocksNow(packet.level);
                if (!observe) interaction.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("takeReplace", failure);
        }
        if (!observe) return callOriginal(call::getAsBoolean);

        // The clicked entity may spill its controller only inside this particular replacement.
        interaction.replaceOpen = true;
        try {
            return callOriginal(call::getAsBoolean);
        } finally {
            interaction.replaceOpen = false;
            interaction.replaceDone = true;
        }
    }

    public static InteractionResult takeOut(Object block, Level level, BlockPos pos, Player player,
                                            Supplier<InteractionResult> call) {
        Interaction interaction = null;
        try {
            interaction = beginTakeOut(block, level, pos, player);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("takeOut", failure);
        }
        return runInteraction(interaction, call);
    }

    private static Interaction beginItemUse(ItemStack stack, UseOnContext context) {
        if (!canOpenInteraction() || context == null || !(context.getPlayer() instanceof ServerPlayer player)) {
            return null;
        }
        Packet packet = PACKET.get();
        InteractionHand hand = context.getHand();
        if (packet == null || !packet.matches(player, context.getLevel(), context.getClickedPos())
                || hand != packet.hand || !packet.modeUnchanged() || !eligible(player)
                || !oneItem(stack) || stack != player.getItemInHand(hand)) {
            return null;
        }
        BlockState state = packet.level.getBlockState(packet.pos);
        if (player.isShiftKeyDown()) {
            return tweakedLectern(state.getBlock()) ? openInteraction(packet, Kind.SWAP, state, stack, null) : null;
        }
        return state.is(Blocks.LECTERN) && !state.getValue(LecternBlock.HAS_BOOK)
                ? openInteraction(packet, Kind.DOCK, state, stack, null) : null;
    }

    private static Interaction beginTakeOut(Object block, Level level, BlockPos pos, Player actor) {
        if (!canOpenInteraction() || !tweakedLectern(block) || !(actor instanceof ServerPlayer player)
                || !player.isShiftKeyDown()) return null;
        Packet packet = PACKET.get();
        if (packet == null || !packet.matches(player, level, pos) || !packet.modeUnchanged() || !eligible(player)) {
            return null;
        }
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() != block) return null;
        BlockEntity source = level.getBlockEntity(pos);
        return source == null ? null : openInteraction(packet, Kind.TAKE, state, null, source);
    }

    private static boolean canOpenInteraction() {
        if (INTERACTION.get() != null) {
            invalidateCurrent();
            return false;
        }
        return !CommandPresence.inCommand();
    }

    private static Interaction openInteraction(Packet packet, Kind kind, BlockState state, ItemStack held,
                                               BlockEntity takeSource) {
        AuditBlockLocations.Frame frame = AuditBlockLocations.capture(packet.level, packet.pos).orElse(null);
        if (frame == null || !frame.isCurrent()) return null;
        String label = state.isAir() ? "" : state.getBlock().getName().getString();
        if (label.isBlank()) label = AdapterKey.CREATE_TWEAKED_CONTROLLERS.displayName();
        if (!EventTrailManager.getInstance().admitCapture()) return null;
        long id = NEXT_INTERACTION.incrementAndGet();
        if (id <= 0) return null;
        CreativeDockSnapshot creativeDock = null;
        if (kind == Kind.DOCK && packet.mode == GameType.CREATIVE) {
            if (!packet.modeUnchanged()) return null;
            creativeDock = new CreativeDockSnapshot(CommandEntryCount.count(), packet.level.getBlockEntity(packet.pos));
        }
        Interaction interaction = new Interaction(packet, kind, id, frame, label, held, takeSource, creativeDock);
        // Location or item capture may have called back into the use path.
        if (!packet.valid || PACKET.get() != packet || !canOpenInteraction()) return null;
        INTERACTION.set(interaction);
        return interaction;
    }

    private static boolean mayObserveDrop(Interaction interaction, Object entity) {
        if (interaction.kind == Kind.DOCK || interaction.dropOpen) {
            interaction.valid = false;
            return false;
        }
        if (interaction.kind == Kind.TAKE) {
            if (entity != interaction.takeSource) return false;
            if (!interaction.replaceOpen) interaction.valid = false;
            return interaction.replaceOpen;
        }
        return interaction.swapOpen && entity instanceof BlockEntity source
                && source.getLevel() == interaction.packet.level
                && interaction.packet.pos.equals(source.getBlockPos());
    }

    private static InteractionResult runInteraction(Interaction interaction, Supplier<InteractionResult> call) {
        InteractionResult result = null;
        try {
            result = callOriginal(call);
            return result;
        } finally {
            finishInteraction(interaction, result);
        }
    }

    private static void finishInteraction(Interaction interaction, InteractionResult result) {
        if (interaction == null) return;
        Packet packet = interaction.packet;
        try {
            if (INTERACTION.get() != interaction || !interaction.active() || !packet.modeUnchanged() || result == null
                    || !result.consumesAction() || CommandPresence.inCommand() || !enabled(packet.player)
                    || packet.player.serverLevel() != packet.level) return;
            BlockState state = packet.level.getBlockState(packet.pos);
            switch (interaction.kind) {
                case DOCK -> {
                    if (interaction.withdrawal == null && interaction.depositMatchesHeld()
                            && (packet.mode == GameType.CREATIVE
                                ? tweakedLectern(state.getBlock()) && creativeDockProved(interaction)
                                : interaction.held.getCount() == interaction.countBefore - 1
                                    && tweakedLectern(state.getBlock()))) {
                        publish(interaction, interaction.deposit, null);
                    }
                }
                case SWAP -> {
                    if (!interaction.depositMatchesHeld() || !interaction.held.isEmpty()
                            || !tweakedLectern(state.getBlock())) return;
                    if (interaction.withdrawal == null) {
                        packet.valid = false;
                        actionNotRecorded("finishInteraction", new IllegalStateException("Controller swap has no hand-back"));
                        return;
                    }
                    publish(interaction, interaction.deposit, interaction.withdrawal);
                }
                case TAKE -> {
                    if (interaction.deposit == null && interaction.replaceDone && !interaction.replaceOpen
                            && !interaction.dropOpen && interaction.withdrawal != null && state.is(Blocks.LECTERN)) {
                        publish(interaction, null, interaction.withdrawal);
                    }
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("finishInteraction", failure);
        } finally {
            interaction.valid = false;
            if (INTERACTION.get() == interaction) INTERACTION.remove();
        }
    }

    private static boolean creativeDockProved(Interaction interaction) {
        Packet packet = interaction.packet;
        CreativeDockSnapshot before = interaction.creativeDock;
        if (before == null || !packet.modeUnchanged() || CommandPresence.inCommand()
                || interaction.held.getCount() != interaction.countBefore
                || packet.player.getItemInHand(packet.hand) != interaction.held
                || !ItemStack.isSameItemSameComponents(interaction.held, interaction.heldCopy)) return false;

        ItemStack controller;
        try {
            BlockEntity lectern = packet.level.getBlockEntity(packet.pos);
            if (lectern == null || lectern == before.lectern()
                    || !LECTERN_ENTITY.equals(lectern.getClass().getName())) return false;
            controller = readController(lectern);
        } catch (InvocationTargetException failure) {
            observationFailed("readDockController", failure.getTargetException());
            return false;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            observationFailed("readDockController", failure);
            return false;
        }
        if (controller == null || controller.isEmpty() || controller.getItem() != interaction.deposit.getItem()) {
            return false;
        }

        // The mod reconstructs the stored stack. The hook supplies the deposited item's full identity.
        boolean otherActionOpen = CommandPresence.inCommand() || CommandEntryCount.count() != before.commandCount();
        CreativeStoreMoves.Proof proof = CreativeStoreMoves.proveSlot(
                CreativeStoreMoves.actor(packet.player, otherActionOpen), interaction.heldCopy, interaction.held.copy(),
                ItemStack.EMPTY, interaction.heldCopy.copyWithCount(1), item -> false);
        return proof.proven() && proof.transfer().direction() == TransactionDirection.DEPOSIT
                && proof.transfer().quantity() == 1
                && proof.transfer().item().equals(InventoryItemIdentity.of(interaction.heldCopy));
    }

    private static ItemStack readController(BlockEntity lectern) throws InvocationTargetException {
        MethodHandle getter = CONTROLLER_GETTER.get(lectern.getClass());
        try {
            return (ItemStack) getter.invoke(lectern);
        } catch (Throwable failure) {
            // As Method.invoke: whatever the mod's getter throws is its own failure, not a missing member.
            throw new InvocationTargetException(failure);
        }
    }

    /**
     * The entity's public instance {@code getController()} returning {@link ItemStack}, resolved by name and
     * descriptor alone. {@code Class.getMethod} would resolve every public method's parameter types, and the
     * mod's entity has one naming an optional ComputerCraft type that is absent on most servers.
     */
    static MethodHandle controllerGetter(Class<?> owner) {
        try {
            return MethodHandles.publicLookup().findVirtual(owner, "getController",
                    MethodType.methodType(ItemStack.class));
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), "getController", CONTROLLER_DESCRIPTOR, failure);
        } catch (IllegalAccessException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), "getController", CONTROLLER_DESCRIPTOR,
                    failure);
        }
    }

    private static void publish(Interaction interaction, ItemStack deposit, ItemStack withdrawal) {
        Packet packet = interaction.packet;
        if (interaction.frame.currentLocation().isEmpty() || !interaction.active()) return;
        // One interaction's rows per packet: a second one (a dock and a take-out together, or any two) writes nothing.
        if (packet.deposit != null || packet.withdrawal != null) {
            packet.valid = false;
            return;
        }
        if (deposit != null) packet.deposit = new Move(interaction.id, interaction.frame, interaction.label, deposit);
        if (withdrawal != null) {
            packet.withdrawal = new Move(interaction.id, interaction.frame, interaction.label, withdrawal);
        }
    }

    private static AuditLocation currentLocation(Move move) {
        return move == null ? null : move.frame.currentLocation().orElse(null);
    }

    private static void addMove(ActionRecordBatch batch, Packet packet, Move move, AuditLocation location,
                                TransactionDirection direction) {
        if (move == null || !ContainerTransactionRecordingPolicy.enabled(direction)) return;
        BlockPos pos = location.position();
        String dimension = location.dimensionId().toString();
        ContainerTarget target = ContainerTarget.block(dimension, pos, move.label, BackingContextKind.WORLD_BLOCK,
                dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|createtweakedcontrollers");
        var evidence = new InventoryTransactionEvidence(packet.when, packet.player.getUUID(),
                packet.player.getGameProfile().getName(), false, move.id, 1L, direction,
                InventoryItemIdentity.of(move.stack), move.stack.getCount(), target, PROVIDER,
                EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
        batch.addAll(InventoryTransactionNormalizer.toAuditRecords(
                evidence, EventTrailManager.getInstance().canAcceptAuditWrite()));
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static boolean oneItem(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.getCount() == 1;
    }

    private static boolean tweakedLectern(Object block) {
        return block != null && block.getClass().getName().equals(LECTERN_BLOCK);
    }

    private static <T> T callOriginal(Supplier<T> call) {
        boolean returned = false;
        try {
            T result = call.get();
            returned = true;
            return result;
        } finally {
            if (!returned) invalidateCurrent();
        }
    }

    private static void runOriginal(Runnable call) {
        boolean returned = false;
        try {
            call.run();
            returned = true;
        } finally {
            if (!returned) invalidateCurrent();
        }
    }

    private static void invalidateCurrent() {
        Packet packet = PACKET.get();
        if (packet != null) packet.valid = false;
        Interaction interaction = INTERACTION.get();
        if (interaction != null) interaction.valid = false;
    }

    private static void observationFailed(String site, Throwable failure) {
        invalidateCurrent();
        failed(site, failure);
    }

    private static void failed(String site, Throwable failure) {
        try {
            AdapterFailSafe.report(AdapterKey.CREATE_TWEAKED_CONTROLLERS,
                    "adapter:CreateTweakedControllersActions." + site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // An unavailable diagnostic must never interrupt the original call.
        }
    }

    private static void actionNotRecorded(String site, Throwable failure) {
        failed(site, failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Create: Tweaked Controllers lectern action ({}); no rows were written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Recording and diagnostics leave the interaction result unchanged.
        }
    }

    private enum Kind { DOCK, SWAP, TAKE }

    private record Move(long id, AuditBlockLocations.Frame frame, String label, ItemStack stack) {}

    private record CreativeDockSnapshot(long commandCount, BlockEntity lectern) {}

    public static final class Packet {
        private final ServerPlayer player;
        private final GameType mode;
        private final ServerLevel level;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final long when;
        private boolean valid = true;
        private Move deposit;
        private Move withdrawal;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand, long when) {
            this.player = player;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
            this.hand = hand;
            this.when = when;
        }

        private boolean modeUnchanged() {
            if (player.gameMode.getGameModeForPlayer() == mode) return true;
            // A later switch back must not make this packet's evidence publishable.
            valid = false;
            return false;
        }

        private boolean matches(ServerPlayer actor, Level world, BlockPos target) {
            return valid && player == actor && level == world && pos.equals(target);
        }
    }

    private static final class Interaction {
        private final Packet packet;
        private final Kind kind;
        private final long id;
        private final AuditBlockLocations.Frame frame;
        private final String label;
        private final ItemStack held;
        private final ItemStack heldCopy;
        private final int countBefore;
        private final BlockEntity takeSource;
        private final CreativeDockSnapshot creativeDock;
        private boolean valid = true;
        private ItemStack deposit;
        private ItemStack withdrawal;
        private boolean swapOpen;
        private boolean dropOpen;
        private boolean replaceOpen;
        private boolean replaceDone;

        private Interaction(Packet packet, Kind kind, long id, AuditBlockLocations.Frame frame, String label,
                            ItemStack held, BlockEntity takeSource, CreativeDockSnapshot creativeDock) {
            this.packet = packet;
            this.kind = kind;
            this.id = id;
            this.frame = frame;
            this.label = label;
            this.held = held;
            this.heldCopy = held == null ? null : held.copyWithCount(1);
            this.countBefore = held == null ? 0 : held.getCount();
            this.takeSource = takeSource;
            this.creativeDock = creativeDock;
        }

        private boolean active() {
            return valid && packet.valid && PACKET.get() == packet;
        }

        private boolean depositMatchesHeld() {
            return deposit != null && deposit.getCount() == countBefore
                    && ItemStack.isSameItemSameComponents(deposit, heldCopy);
        }

        private void recordDeposit(ItemStack candidate) {
            if (deposit != null) valid = false;
            else deposit = candidate;
        }

        private void recordWithdrawal(ItemStack candidate) {
            if (withdrawal != null) valid = false;
            else withdrawal = candidate;
        }
    }
}
