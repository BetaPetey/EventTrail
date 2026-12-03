package io.github.betapetey.eventtrail.inventory.adapters.mynethersdelight;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.CreativeStoreMoves;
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
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Records food transfers observed in a player's Blazier use packet. */
public final class BlazierActions {
    private static final String BLAZIER_ENTITY = "com.soytutta.mynethersdelight.common.block.entity.BlazierBlockEntity";

    /** The classes whose block positions this adapter records itself; GF-DIRECTSTORE, when it lands, refuses these positions. */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(
            "com.soytutta.mynethersdelight.common.block.BlazierBlock",
            BLAZIER_ENTITY);

    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "mynethersdelight-blazier-1.10.4.1";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final int MAX_INTERACTIONS = 2;
    private static final int MAX_MOVES = 64;

    private BlazierActions() { }

    public static Packet beginPacket(ServerPlayer player, BlockPos pos, InteractionHand hand) {
        Packet previous = PACKET.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (!eligible(player) || pos == null || hand == null
                    || !player.serverLevel().hasChunkAt(pos) || !player.canInteractWithBlock(pos, 1.0)) return null;
            Packet packet = new Packet(player, pos.immutable());
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:BlazierActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        try {
            if (PACKET.get() != packet) return;
            Interaction open = INTERACTION.get();
            if (!completed || open != null) packet.valid = false;
            if (open != null && open.packet == packet) finishInteraction(open, false);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) PACKET.remove();
        }
    }

    public static Interaction beginInteraction(Level level, BlockPos pos, Player player) {
        try {
            Interaction previous = INTERACTION.get();
            if (previous != null) {
                previous.valid = false;
                return null;
            }
            Packet packet = PACKET.get();
            if (packet == null || !packet.valid || !(level instanceof ServerLevel serverLevel)
                    || player != packet.player || serverLevel != packet.player.serverLevel()
                    || !packet.pos.equals(pos) || !packet.modeUnchanged() || !eligible(packet.player)
                    || packet.interactions >= MAX_INTERACTIONS) return null;
            var frame = AuditBlockLocations.capture(serverLevel, pos).orElse(null);
            if (frame == null || !frame.isCurrent()) return null;
            var state = level.getBlockState(pos);
            String label = state.isAir() ? "" : state.getBlock().getName().getString();
            if (label.isBlank()) label = AdapterKey.MY_NETHERS_DELIGHT.displayName();
            if (!EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0) return null;
            Interaction interaction = new Interaction(packet, serverLevel, pos.immutable(), frame,
                    System.currentTimeMillis(), id, label);
            packet.interactions++;
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:BlazierActions.beginInteraction", failure);
            return null;
        }
    }

    public static boolean place(LivingEntity entity, Level level, BlockPos pos, ItemStack stack, BooleanSupplier call) {
        Interaction interaction = beginPlace(entity, level, pos, stack);
        if (interaction == null) return call.getAsBoolean();

        boolean completed = false;
        try {
            ItemStack copy;
            int countBefore;
            try {
                copy = stack.copyWithCount(1);
                countBefore = stack.getCount();
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                interaction.valid = false;
                actionNotRecorded("adapter:BlazierActions.place", failure);
                return call.getAsBoolean();
            }

            CreativePlaceSnapshot creative = interaction.packet.mode == GameType.CREATIVE
                    ? snapshotCreativePlace(interaction, stack) : null;
            boolean result = call.getAsBoolean();
            if (result) {
                try {
                    if (stack.getCount() == countBefore - 1) {
                        if (interaction.dumpStarted) {
                            interaction.valid = false;
                        } else {
                            interaction.direction = TransactionDirection.DEPOSIT;
                            interaction.moves = List.of(copy);
                        }
                    } else if (creative != null && stack.getCount() == countBefore
                            && provesCreativePlace(interaction, creative, stack, copy, countBefore)) {
                        interaction.direction = TransactionDirection.DEPOSIT;
                        interaction.moves = List.of(copy);
                    }
                } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                    interaction.valid = false;
                    actionNotRecorded("adapter:BlazierActions.place", failure);
                }
            }
            completed = result;
            return result;
        } finally {
            finishInteraction(interaction, completed);
        }
    }

    private record CreativePlaceSnapshot(BlockEntity entity, List<?> items, List<ItemStack> before,
                                         InteractionHand hand, long commandCount) {}

    private static CreativePlaceSnapshot snapshotCreativePlace(Interaction interaction, ItemStack stack) {
        try {
            if (CommandPresence.inCommand()) return null;
            long commandCount = CommandEntryCount.count();
            ServerPlayer player = interaction.packet.player;
            InteractionHand hand = stack == player.getItemInHand(InteractionHand.MAIN_HAND)
                    ? InteractionHand.MAIN_HAND : InteractionHand.OFF_HAND;
            if (player.getItemInHand(hand) != stack) return null;
            BlockEntity entity = interaction.level.getBlockEntity(interaction.pos);
            if (entity == null || !BLAZIER_ENTITY.equals(entity.getClass().getName())) return null;
            List<?> items = readItems(entity);
            int size = items.size();
            List<ItemStack> before = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                before.add(((ItemStack) items.get(i)).copy());
            }
            return new CreativePlaceSnapshot(entity, items, before, hand, commandCount);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded("adapter:BlazierActions.place", failure);
            return null;
        }
    }

    private static boolean provesCreativePlace(Interaction interaction, CreativePlaceSnapshot snapshot,
                                               ItemStack stack, ItemStack copy, int countBefore) {
        Packet packet = interaction.packet;
        if (!interaction.valid || !packet.valid || !packet.modeUnchanged() || interaction.dumpStarted
                || !interaction.moves.isEmpty() || CommandPresence.inCommand()) return false;
        if (packet.player.getItemInHand(snapshot.hand()) != stack || stack.getCount() != countBefore
                || !ItemStack.isSameItemSameComponents(stack, copy)) return false;

        BlockEntity entity = interaction.level.getBlockEntity(interaction.pos);
        if (entity != snapshot.entity()) return false;
        List<?> items = readItems(entity);
        if (items != snapshot.items() || items.size() != snapshot.before().size()) return false;

        boolean placed = false;
        for (int i = 0; i < snapshot.before().size(); i++) {
            ItemStack before = snapshot.before().get(i);
            ItemStack after = (ItemStack) items.get(i);
            if (before.isEmpty() && !after.isEmpty()) {
                if (placed || after.getCount() != 1 || !ItemStack.isSameItemSameComponents(after, copy)) return false;
                placed = true;
            } else if (!ItemStack.matches(before, after)) {
                return false;
            }
        }
        if (!placed) return false;

        boolean otherActionOpen = CommandPresence.inCommand() || CommandEntryCount.count() != snapshot.commandCount();
        var actor = CreativeStoreMoves.actor(packet.player, otherActionOpen);
        // The real hand was checked above. Compare count-one observations of it in the shared slot proof.
        ItemStack handAfterCopy = stack.copyWithCount(1);
        var proof = CreativeStoreMoves.proveSlot(actor, copy, handAfterCopy, ItemStack.EMPTY, copy, item -> false);
        if (!proof.proven()) return false;
        var transfer = proof.transfer();
        return transfer.direction() == TransactionDirection.DEPOSIT && transfer.quantity() == 1
                && transfer.item().equals(InventoryItemIdentity.of(copy));
    }

    private static List<?> readItems(BlockEntity entity) {
        Class<?> owner = entity.getClass();
        String descriptor = "()Lnet/minecraft/core/NonNullList;";
        try {
            var method = owner.getMethod("getItems");
            if (Modifier.isStatic(method.getModifiers()) || !List.class.isAssignableFrom(method.getReturnType())) {
                throw MissingAdapterMemberException.missing(owner.getName(), "getItems", descriptor, null);
            }
            if (method.invoke(entity) instanceof List<?> items) {
                return items;
            }
            throw new IllegalStateException("Blazier getItems() is not an instance list reader");
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), "getItems", descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), "getItems", descriptor, failure);
        } catch (InvocationTargetException failure) {
            // A failure inside the mod's getter skips this action. Member failures reach the adapter fail-safe.
            throw new IllegalStateException("Could not read Blazier getItems()", failure.getTargetException());
        }
    }

    private static Interaction beginPlace(LivingEntity entity, Level level, BlockPos pos, ItemStack stack) {
        try {
            Packet packet = PACKET.get();
            if (!(entity instanceof ServerPlayer player) || packet == null || !packet.valid
                    || player != packet.player || !packet.pos.equals(pos) || stack == null || stack.isEmpty()
                    || (stack != player.getItemInHand(InteractionHand.MAIN_HAND)
                            && stack != player.getItemInHand(InteractionHand.OFF_HAND))) return null;
            return beginInteraction(level, pos, player);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:BlazierActions.place", failure);
            return null;
        }
    }

    public static void dump(Level level, BlockPos pos, NonNullList<ItemStack> items, Runnable call) {
        Interaction interaction = INTERACTION.get();
        if (interaction == null || !interaction.valid || !interaction.packet.valid
                || level != interaction.level || !interaction.pos.equals(pos)) {
            call.run();
            return;
        }

        List<ItemStack> copies = captureSpill(interaction, items);
        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            if (!completed) interaction.valid = false;
        }
        if (copies != null && interaction.valid) {
            interaction.direction = TransactionDirection.WITHDRAWAL;
            interaction.moves = copies;
        }
    }

    private static List<ItemStack> captureSpill(Interaction interaction, NonNullList<ItemStack> items) {
        if (interaction.dumpStarted || !interaction.moves.isEmpty()) {
            interaction.valid = false;
            return null;
        }
        // Mark the call before invoking it so a reentrant spill cannot claim the same interaction.
        interaction.dumpStarted = true;
        try {
            if (items == null || items.size() > MAX_MOVES) return null;
            List<ItemStack> copies = new ArrayList<>(items.size());
            for (ItemStack stack : items) {
                if (!stack.isEmpty()) copies.add(stack.copy());
            }
            return copies;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            interaction.valid = false;
            actionNotRecorded("adapter:BlazierActions.dump", failure);
            return null;
        }
    }

    public static void finishInteraction(Interaction interaction, boolean consumed) {
        if (interaction == null || INTERACTION.get() != interaction) return;
        String site = "adapter:BlazierActions.finishInteraction";
        try {
            Packet packet = interaction.packet;
            ServerPlayer player = packet.player;
            if (PACKET.get() != packet || !packet.valid || !packet.modeUnchanged()
                    || !consumed || !interaction.valid || interaction.moves.isEmpty()
                    || !enabled(player) || player.serverLevel() != interaction.level
                    || !ContainerTransactionRecordingPolicy.enabled(interaction.direction)) return;
            var location = interaction.frame.currentLocation().orElse(null);
            if (location == null) return;

            BlockPos position = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, position, interaction.label,
                    BackingContextKind.WORLD_BLOCK, dimension + "|" + position.getX() + ","
                            + position.getY() + "," + position.getZ() + "|mynethersdelight");
            EventTrailManager manager = EventTrailManager.getInstance();
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                long sequence = 1L;
                for (ItemStack stack : interaction.moves) {
                    var evidence = new InventoryTransactionEvidence(interaction.when, player.getUUID(),
                            player.getGameProfile().getName(), false, interaction.id, sequence++,
                            interaction.direction, InventoryItemIdentity.of(stack), stack.getCount(), target,
                            PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                    batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
                }
            });
            if (!stored) actionNotRecorded(site, new IllegalStateException("Blazier transaction batch refused"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(site, failure);
        } finally {
            interaction.valid = false;
            INTERACTION.remove();
        }
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void actionNotRecorded(String site, Throwable failure) {
        failed(site, failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a My Nether's Delight Blazier action ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics cannot change the result of the mod's call.
        }
    }

    private static void failed(String site, Throwable failure) {
        try {
            AdapterFailSafe.report(AdapterKey.MY_NETHERS_DELIGHT, site, failure);
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Keep the observation fail-closed even if the reporter cannot initialize.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final GameType mode;
        private final BlockPos pos;
        private boolean valid = true;
        private int interactions;

        private Packet(ServerPlayer player, BlockPos pos) {
            this.player = player;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.pos = pos;
        }

        private boolean modeUnchanged() {
            if (player.gameMode.getGameModeForPlayer() == mode) return true;
            // A later switch back must not make this packet's evidence publishable.
            valid = false;
            return false;
        }
    }

    public static final class Interaction {
        private final Packet packet;
        private final ServerLevel level;
        private final BlockPos pos;
        private final AuditBlockLocations.Frame frame;
        private final long when;
        private final long id;
        private final String label;
        private List<ItemStack> moves = List.of();
        private TransactionDirection direction;
        private boolean dumpStarted;
        private boolean valid = true;

        private Interaction(Packet packet, ServerLevel level, BlockPos pos, AuditBlockLocations.Frame frame,
                            long when, long id, String label) {
            this.packet = packet;
            this.level = level;
            this.pos = pos;
            this.frame = frame;
            this.when = when;
            this.id = id;
            this.label = label;
        }
    }
}
