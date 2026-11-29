package io.github.betapetey.eventtrail.inventory.adapters.someassemblyrequired;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Records the item that crosses between a player and a placed sandwich during the player's use packet. */
public final class SomeAssemblyRequiredActions {
    private static final String SANDWICH_ENTITY = "someassemblyrequired.block.SandwichBlockEntity";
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
            Packet packet = new Packet(player, level, pos.immutable(), hand);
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
                    || move == null || !enabled(packet.player) || packet.player.serverLevel() != packet.level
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
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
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
                if (interaction.valid && result == ItemInteractionResult.SUCCESS
                        && stack.getCount() == interaction.countBefore - 1 && !interaction.entity.isRemoved()) {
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
                if (interaction.valid && result != null && result.consumesAction() && interaction.spilled != null
                        && !interaction.entity.isRemoved()
                        && interaction.packet.level.getBlockState(interaction.entity.getBlockPos()).getBlock()
                                == interaction.block) {
                    interaction.move = interaction.moveOf(interaction.spilled);
                    consumed = true;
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
                    || player != packet.player || !eligible(packet.player)) return null;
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

            Interaction interaction = new Interaction(packet, entity, state.getBlock(), frame, label, id, direction,
                    countBefore, heldCopy);
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("beginInteraction", failure);
            return null;
        }
    }

    private static void finishInteraction(Interaction interaction, boolean consumed) {
        if (INTERACTION.get() != interaction) return;
        Packet packet = interaction.packet;
        try {
            if (!consumed || !interaction.valid || interaction.move == null || PACKET.get() != packet
                    || !packet.valid || !enabled(packet.player) || packet.player.serverLevel() != packet.level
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
                && !player.isSpectator() && !player.isCreative()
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
        private final long when = System.currentTimeMillis();
        private boolean valid = true;
        private Move pending;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.hand = hand;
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
        private boolean valid = true;
        private boolean spillSeen;
        private ItemStack spilled;
        private Move move;

        private Interaction(Packet packet, BlockEntity entity, Block block, AuditBlockLocations.Frame frame,
                            String label, long id, TransactionDirection direction, int countBefore, ItemStack heldCopy) {
            this.packet = packet;
            this.entity = entity;
            this.block = block;
            this.frame = frame;
            this.label = label;
            this.id = id;
            this.direction = direction;
            this.countBefore = countBefore;
            this.heldCopy = heldCopy;
        }

        private void invalidate() {
            valid = false;
            packet.valid = false;
        }

        private Move moveOf(ItemStack stack) {
            return new Move(id, direction, stack, frame, label);
        }
    }

    private record Move(long id, TransactionDirection direction, ItemStack stack, AuditBlockLocations.Frame frame,
                        String label) {}
}
