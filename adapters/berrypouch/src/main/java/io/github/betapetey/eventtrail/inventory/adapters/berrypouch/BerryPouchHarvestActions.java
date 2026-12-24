package io.github.betapetey.eventtrail.inventory.adapters.berrypouch;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedItemPickupEvidence;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CreativeStoreMoves;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Records the produce delivered at each harvested position during one Apricorn Basket click. */
public final class BerryPouchHarvestActions {
    private static final ThreadLocal<Click> CLICK = new ThreadLocal<>();
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    private static final int MAX_ENTRIES = 512;

    private BerryPouchHarvestActions() {}

    public static Boolean click(ServerPlayer player, InteractionHand hand, BlockPos pos, Supplier<Boolean> call) {
        Click click = openClick(player, hand, pos);
        if (click == null) return call.get();

        boolean completed = false;
        try {
            Boolean result = call.get();
            completed = true;
            return result;
        } finally {
            finish(click, completed);
        }
    }

    private static Click openClick(ServerPlayer player, InteractionHand hand, BlockPos pos) {
        try {
            Click previous = CLICK.get();
            if (previous != null) {
                previous.valid = false;
                return null;
            }
            if (!eligible(player) || hand == null || pos == null || player.isShiftKeyDown()) return null;
            ItemStack held = player.getItemInHand(hand);
            if (held.isEmpty()) return null;

            Click click = new Click(player, player.serverLevel(), held, System.currentTimeMillis());
            CLICK.set(click);
            return click;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:BerryPouchHarvestActions.click", failure);
            return null;
        }
    }

    public static Long position(boolean apricorn, ServerLevel level, Player player, ItemStack basket, BlockPos pos,
                                Supplier<Long> call) {
        Click click = CLICK.get();
        if (click == null || !openPosition(click, apricorn, level, player, basket, pos)) return call.get();

        boolean completed = false;
        try {
            Long result = call.get();
            completed = true;
            return result;
        } finally {
            click.current = null;
            if (!completed) click.valid = false;
        }
    }

    private static boolean openPosition(Click click, boolean apricorn, ServerLevel level, Player player,
                                        ItemStack basket, BlockPos pos) {
        try {
            if (click.current != null) {
                click.valid = false;
                return false;
            }
            if (!click.valid || player != click.player || level != click.level || pos == null
                    || (apricorn && (basket != click.held || basket.isEmpty()))) return false;

            click.current = new Position(apricorn, basket, pos.immutable());
            return true;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed("adapter:BerryPouchHarvestActions.position", failure);
            return false;
        }
    }

