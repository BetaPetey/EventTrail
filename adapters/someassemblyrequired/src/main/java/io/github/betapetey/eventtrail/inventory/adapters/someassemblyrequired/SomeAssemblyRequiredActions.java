package io.github.betapetey.eventtrail.inventory.adapters.someassemblyrequired;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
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
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.registries.DeferredHolder;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Records the item that crosses between a player and a placed sandwich during the player's use packet. */
public final class SomeAssemblyRequiredActions {
    private static final String SANDWICH_ENTITY = "someassemblyrequired.block.SandwichBlockEntity";
    private static final String SANDWICH_CONTENTS = "someassemblyrequired.item.sandwich.SandwichContents";
    private static final String MOD_ITEMS = "someassemblyrequired.registry.ModItems";
    private static final String INGREDIENTS = "someassemblyrequired.ingredient.Ingredients";
    private static final String PROVIDER = "someassemblyrequired-direct-5.2.8";
    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    /**
     * The classes whose block positions this adapter records itself. GF-DIRECTSTORE does not read this set: the use
     * packet claims such a position ({@link #claimSandwich}), and the generic direct-store writer refuses a claimed
     * position.
     */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(SANDWICH_ENTITY);

    private static final DirectStoreClaims.Claim NO_CLAIM = () -> { };

    private SomeAssemblyRequiredActions() {}

