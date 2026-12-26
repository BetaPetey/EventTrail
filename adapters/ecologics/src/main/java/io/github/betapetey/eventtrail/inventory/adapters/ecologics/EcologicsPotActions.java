package io.github.betapetey.eventtrail.inventory.adapters.ecologics;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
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
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Records a single proved deposit through the Ecologics Pot's player interaction. */
public final class EcologicsPotActions {
    private static final String POT_BLOCK = "samebutdifferent.ecologics.block.PotBlock";
    private static final String POT_ENTITY = "samebutdifferent.ecologics.block.entity.PotBlockEntity";
    private static final int POT_SLOTS = 9;
    /** The classes whose blocks this adapter records itself; finishInteraction claims the block of each move. */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(
            POT_BLOCK, POT_ENTITY);

    private static final ThreadLocal<Packet> PACKET = new ThreadLocal<>();
    private static final ThreadLocal<Interaction> INTERACTION = new ThreadLocal<>();
    private static final AtomicLong NEXT_INTERACTION = new AtomicLong();
    private static final String PROVIDER = "ecologics-pot-2.3.10";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private EcologicsPotActions() {}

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
                    || !POT_BLOCK.equals(level.getBlockState(pos).getBlock().getClass().getName())
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            GameType mode = player.gameMode.getGameModeForPlayer();
            if (mode == null) return null;
            BlockEntity pot = mode == GameType.CREATIVE ? level.getBlockEntity(pos) : null;
            if (mode == GameType.CREATIVE && (pot == null || !POT_ENTITY.equals(pot.getClass().getName())
                    || pot.isRemoved() || pot.getLevel() != level || !pos.equals(pot.getBlockPos()))) return null;
            Packet packet = new Packet(player, level, pos.immutable(), hand, mode, pot);
            PACKET.set(packet);
            return packet;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:EcologicsPotActions.beginPacket", failure);
            return null;
        }
    }

    public static void finishPacket(Packet packet, boolean completed) {
        if (packet == null) return;
        // The claimed put still has no entry, and nothing else has counted it.
        boolean owed = false;
        try {
            owed = PACKET.get() == packet && packet.deposit != null
                    && ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT);
            if (!owed || !completed || !packet.valid || INTERACTION.get() != null || !packet.sameMode()
                    || !eligible(packet.player) || packet.player.serverLevel() != packet.level
                    || !packet.hasOriginalPot()) return;
            if (!EventTrailManager.getInstance().admitCapture()) {
                owed = false; // counted there
                return;
            }

            Deposit deposit = packet.deposit;
            var location = deposit.frame().currentLocation().orElse(null);
            if (location == null) return;
            BlockPos position = location.position();
            String dimension = location.dimensionId().toString();
            ContainerTarget target = ContainerTarget.block(dimension, position, deposit.label(),
                    BackingContextKind.WORLD_BLOCK, dimension + "|" + position.getX() + ","
                            + position.getY() + "," + position.getZ() + "|ecologics");
            EventTrailManager manager = EventTrailManager.getInstance();
            boolean[] proven = new boolean[1]; // asked once, for the batch and for the gap
            boolean recorded = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                var evidence = new InventoryTransactionEvidence(packet.when, packet.player.getUUID(),
                        packet.player.getGameProfile().getName(), false, deposit.id(), 1L,
                        TransactionDirection.DEPOSIT, InventoryItemIdentity.of(deposit.item()),
                        deposit.item().getCount(), target, PROVIDER, EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                        InventorySlotRole.STORAGE);
                var records = InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite());
                proven[0] = packet.valid && packet.sameMode();
                if (proven[0]) batch.addAll(records);
            });
            owed = !proven[0]; // the batch stayed empty
            if (!recorded) {
                actionNotRecorded("adapter:EcologicsPotActions.finishPacket",
                        new IllegalStateException("Ecologics Pot deposit batch was refused"));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            owed = false; // counted there
            actionNotRecorded("adapter:EcologicsPotActions.finishPacket", failure);
        } finally {
            packet.valid = false;
            if (PACKET.get() == packet) PACKET.remove();
            if (owed) RecordingGaps.drop(AdapterKey.ECOLOGICS, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE,
                    "Ecologics Pot click that was not one finished put");
        }
    }

    public static ItemInteractionResult potUse(String blockClassName, ItemStack stack, Level level, BlockPos pos,
                                               Player player, InteractionHand hand, Supplier<ItemInteractionResult> call) {
        Interaction interaction = beginInteraction(blockClassName, stack, level, pos, player, hand);
        if (interaction == null) return call.get();

        boolean completed = false;
        boolean success = false;
        try {
            ItemInteractionResult result = call.get();
            completed = true;
            success = result == ItemInteractionResult.SUCCESS;
            if (success) {
                try {
                    interaction.moved = interaction.packet.sameMode()
                            && (interaction.creative == null
                                ? stack.getCount() == interaction.countBefore - 1
                                : creativePutProved(interaction));
                } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                    interaction.valid = false;
                    actionNotRecorded("adapter:EcologicsPotActions.potUse", failure);
                }
            }
            return result;
        } finally {
            if (!completed) interaction.packet.valid = false;
            finishInteraction(interaction, success);
        }
    }

    private static Interaction beginInteraction(String blockClassName, ItemStack stack, Level level, BlockPos pos,
                                                Player player, InteractionHand hand) {
        try {
            Interaction active = INTERACTION.get();
            if (active != null) {
                active.valid = false;
                active.packet.valid = false;
                return null;
            }
            Packet packet = PACKET.get();
            if (!POT_BLOCK.equals(blockClassName) || packet == null || !packet.valid || packet.level != level
                    || packet.player != player || !packet.pos.equals(pos) || packet.hand != hand) return null;
            if (packet.deposit != null) {
                packet.valid = false;
                return null;
            }
            if (!packet.sameMode() || !eligible(packet.player) || packet.player.serverLevel() != level
                    || stack == null || stack.isEmpty() || stack != player.getItemInHand(hand)) return null;
            var frame = AuditBlockLocations.capture(level, pos).orElse(null);
            if (frame == null || !frame.isCurrent()) return null;

            ItemStack heldCopy = stack.copyWithCount(1);
            int countBefore = stack.getCount();
            String label = blockLabel(packet.level, packet.pos);
            if (!EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_INTERACTION.incrementAndGet();
            if (id <= 0L) return null;

            CreativePut creative = packet.mode == GameType.CREATIVE ? capturePut(packet, stack) : null;
            if (!packet.valid || (packet.mode == GameType.CREATIVE
                    && (creative == null || !ItemStack.isSameItemSameComponents(heldCopy, creative.hand())))) return null;
            Interaction interaction = new Interaction(packet, new Deposit(frame, heldCopy, id, label), countBefore,
                    creative);
            INTERACTION.set(interaction);
            return interaction;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded("adapter:EcologicsPotActions.beginInteraction", failure);
            return null;
        }
    }

    private static CreativePut capturePut(Packet packet, ItemStack stack) {
        if (CommandPresence.inCommand()) return null;
        long commandCount = CommandEntryCount.count();
        if (!packet.hasOriginalPot() || packet.player.getItemInHand(packet.hand) != stack || stack.isEmpty()) return null;
        ItemStack handBefore = stack.copy();
        NonNullList<?> items = potItems(packet.pot);
        if (items == null || items.size() != POT_SLOTS) return null;
        List<ItemStack> before = new ArrayList<>(POT_SLOTS);
        int emptySlot = -1;
        for (Object value : items) {
            if (!(value instanceof ItemStack item)) return null;
            if (emptySlot == -1 && item.isEmpty()) emptySlot = before.size();
            before.add(item.copy());
        }
        return emptySlot < 0 ? null : new CreativePut(items, before, emptySlot, handBefore, commandCount);
    }

    private static boolean creativePutProved(Interaction interaction) {
        Packet packet = interaction.packet;
        CreativePut creative = interaction.creative;
        if (!packet.hasOriginalPot()) return false;
        NonNullList<?> after = potItems(packet.pot);
        if (after != creative.items() || after.size() != creative.before().size()) return false;
        for (int slot = 0; slot < after.size(); slot++) {
            ItemStack expected = slot == creative.emptySlot() ? interaction.deposit.item() : creative.before().get(slot);
            if (!(after.get(slot) instanceof ItemStack actual) || !ItemStack.matches(expected, actual)) return false;
        }
        return ItemStack.matches(creative.hand(), packet.player.getItemInHand(packet.hand))
                && !CommandPresence.inCommand() && CommandEntryCount.count() == creative.commandCount();
    }

    private static NonNullList<?> potItems(BlockEntity pot) {
        try {
            var accessor = pot.getClass().getMethod("getItems");
            if (accessor.getReturnType() != NonNullList.class || Modifier.isStatic(accessor.getModifiers())) return null;
            return (NonNullList<?>) accessor.invoke(pot);
        } catch (ReflectiveOperationException failure) {
            return null;
        }
    }

    private static void finishInteraction(Interaction interaction, boolean success) {
        Packet packet = interaction.packet;
        try {
            if (INTERACTION.get() != interaction || !success || !interaction.valid || !interaction.moved
                    || PACKET.get() != packet || !packet.valid || !packet.sameMode() || !enabled(packet.player)
                    || packet.player.serverLevel() != packet.level
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.DEPOSIT)
                    || interaction.deposit.frame().currentLocation().isEmpty()
                    || !interaction.valid || !packet.valid) return;
            // Publish at packet return so a second Pot move or a failed packet discards the deposit.
            packet.deposit = interaction.deposit;
            // From here on this adapter speaks for the click: the general direct-store rule closes before it.
            DirectStoreClaims.claimForAction(packet.level, packet.pos);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            packet.valid = false;
            actionNotRecorded("adapter:EcologicsPotActions.finishInteraction", failure);
        } finally {
            interaction.valid = false;
            if (INTERACTION.get() == interaction) INTERACTION.remove();
        }
    }

    private static String blockLabel(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return AdapterKey.ECOLOGICS.displayName();
        String name = state.getBlock().getName().getString();
        return name.isBlank() ? AdapterKey.ECOLOGICS.displayName() : name;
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

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.ECOLOGICS, site, failure);
    }

    private static void actionNotRecorded(String site, Throwable failure) {
        failed(site, failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record an Ecologics Pot deposit ({}); suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Diagnostics cannot affect gameplay.
        }
    }

    public static final class Packet {
        private final ServerPlayer player;
        private final ServerLevel level;
        private final BlockPos pos;
        private final InteractionHand hand;
        private final GameType mode;
        private final BlockEntity pot;
        private final long when = System.currentTimeMillis();
        private boolean valid = true;
        private Deposit deposit;

        private Packet(ServerPlayer player, ServerLevel level, BlockPos pos, InteractionHand hand,
                       GameType mode, BlockEntity pot) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.hand = hand;
            this.mode = mode;
            this.pot = pot;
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

        private boolean hasOriginalPot() {
            return mode != GameType.CREATIVE || level.getBlockEntity(pos) == pot && !pot.isRemoved();
        }
    }

    private record Deposit(AuditBlockLocations.Frame frame, ItemStack item, long id, String label) {}

    private record CreativePut(NonNullList<?> items, List<ItemStack> before, int emptySlot, ItemStack hand,
                               long commandCount) {}

    private static final class Interaction {
        private final Packet packet;
        private final Deposit deposit;
        private final int countBefore;
        private final CreativePut creative;
        private boolean valid = true;
        private boolean moved;

        private Interaction(Packet packet, Deposit deposit, int countBefore, CreativePut creative) {
            this.packet = packet;
            this.deposit = deposit;
            this.countBefore = countBefore;
            this.creative = creative;
        }
    }
}