    public static void pouch(Player player, ItemStack stack, Runnable call) {
        Click click = CLICK.get();
        Position position = berryPosition(click);
        ItemStack before = null;
        try {
            if (position != null && player == click.player && stack != null && !stack.isEmpty()) {
                before = stack.copy();
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed("adapter:BerryPouchHarvestActions.pouch", failure);
        }

        call.run();
        if (before != null) {
            measureBerryGain(click, position, before, stack, Destination.POUCH,
                    "adapter:BerryPouchHarvestActions.pouch");
        }
    }

    public static boolean inventory(Inventory inventory, ItemStack stack, BooleanSupplier call) {
        Click click = CLICK.get();
        Position position = berryPosition(click);
        ItemStack before = null;
        boolean creative = false;
        long inventoryBefore = -1;
        try {
            if (position != null && inventory != null && inventory.player == click.player
                    && stack != null && !stack.isEmpty()) {
                if (click.player.gameMode.getGameModeForPlayer() != click.mode) {
                    click.valid = false;
                } else {
                    creative = click.mode == GameType.CREATIVE;
                    before = stack.copy();
                    if (creative && CreativeStoreMoves.hasRoomFor(inventory, InventoryItemIdentity.of(before))) {
                        inventoryBefore = matchingInventoryCount(inventory, before);
                    }
                }
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed("adapter:BerryPouchHarvestActions.inventory", failure);
        }

        boolean result = call.getAsBoolean();
        if (inventoryBefore >= 0) {
            measureCreativeInventoryGain(click, position, inventory, before, inventoryBefore, stack);
        } else if (!creative && before != null) {
            measureBerryGain(click, position, before, stack, Destination.INVENTORY,
                    "adapter:BerryPouchHarvestActions.inventory");
        }
        return result;
    }

    private static void measureCreativeInventoryGain(Click click, Position position, Inventory inventory,
                                                     ItemStack before, long inventoryBefore, ItemStack remainder) {
        try {
            // The creative add may empty the offer even after only part of it fitted.
            long gain = matchingInventoryCount(inventory, before) - inventoryBefore;
            if (gain <= 0) return;
            click.inventoryChanged = true;
            long removed = (long) before.getCount() - remainder.getCount();
            if (gain <= removed && removed <= before.getCount()
                    && (remainder.isEmpty() || ItemStack.isSameItemSameComponents(before, remainder))) {
                addEntry(click, position, Destination.INVENTORY, before.copyWithCount((int) gain));
            } else {
                click.valid = false;
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed("adapter:BerryPouchHarvestActions.inventory", failure);
        }
    }

    private static long matchingInventoryCount(Inventory inventory, ItemStack offered) {
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, offered)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private static Position berryPosition(Click click) {
        if (click == null || click.current == null || click.current.apricorn()) return null;
        return click.current;
    }

    private static void measureBerryGain(Click click, Position position, ItemStack before, ItemStack stack,
                                         Destination destination, String site) {
        try {
            int previous = before.getCount();
            long delta = (long) previous - stack.getCount();
            if (delta < 0 || delta > previous) {
                click.valid = false;
            } else if (delta > 0) {
                if (destination == Destination.INVENTORY) click.inventoryChanged = true;
                addEntry(click, position, destination, before.copyWithCount((int) delta));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed(site, failure);
        }
    }

    public static long basket(ItemStack basket, Item item, long amount, LongSupplier call) {
        Click click = CLICK.get();
        Position position = click == null ? null : click.current;
        if (position == null || !position.apricorn() || basket != position.basket() || item == null || amount <= 0) {
            return call.getAsLong();
        }

        long stored = call.getAsLong();
        try {
            if (stored < 0 || stored > amount || stored > Integer.MAX_VALUE) {
                click.valid = false;
            } else if (stored > 0) {
                click.inventoryChanged = true;
                addEntry(click, position, Destination.BASKET, new ItemStack(item, (int) stored));
            }
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            click.valid = false;
            failed("adapter:BerryPouchHarvestActions.basket", failure);
        }
        return stored;
    }

    private static void addEntry(Click click, Position position, Destination destination, ItemStack stack) {
        if (click.entries.size() >= MAX_ENTRIES) {
            click.valid = false;
            return;
        }
        click.entries.add(new Entry(destination, position.pos(), stack));
    }

    private static void finish(Click click, boolean completed) {
        if (CLICK.get() != click) return;
        try {
            if (!completed) return;
            if (click.inventoryChanged) {
                try {
                    UniversalContainerTracker.onCommittedPlayerInventoryMutation(click.player);
                } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                    failed("adapter:BerryPouchHarvestActions.resync", failure);
                }
            }

            if (!click.valid || click.current != null || click.entries.isEmpty()
                    || !EventTrailConfig.TRACK_ITEM_PICKUPS.get() || click.player.serverLevel() != click.level
                    || click.player.isRemoved() || !NeoForgePlayerProvenance.isAdmittedPlayer(click.player)
                    || !enabled(click.player) || click.mode != click.player.gameMode.getGameModeForPlayer()) return;

            List<AuditLocation> places = new ArrayList<>();
            for (Entry entry : click.entries) {
                AuditBlockLocations.capture(click.level, entry.pos()).flatMap(AuditBlockLocations.Frame::currentLocation)
                        .ifPresent(places::add);
            }
            if (places.size() != click.entries.size()) {
                RecordingGaps.drop(AdapterKey.BERRY_POUCH, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, "harvest at an unknown place");
                return;
            }

            ActionRecordBatch.collect(EventTrailManager.getInstance()::tryLogAll, batch -> {
                for (int i = 0; i < places.size(); i++) {
                    Entry entry = click.entries.get(i);
                    ActorProvenance actor = NeoForgePlayerProvenance.capture(
                            click.player, ActorProvenance.Causality.DIRECT, null).orElseThrow();
                    var evidence = new CommittedItemPickupEvidence(click.when, UUID.randomUUID(), actor,
                            places.get(i).dimensionId(), places.get(i).position(), entry.stack(),
                            CommittedItemPickupEvidence.ProofKind.PLAYER_INVENTORY_NET_GAIN);
                    batch.add(ItemPickupEvidenceNormalizer.toAuditRecord(
                            evidence, EventTrailManager.getInstance().canAcceptAuditWrite()));
                }
            });
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            click.valid = false;
            CLICK.remove();
        }
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:BerryPouchHarvestActions.finish", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Berry Pouch harvest click ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // Observation diagnostics cannot affect the harvest's outcome.
        }
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.BERRY_POUCH, site, failure);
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

    private enum Destination {
        POUCH("Berry Pouch harvest: into the equipped pouch"),
        INVENTORY("Berry Pouch harvest: into the inventory"),
        BASKET("Berry Pouch harvest: into the Apricorn Basket");

        private final String detail;

        Destination(String detail) {
            this.detail = detail;
        }
    }

    private record Position(boolean apricorn, ItemStack basket, BlockPos pos) {}

    private record Entry(Destination destination, BlockPos pos, ItemStack stack) {}

    private static final class Click {
        final ServerPlayer player;
        final ServerLevel level;
        final ItemStack held;
        final GameType mode;
        final long when;
        final List<Entry> entries = new ArrayList<>();
        boolean valid = true;
        boolean inventoryChanged;
        Position current;

        Click(ServerPlayer player, ServerLevel level, ItemStack held, long when) {
            this.player = player;
            this.level = level;
            this.held = held;
            this.mode = player.gameMode.getGameModeForPlayer();
            this.when = when;
        }
    }
}