    /**
     * GF-DIRECTSTORE (Owner Q523, 3.2): a clicked sandwich's position is this adapter's for the whole use packet, so
     * the generic direct-store writer refuses it and no sandwich action is written twice (as the Functional Storage
     * drawer claim). Asked for every use packet outside the hook guard, so the claim holds while this adapter is OFF
     * or its hooks are stopped, before {@link #beginPacket}, whatever this adapter then records. Only on the server
     * thread: the packet wrapper first runs on the network thread, where the game only schedules the packet and no
     * direct-store watch exists. Fail closed: when the level cannot be read the claim covers every position
     * ({@link DirectStoreClaims#claimEverywhere}); when the sandwich check fails the position is claimed. Both
     * failures go to {@link AdapterFailSafe#report} under SOME_ASSEMBLY_REQUIRED; the claim does not depend on that.
     * Never throws.
     */
    public static DirectStoreClaims.Claim claimSandwich(ServerPlayer player, BlockPos pos) {
        if (player == null || pos == null) return NO_CLAIM;
        ServerLevel level;
        try {
            if (player.server == null || !player.server.isSameThread()) return NO_CLAIM;
            level = player.serverLevel();
        } catch (Throwable failure) {
            failed("claimSandwich", failure);
            return DirectStoreClaims.claimEverywhere();
        }
        try {
            if (!level.hasChunkAt(pos) || !isSandwich(level.getBlockEntity(pos))) return NO_CLAIM;
        } catch (Throwable failure) {
            failed("claimSandwich", failure);
        }
        return DirectStoreClaims.claim(level, pos);
    }

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null) return null;
            ServerLevel level = player.serverLevel();
            if (!level.hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)
                    || (!isSandwich(level.getBlockEntity(pos)) && !isSandwich(level.getBlockEntity(pos.above())))
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            GameType mode = player.gameMode.getGameModeForPlayer();
            if (mode == null) return null;
            Packet packet = new Packet(player, level, pos.immutable(), hand, mode);
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded("beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        try {
            Move move = packet.pending;
            if (PACKET.get() != packet || !completed || !packet.valid || INTERACTION.get() != null
                    || move == null || !packet.sameMode() || !enabled(packet.player)
                    || packet.player.serverLevel() != packet.level
                    || !ContainerTransactionRecordingPolicy.enabled(move.direction())) return;
            var location = move.frame().currentLocation().orElse(null);
            if (location == null || !packet.valid) return;

            String dimension = location.dimensionId().toString();
            BlockPos pos = location.position();
            String contextKey = dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ()
                    + "|someassemblyrequired";
            EventTrailManager manager = EventTrailManager.getInstance();
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                ContainerTarget target = ContainerTarget.block(
                        dimension, pos, move.label(), BackingContextKind.WORLD_BLOCK, contextKey);
                var evidence = new InventoryTransactionEvidence(packet.when, packet.player.getUUID(),
                        packet.player.getGameProfile().getName(), false, move.id(), 1L, move.direction(),
                        InventoryItemIdentity.of(move.stack()), move.stack().getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                var records = InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite());
                if (packet.valid && packet.sameMode()) batch.addAll(records);
            });
            if (!stored) actionNotRecorded("finishPacket", new IllegalStateException("Audit batch was not stored"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded("finishPacket", failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) {
                Interaction active = INTERACTION.get();
                if (active != null) active.valid = false;
                INTERACTION.remove();
                PACKET.remove();
            }
        }
    }

    public static ItemInteractionResult add(Object self, ItemStack stack, Player player, InteractionHand hand,
                                            Supplier<ItemInteractionResult> call) {
        Interaction interaction = beginInteraction(self, player, TransactionDirection.DEPOSIT, stack, hand);
        if (interaction == null) return call.get();
        boolean returned = false;
        boolean consumed = false;
        try {
            ItemInteractionResult result = call.get();
            returned = true;
            try {
                if (interaction.valid && result == ItemInteractionResult.SUCCESS && interaction.packet.sameMode()
                        && !interaction.entity.isRemoved()
                        && (interaction.creative == null ? stack.getCount() == interaction.countBefore - 1
                            : creativeMoveProved(interaction, true))) {
                    interaction.move = interaction.moveOf(interaction.heldCopy);
                    consumed = true;
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                interaction.invalidate();
                actionNotRecorded("add", failure);
            }
            return result;
        } finally {
            if (!returned) interaction.invalidate();
            finishInteraction(interaction, consumed);
        }
    }

    public static InteractionResult takeOut(Object self, Player player, Supplier<InteractionResult> call) {
        Interaction interaction = beginInteraction(self, player, TransactionDirection.WITHDRAWAL, null, null);
        if (interaction == null) return call.get();
        boolean returned = false;
        boolean consumed = false;
        try {
            InteractionResult result = call.get();
            returned = true;
            try {
                // Removing the final piece also removes the block. That action belongs to the break audit.
                if (interaction.valid && result != null && result.consumesAction() && interaction.packet.sameMode()
                        && (interaction.creative != null || interaction.spilled != null)
                        && !interaction.entity.isRemoved()
                        && interaction.packet.level.getBlockState(interaction.entity.getBlockPos()).getBlock()
                                == interaction.block) {
                    ItemStack withdrawn = interaction.spilled;
                    if (interaction.creative != null) {
                        withdrawn = !interaction.spillSeen && creativeMoveProved(interaction, false)
                                ? interaction.creative.before().getLast() : null;
                    }
                    if (withdrawn != null) {
                        interaction.move = interaction.moveOf(withdrawn);
                        consumed = true;
                    }
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                interaction.invalidate();
                actionNotRecorded("takeOut", failure);
            }
            return result;
        } finally {
            if (!returned) interaction.invalidate();
            finishInteraction(interaction, consumed);
        }
    }

    public static boolean spill(Level level, Entity entity, BooleanSupplier call) {
        Interaction interaction = INTERACTION.get();
        if (interaction == null || !interaction.valid || !interaction.packet.valid
                || interaction.direction != TransactionDirection.WITHDRAWAL) return call.getAsBoolean();
        ItemStack copy = null;
        try {
            if (interaction.spillSeen) {
                interaction.invalidate();
            } else {
                interaction.spillSeen = true;
                if (level == interaction.packet.level && entity instanceof ItemEntity item) {
                    ItemStack stack = item.getItem();
                    if (stack != null && !stack.isEmpty()) copy = stack.copy();
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.invalidate();
            actionNotRecorded("spill", failure);
        }

        boolean returned = false;
        try {
            boolean spawned = call.getAsBoolean();
            returned = true;
            if (spawned && interaction.valid && interaction.packet.valid) interaction.spilled = copy;
            return spawned;
        } finally {
            if (!returned) interaction.invalidate();
        }
    }

    private static Interaction beginInteraction(Object self, Player player, TransactionDirection direction,
                                                ItemStack stack, InteractionHand hand) {
        Interaction active = INTERACTION.get();
        if (active != null) {
            active.invalidate();
            return null;
        }
        Packet packet = PACKET.get();
        if (packet == null || !packet.valid) return null;
        try {
            if (!(self instanceof BlockEntity entity) || !isSandwich(entity) || entity.getLevel() != packet.level
                    || player != packet.player || !packet.sameMode() || !eligible(packet.player)) return null;
            BlockPos pos = entity.getBlockPos();
            if ((!pos.equals(packet.pos) && !pos.equals(packet.pos.above()))
                    || packet.level.getBlockEntity(pos) != entity) return null;
            boolean adding = direction == TransactionDirection.DEPOSIT;
            if (adding && (hand != packet.hand || stack == null || stack.isEmpty()
                    || stack != player.getItemInHand(hand))) return null;

            var frame = AuditBlockLocations.capture(packet.level, pos).orElse(null);
            if (frame == null || !frame.isCurrent()) return null;
            BlockState state = packet.level.getBlockState(pos);
            String label = state.isAir() ? "" : state.getBlock().getName().getString();
            if (label.isBlank()) label = AdapterKey.SOME_ASSEMBLY_REQUIRED.displayName();
            int countBefore = adding ? stack.getCount() : 0;
            ItemStack heldCopy = adding ? stack.copyWithCount(1) : null;
            if (!EventTrailManager.getInstance().admitCapture() || !packet.valid) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;

            CreativeMove creative = packet.mode == GameType.CREATIVE ? captureCreativeMove(entity, packet, adding)
                    : null;
            if ((packet.mode == GameType.CREATIVE && creative == null) || !packet.valid) return null;
            Interaction interaction = new Interaction(packet, entity, state.getBlock(), frame, label, id, direction,
                    countBefore, heldCopy, creative);
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("beginInteraction", failure);
            return null;
        }
    }

    private static CreativeMove captureCreativeMove(BlockEntity entity, Packet packet, boolean adding) {
        if (CommandPresence.inCommand()) return null;
        long commandCount = CommandEntryCount.count();
        ItemStack hand = packet.player.getItemInHand(packet.hand).copy();
        ClassLoader loader = entity.getClass().getClassLoader();
        try {
            Class<?> contentsType = Class.forName(SANDWICH_CONTENTS, false, loader);
            Method getContents = entity.getClass().getMethod("getContents");
            if (getContents.getReturnType() != contentsType || Modifier.isStatic(getContents.getModifiers())
                    || !(getContents.invoke(entity) instanceof List<?> contents)) return null;
            List<ItemStack> before = copyIngredients(contents, false);
            if (before == null) return null;
            List<ItemStack> tail = List.of();
            if (adding) {
                tail = creativeAddTail(loader, contentsType, hand);
                if (tail == null || tail.isEmpty()) return null;
            } else if (before.size() < 2 || before.getLast().getCount() != 1
                    || !hasNoConversion(loader, packet.player, before.getLast())) {
                return null;
            }
            return new CreativeMove(getContents, contents, before, tail, hand, commandCount);
        } catch (ReflectiveOperationException failure) {
            return null;
        }
    }

    private static List<ItemStack> copyIngredients(List<?> contents, boolean normalizeCount) {
        List<ItemStack> copy = new ArrayList<>(contents.size());
        for (Object value : contents) {
            if (!(value instanceof ItemStack stack) || stack.isEmpty()) return null;
            copy.add(normalizeCount ? stack.copyWithCount(1) : stack.copy());
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static List<ItemStack> creativeAddTail(ClassLoader loader, Class<?> contentsType, ItemStack hand)
            throws ReflectiveOperationException {
        if (hand.isEmpty()) return null;
        var field = Class.forName(MOD_ITEMS, false, loader).getField("SANDWICH");
        if (field.getType() != DeferredHolder.class || !Modifier.isStatic(field.getModifiers())
                || !(field.get(null) instanceof DeferredHolder<?, ?> holder)) return null;
        if (!hand.is((Holder<Item>) holder)) return List.of(hand.copyWithCount(1));
        Method get = contentsType.getMethod("get", ItemStack.class);
        if (get.getReturnType() != contentsType || !Modifier.isStatic(get.getModifiers())
                || !(get.invoke(null, hand) instanceof List<?> ingredients)) return null;
        return copyIngredients(ingredients, true);
    }

    private static boolean hasNoConversion(ClassLoader loader, ServerPlayer player, ItemStack ingredient)
            throws ReflectiveOperationException {
        var getFood = Class.forName(INGREDIENTS, false, loader).getMethod("getFood", ItemStack.class,
                LivingEntity.class);
        return getFood.getReturnType() == FoodProperties.class && Modifier.isStatic(getFood.getModifiers())
                && getFood.invoke(null, ingredient.copy(), player) instanceof FoodProperties food
                && food.usingConvertsTo().isEmpty();
    }

    private static boolean creativeMoveProved(Interaction interaction, boolean adding) {
        Packet packet = interaction.packet;
        BlockPos pos = interaction.entity.getBlockPos();
        if (packet.level.getBlockEntity(pos) != interaction.entity || interaction.entity.getLevel() != packet.level
                || packet.level.getBlockState(pos).getBlock() != interaction.block) return false;
        CreativeMove creative = interaction.creative;
        try {
            if (!(creative.getContents().invoke(interaction.entity) instanceof List<?> after)
                    || after == creative.contents()) return false;
            int prefixSize = creative.before().size() - (adding ? 0 : 1);
            if (after.size() != prefixSize + creative.tail().size()) return false;
            for (int index = 0; index < after.size(); index++) {
                ItemStack expected = index < prefixSize ? creative.before().get(index)
                        : creative.tail().get(index - prefixSize);
                if (!(after.get(index) instanceof ItemStack actual) || !ItemStack.matches(expected, actual)) {
                    return false;
                }
            }
            return ItemStack.matches(creative.hand(), packet.player.getItemInHand(packet.hand))
                    && !CommandPresence.inCommand() && CommandEntryCount.count() == creative.commandCount();
        } catch (ReflectiveOperationException failure) {
            return false;
        }
    }

    private static void finishInteraction(Interaction interaction, boolean consumed) {
        if (INTERACTION.get() != interaction) return;
        Packet packet = interaction.packet;
        try {
            if (!consumed || !interaction.valid || interaction.move == null || PACKET.get() != packet
                    || !packet.valid || !packet.sameMode() || !enabled(packet.player)
                    || packet.player.serverLevel() != packet.level
                    || !ContainerTransactionRecordingPolicy.enabled(interaction.direction)
                    || interaction.frame.currentLocation().isEmpty() || !interaction.valid || !packet.valid) return;
            if (packet.pending == null) {
                packet.pending = interaction.move;
            } else {
                packet.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("finishInteraction", failure);
        } finally {
            interaction.valid = false;
            INTERACTION.remove();
        }
    }

    private static boolean isSandwich(BlockEntity entity) {
        return entity != null && SANDWICH_ENTITY.equals(entity.getClass().getName());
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

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.SOME_ASSEMBLY_REQUIRED, "adapter:SomeAssemblyRequiredActions." + site, failure);
    }

    private static void actionNotRecorded(String site, Throwable failure) {
        try {
            failed(site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // An unavailable fail-safe cannot change the mod's result.
        }
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Some Assembly Required sandwich action ({}); no row was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning cannot change the mod's result either.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final GameType mode;
        private final long when = System.currentTimeMillis();
        private boolean valid = true;
        private Move pending;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand, GameType mode) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.hand = hand;
            this.mode = mode;
        }

        private boolean sameMode() {
            boolean matches = false;
            try {
                matches = player.gameMode.getGameModeForPlayer() == mode;
                return matches;
            } finally {
                if (!matches) valid = false;
            }
        }
    }

    private static final class Interaction {
        private final Packet packet;
        private final BlockEntity entity;
        private final Block block;
        private final AuditBlockLocations.Frame frame;
        private final String label;
        private final long id;
        private final TransactionDirection direction;
        private final int countBefore;
        private final ItemStack heldCopy;
        private final CreativeMove creative;
        private boolean valid = true;
        private boolean spillSeen;
        private ItemStack spilled;
        private Move move;

        private Interaction(Packet packet, BlockEntity entity, Block block, AuditBlockLocations.Frame frame,
                            String label, long id, TransactionDirection direction, int countBefore, ItemStack heldCopy,
                            CreativeMove creative) {
            this.packet = packet;
            this.entity = entity;
            this.block = block;
            this.frame = frame;
            this.label = label;
            this.id = id;
            this.direction = direction;
            this.countBefore = countBefore;
            this.heldCopy = heldCopy;
            this.creative = creative;
        }

        private void invalidate() {
            valid = false;
            packet.valid = false;
        }

        private Move moveOf(ItemStack stack) {
            return new Move(id, direction, stack, frame, label);
        }
    }

    private record CreativeMove(Method getContents, List<?> contents, List<ItemStack> before, List<ItemStack> tail,
                                ItemStack hand, long commandCount) {}

    private record Move(long id, TransactionDirection direction, ItemStack stack, AuditBlockLocations.Frame frame,
                        String label) {}
}
