package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceNormalizer;
import io.github.betapetey.eventtrail.events.evidence.ItemPickupEvidenceVerifier;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.player.AdvancementEvent.AdvancementEarnEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.items.IItemHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * NeoForge 1.21.1 boundary around the one player-inventory insertion in
 * {@link ItemEntity#playerTouch}. What a mod takes from the ground item before
 * that insertion is {@link GroundTakes}' share; the two never count one item twice.
 */
public final class NeoForgeItemPickupAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURE_DIAGNOSTICS =
            new RateLimitedDiagnosticGate(60_000L);
    private static final Boundary INACTIVE = new Boundary(null);
    private static final ThreadLocal<PrePickup> PICKUP_PRE = new ThreadLocal<>();
    private static final ResourceLocation QUARK_PICKARANG = ResourceLocation.parse("quark:pickarang");
    private static final ThreadLocal<PickarangReturn> PICKARANG_RETURN = new ThreadLocal<>();
    /**
     * FU-417: the mark on an item entity that a command tossed through a player's own drop (vanilla /give's overflow).
     * It is saved with the entity, so a restart, an unloaded chunk and a portal keep it.
     */
    private static final String COMMAND_TOSSED = "eventtrail:command_tossed";
    private static final ResourceLocation ALL_BOSSES = ResourceLocation.parse("cataclysm:kill_all_bosses");
    private static final ResourceLocation BOSS_DISC =
            ResourceLocation.parse("cataclysm:music_disc_the_cataclysmfarer");
    /** The mark on Cataclysm's fallen gift: the id of the player who earned it. Saved with the entity. */
    private static final String BOSS_GIFT = "eventtrail:boss_gift";
    private static final ThreadLocal<BossEarner> BOSS_EARNER = new ThreadLocal<>();

    /** Who is earning {@link #ALL_BOSSES} right now, and in which tick, in case a failing listener hides the end. */
    private record BossEarner(ServerPlayer player, int tick) {
    }

    private NeoForgeItemPickupAuditBridge() {
    }

    /**
     * FU-417 (the Owner, 12-04, item C; 12:12 AM 12-06): /give puts what fits into the player's inventory and tosses
     * the rest at the player through the player's own drop, then lets only that player pick it up at once. That
     * pickup is the command delivering its own items, so it writes no pickup row, the same as a /give into an
     * inventory with room. Called for every toss CommonHooks returns; it marks the item only while a command is known
     * to run ({@link CommandPresence#knownInCommand}), so a toss whose command state cannot be read stays unmarked and
     * its pickup keeps its row. Summoned items and spilled loot never pass a player's toss, so their pickups keep
     * their rows. When the game merges it on the ground with an item that no command tossed, see {@link #pilesMerged}.
     * Never throws.
     */
    public static void observeCommandToss(ItemEntity entity) {
        try {
            if (entity == null || !CommandPresence.knownInCommand()) return;
            entity.getPersistentData().putBoolean(COMMAND_TOSSED, true);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("mark a command's item toss", failure);
        }
    }

    /** Whether {@link #observeCommandToss} marked this item, in this run of the server or an earlier one. */
    static boolean commandTossed(ItemEntity entity) {
        return entity != null && entity.getPersistentData().getBoolean(COMMAND_TOSSED);
    }

    /**
     * FU-417: the game put {@code joined} into {@code pile} on the ground. It merges only items named for the same
     * player. The pile is still a command's delivery only when both were; else its pickup writes a row, with all that
     * the player gains, the command's part included. Never throws.
     */
    public static void pilesMerged(ItemEntity pile, ItemEntity joined) {
        try {
            if (commandTossed(pile) && !commandTossed(joined)) pile.getPersistentData().remove(COMMAND_TOSSED);
            String gift = pile.getPersistentData().getString(BOSS_GIFT);
            if (!gift.equals(joined.getPersistentData().getString(BOSS_GIFT))) {
                pile.getPersistentData().remove(BOSS_GIFT);
            }
        } catch (RuntimeException | LinkageError failure) {
            logFailure("merge a command's item toss", failure);
        }
    }

    /**
     * FU-417: a pickup is the command's own delivery only when a command tossed the item and set the picking player as
     * the one player who may take it (/give's overflow). A command toss nobody was named for, or a pickup by anyone
     * else, keeps its row.
     */
    static boolean isCommandDelivery(boolean tossedByCommand, UUID target, UUID picker) {
        return tossedByCommand && target != null && target.equals(picker);
    }

    /** Opens and ends {@link #BOSS_EARNER}: the first and the last to hear that a player earned an advancement. */
    public static void register(IEventBus bus) {
        bus.addListener(EventPriority.HIGHEST, false, AdvancementEarnEvent.class, event -> {
            BOSS_EARNER.remove();
            if (ALL_BOSSES.equals(event.getAdvancement().id()) && event.getEntity() instanceof ServerPlayer player) {
                BOSS_EARNER.set(new BossEarner(player, player.server.getTickCount()));
            }
        });
        bus.addListener(EventPriority.LOWEST, false, AdvancementEarnEvent.class, event -> BOSS_EARNER.remove());
    }

    /**
     * The Owner, 10:59 AM 12-14: Cataclysm's gift for killing every boss counts as /give for the player who earned it. With
     * a full inventory the mod lets the disc fall through the player's own drop, so that one toss is marked, inside the
     * event only, and that player's own pickup of it writes no row. Anyone else's pickup does. Never throws.
     */
    static void observeBossGift(Player player, ItemEntity entity) {
        try {
            BossEarner earner = BOSS_EARNER.get();
            if (earner == null || entity == null || player != earner.player
                    || earner.player.server.getTickCount() != earner.tick
                    || !isOneBossDisc(entity.getItem())) return;
            BOSS_EARNER.remove(); // the gift is one disc
            entity.getPersistentData().putString(BOSS_GIFT, player.getUUID().toString());
        } catch (RuntimeException | LinkageError failure) {
            logFailure("mark Cataclysm's fallen gift", failure);
        }
    }

    /**
     * Whether this is Cataclysm's fallen gift and the picker earned it; a bag that takes it for them changes nothing. The mark
     * stays on the entity when a function changes the item in it, so the item must still be the one disc.
     */
    static boolean isBossGift(ItemEntity entity, Player picker) {
        return entity.getPersistentData().getString(BOSS_GIFT).equals(picker.getUUID().toString())
                && isOneBossDisc(entity.getItem());
    }

    private static boolean isOneBossDisc(ItemStack stack) {
        return stack.getCount() == 1 && BOSS_DISC.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()));
    }

    /** Observes only Quark's native call to ItemEntity.playerTouch. It cannot supply a pickup actor or receipt. */
    public static void observeQuarkReturn(
            ItemEntity entity, Player picker, Level projectileLevel, ResourceLocation projectileType,
            Runnable touch) {
        PickarangReturn previous = PICKARANG_RETURN.get();
        PickarangReturn current = null;
        if (QUARK_PICKARANG.equals(projectileType) && picker instanceof ServerPlayer player
                && projectileLevel instanceof ServerLevel level && !player.isRemoved()
                && livePickup(entity, player, level)) {
            current = new PickarangReturn(entity, player, level);
        }
        if (previous == null && current == null) {
            touch.run();
            return;
        }
        PICKARANG_RETURN.set(current);
        try {
            touch.run();
        } finally {
            restorePickarangReturn(previous);
        }
    }

    private static void restorePickarangReturn(PickarangReturn previous) {
        if (previous == null) PICKARANG_RETURN.remove();
        else PICKARANG_RETURN.set(previous);
    }

    private static PickarangReturn claimPickarangReturn(ItemEntity entity, ServerPlayer player, ServerLevel level) {
        PickarangReturn current = PICKARANG_RETURN.get();
        if (current == null || current.entity != entity || current.player != player || current.level != level
                || current.commandCheck == null || current.claimed || player.isRemoved()) return null;
        // The same handoff cannot decorate a second insertion, even if its receiver and picker are identical.
        current.claimed = true;
        return current.commandCheck.getAsBoolean() ? null : current;
    }

    /** Captures immutable post-Pre input and exact accountable possession count. */
    public static Boundary begin(
            ItemEntity itemEntity,
            Inventory inventory,
            ItemStack sourceStack) {
        try {
            if (inventory == null
                    || !(inventory.player instanceof ServerPlayer player)
                    || itemEntity == null
                    || sourceStack == null
                    || sourceStack.isEmpty()
                    || itemEntity.getItem() != sourceStack
                    || player.getInventory() != inventory
                    || !(itemEntity.level() instanceof ServerLevel level)
                    || player.level() != level
                    || !level.getServer().isSameThread()
                    || !itemEntity.isAddedToLevel()
                    || itemEntity.isRemoved()
                    || level.getEntity(itemEntity.getUUID()) != itemEntity) {
                return INACTIVE;
            }

            ItemStack original = sourceStack.copy();
            return new Boundary(new PendingInsertion(
                    System.currentTimeMillis(),
                    itemEntity,
                    inventory,
                    player,
                    sourceStack,
                    level,
                    resolveAuditActor(player),
                    itemEntity.getUUID(),
                    itemEntity.blockPosition(),
                    original,
                    exactPossessionCount(inventory, original),
                    claimPickarangReturn(itemEntity, player, level),
                    isBossGift(itemEntity, player) || isCommandDelivery(
                            commandTossed(itemEntity), itemEntity.getTarget(), player.getUUID())));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture item-pickup input", failure);
            return INACTIVE;
        }
    }

    /**
     * Verifies the exact original-minus-remainder delta against the player's
     * component-aware inventory gain immediately after Inventory.add returns.
     */
    public static void finish(
            Boundary boundary,
            ItemEntity itemEntity,
            Inventory inventory,
            ItemStack remainder) {
        PendingInsertion pending = boundary == null ? null : boundary.claim();
        if (pending == null) return;

        try {
            // This insertion is judged here, so a touch still open round it (a mod's nested pickup) must not count it.
            GroundTakes.taken(pending.itemEntity,
                    ItemPickupEvidenceVerifier.acceptedStack(pending.originalStack, remainder).getCount());
            if (itemEntity != pending.itemEntity
                    || inventory != pending.inventory
                    || inventory.player != pending.player
                    || remainder != pending.sourceStack
                    || itemEntity.getItem() != pending.sourceStack
                    || itemEntity.level() != pending.level
                    || pending.player.level() != pending.level
                    || !pending.level.getServer().isSameThread()
                    || !itemEntity.isAddedToLevel()
                    || itemEntity.isRemoved()
                    || pending.level.getEntity(pending.itemEntityId) != itemEntity) {
                return;
            }

            long after = exactPossessionCount(inventory, pending.originalStack);
            ItemStack remainderSnapshot = remainder == null ? null : remainder.copy();
            ItemStack accepted = ItemPickupEvidenceVerifier.acceptedStack(
                    pending.originalStack, remainderSnapshot);
            if (accepted.isEmpty()
                    || after < pending.possessionBefore
                    || after - pending.possessionBefore != accepted.getCount()) {
                return;
            }

            try {
                UniversalContainerTracker.onCommittedPlayerInventoryMutation(pending.player);
            } catch (RuntimeException | LinkageError failure) {
                logFailure("resynchronize container possession", failure);
            }
            // FU-417: the command's own delivery (/give's overflow) writes no row; the resync above still ran.
            if (pending.commandDelivery) return;
            if (pending.actor == null
                    || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()
                    || pending.actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER
                    || !EventTrailManager.getInstance().admitCapture()) {
                return;
            }

            ItemPickupEvidenceVerifier.verifyPlayerInventoryGain(
                            pending.timestamp,
                            pending.itemEntityId,
                            pending.actor,
                            pending.level.dimension().location(),
                            pending.position,
                            pending.originalStack,
                            remainderSnapshot,
                            pending.possessionBefore,
                            after)
                    .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                            evidence,
                            EventTrailManager.getInstance().canAcceptAuditWrite(),
                            pending.pickarangReturn != null && pending.pickarangReturn.stillApplies()))
                    .ifPresent(entry -> EventTrailManager.getInstance().log(entry));
        } catch (RuntimeException | LinkageError failure) {
            logFailure("verify item-pickup possession", failure);
        }
    }

    /**
     * The returned event is the exact instance NeoForge posted for this playerTouch.
     * Defer receipts until dispatch ends so an artificial event or a later listener
     * restoring the ground stack cannot lend evidence to this pickup.
     */
    public static ItemEntityPickupEvent.Pre observePickupPre(
            ItemEntity entity, Player player, BooleanSupplier duringCommand,
            Supplier<ItemEntityPickupEvent.Pre> dispatch) {
        PickarangReturn current = PICKARANG_RETURN.get();
        if (current == null) return dispatchPickupPre(entity, player, duringCommand, dispatch);

        boolean matches = current.entity == entity && current.player == player;
        boolean firstMatchingPre = matches && !current.sawMatchingPre;
        if (matches) {
            current.sawMatchingPre = true;
            // A second matching dispatch makes the identity of the native insertion ambiguous.
            current.commandCheck = null;
        }
        // A listener can touch the same entity reentrantly. It must never see the outer native handoff.
        PICKARANG_RETURN.remove();
        ItemEntityPickupEvent.Pre event;
        try {
            event = dispatchPickupPre(entity, player, duringCommand, dispatch);
        } finally {
            restorePickarangReturn(current);
        }
        if (firstMatchingPre && event != null && event.getItemEntity() == entity && event.getPlayer() == player
                && !duringCommand.getAsBoolean()) {
            current.commandCheck = duringCommand;
        }
        return event;
    }

    private static ItemEntityPickupEvent.Pre dispatchPickupPre(
            ItemEntity entity, Player player, BooleanSupplier duringCommand,
            Supplier<ItemEntityPickupEvent.Pre> dispatch) {
        GroundTakes.Take take = GroundTakes.open(entity, player, duringCommand);
        boolean returned = false;
        try {
            ItemEntityPickupEvent.Pre event = dispatchSackPre(entity, player, duringCommand, dispatch);
            returned = true;
            return event;
        } finally {
            GroundTakes.close(take, returned);
        }
    }

    private static ItemEntityPickupEvent.Pre dispatchSackPre(
            ItemEntity entity, Player player, BooleanSupplier duringCommand,
            Supplier<ItemEntityPickupEvent.Pre> dispatch) {
        PrePickup previous = PICKUP_PRE.get();
        PrePickup attempt = capturePre(entity, player, duringCommand);
        if (attempt == null && previous == null) return dispatch.get();

        PICKUP_PRE.set(attempt);
        ItemEntityPickupEvent.Pre event;
        try {
            event = dispatch.get();
        } finally {
            if (previous == null) PICKUP_PRE.remove();
            else PICKUP_PRE.set(previous);
        }
        if (attempt != null) attempt.publish(event);
        return event;
    }

    private static PrePickup capturePre(ItemEntity entity, Player player, BooleanSupplier duringCommand) {
        try {
            // Only the Actually Additions Sack opens an attempt; with its key off nothing reads one, so skip the capture.
            if (!AdapterFailSafe.active(AdapterKey.ACTUALLYADDITIONS)) return null;
            if (!(player instanceof ServerPlayer serverPlayer)
                    || !(entity.level() instanceof ServerLevel level)
                    || !entity.isAlive() || entity.hasPickUpDelay() || serverPlayer.isRemoved()
                    || duringCommand.getAsBoolean()
                    || isCommandDelivery(commandTossed(entity), entity.getTarget(), player.getUUID())
                    || isBossGift(entity, player)
                    || !livePickup(entity, serverPlayer, level)) {
                return null;
            }

            ItemStack source = entity.getItem();
            if (source.isEmpty()) return null;
            return new PrePickup(entity, serverPlayer, level, source, duringCommand);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("capture Sack pickup input", failure);
            return null;
        }
    }

    private static boolean livePickup(ItemEntity entity, ServerPlayer player, ServerLevel level) {
        return entity.level() == level && player.level() == level && level.getServer().isSameThread()
                && entity.isAddedToLevel() && !entity.isRemoved()
                && level.getEntity(entity.getUUID()) == entity;
    }

    /** Only the optional callback opens the store and disposal witnesses. */
    public static void observeSackCallback(ItemEntityPickupEvent.Pre event, Runnable original) {
        PrePickup attempt = PICKUP_PRE.get();
        if (attempt == null) {
            original.run();
            return;
        }

        SackPickup previous = attempt.callback;
        SackPickup callback = attempt.open(event);
        attempt.callback = callback;
        try {
            original.run();
            if (callback != null) callback.returned = true;
        } finally {
            attempt.callback = previous;
        }
    }

    public static void observeSack(ItemEntityPickupEvent.Pre event, Consumer<SackPickup> observation) {
        PrePickup attempt = PICKUP_PRE.get();
        SackPickup callback = attempt == null ? null : attempt.callback;
        if (callback == null || callback.event != event || callback.invalid) return;
        try {
            if (attempt.duringCommand.getAsBoolean()) callback.invalid = true;
            else observation.accept(callback);
        } catch (RuntimeException | LinkageError failure) {
            callback.invalid = true;
            logFailure("observe Sack pickup proof", failure);
        }
    }

    private static final class PrePickup {
        private final ItemEntity entity;
        private final ServerPlayer player;
        private final ServerLevel level;
        private final ItemStack source;
        private final ItemStack original;
        private final BooleanSupplier duringCommand;
        private final long timestamp = System.currentTimeMillis();
        private final BlockPos position;
        private final Map<ItemEntityPickupEvent.Pre, SackPickup> callbacks = new IdentityHashMap<>();
        private SackPickup callback;

        private PrePickup(ItemEntity entity, ServerPlayer player, ServerLevel level, ItemStack source,
                BooleanSupplier duringCommand) {
            this.entity = entity;
            this.player = player;
            this.level = level;
            this.source = source;
            this.duringCommand = duringCommand;
            original = source.copy();
            position = entity.blockPosition().immutable();
        }

        private SackPickup open(ItemEntityPickupEvent.Pre event) {
            try {
                if (event.getPlayer() != player || event.getItemEntity() != entity
                        || callbacks.containsKey(event) || duringCommand.getAsBoolean()
                        || !livePickup(entity, player, level) || !entity.isAlive()
                        || entity.hasPickUpDelay() || entity.getItem() != source
                        || !ItemStack.matches(original, source)) {
                    return null;
                }
                ActorProvenance actor = resolveAuditActor(player);
                if (actor == null || actor.actorKind() == ActorProvenance.ActorKind.SYNTHETIC_PLAYER) return null;
                SackPickup opened = new SackPickup(this, event, actor);
                callbacks.put(event, opened);
                return opened;
            } catch (RuntimeException | LinkageError failure) {
                logFailure("admit Sack pickup callback", failure);
                return null;
            }
        }

        private void publish(ItemEntityPickupEvent.Pre event) {
            SackPickup proof = callbacks.get(event);
            if (proof == null || !proof.observedMutation) return;
            try {
                int accepted = ItemPickupEvidenceVerifier.acceptedStack(original, proof.remainder).getCount();
                boolean stillThere = entity.getItem() == source && unchangedOrLaterDecrease(proof.remainder, source)
                        && livePickup(entity, player, level);
                // A bag of the same player may have taken all the rest since, which empties or replaces the ground stack.
                if (!proof.returned || !proof.committed || proof.invalid
                        || !stillThere && !GroundTakes.restIsProved(entity, accepted)) {
                    rejectSack("the committed ground remainder changed or was unproved");
                    return;
                }
                if (player.isRemoved() || !NeoForgePlayerProvenance.isAdmittedPlayer(player)
                        || duringCommand.getAsBoolean()
                        || isCommandDelivery(commandTossed(entity), entity.getTarget(), player.getUUID())
                        || !EventTrailConfig.TRACK_ITEM_PICKUPS.get()
                        || !EventTrailManager.getInstance().admitCapture()) {
                    GroundTakes.taken(entity, accepted);
                    return;
                }

                // What a Sack no longer holds stays with the general rule, which counts it as a gap.
                GroundTakes.taken(entity, proof.publishReceipts());
            } catch (RuntimeException | LinkageError failure) {
                logFailure("verify Sack pickup proof", failure);
            }
        }
    }

    /** Witnesses from the exact Actually Additions callback, in the order its writes occur. */
    public static final class SackPickup {
        private final PrePickup attempt;
        private final ItemEntityPickupEvent.Pre event;
        private final ActorProvenance actor;
        private final List<SackReceipt> receipts = new ArrayList<>();
        private final Map<IItemHandler, SackReceipt> stores = new IdentityHashMap<>();
        private ItemStack remainder;
        private SackReceipt sack;
        private int nextCell;
        private ItemStack storeInput = ItemStack.EMPTY;
        private ItemStack voidInput = ItemStack.EMPTY;
        private CellRead cell;
        private CellWrite pendingWrite;
        private ItemStack beforeChange;
        private boolean observedMutation;
        private boolean committed;
        private boolean returned;
        private boolean invalid;

        private SackPickup(PrePickup attempt, ItemEntityPickupEvent.Pre event, ActorProvenance actor) {
            this.attempt = attempt;
            this.event = event;
            this.actor = actor;
            remainder = attempt.original;
        }

        public void selectSack(ItemStack stack, BooleanSupplier autoInsert, boolean enabled) {
            clearCell();
            nextCell = 0;
            storeInput = ItemStack.EMPTY;
            voidInput = ItemStack.EMPTY;
            sack = null;
            if (!enabled || stack.isEmpty()) return;

            Inventory inventory = attempt.player.getInventory();
            int found = -1;
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                if (inventory.getItem(slot) != stack) continue;
                if (found >= 0 || slot == inventory.selected) return;
                found = slot;
            }
            if (found >= 0) sack = new SackReceipt(found, stack, autoInsert);
        }

        /** Entered before the mod tests the Void Sack's component-backed filter. */
        public void inspectVoidFilter(ItemStack stack) {
            if (sack != null && sack.stack == stack && possessed(sack) && exactSource(attempt.source)) {
                voidInput = attempt.source.copy();
            }
        }

        /** Entered before the normal Sack's filter, with the handler resolved by the mod for this Sack. */
        public void resolveStore(IItemHandler handler) {
            if (sack != null && possessed(sack) && exactSource(attempt.source)) {
                sack.handler = handler;
                storeInput = attempt.source.copy();
            }
        }

        /** The pinned loop reads each actual cell in order, starting at zero, on filter success. */
        public void readCell(ItemStack stack) {
            clearCell();
            int index = nextCell++;
            if (permitsSource(false) && index < sack.handler.getSlots()
                    && sack.handler.getStackInSlot(index) == stack) {
                cell = new CellRead(index, stack, stack.copy());
            }
        }

        /** Runs before StackUtil.grow can mutate the occupied cell in place. */
        public void beforeOccupiedWrite(ItemStack stack, int gain) {
            observedMutation |= !storeInput.isEmpty();
            if (cell == null || cell.stack != stack || cell.before.isEmpty() || !permitsSource(false)
                    || !unchangedCell() || !ItemStack.isSameItemSameComponents(remainder, stack)
                    || gain <= 0 || gain != Math.min(remainder.getCount(), remainder.getMaxStackSize() - stack.getCount())) {
                return;
            }
            pendingWrite = new CellWrite(cell.index, stack.copyWithCount(stack.getCount() + gain), gain, false);
        }

        /** Runs on the copy that is passed to setStackInSlot for an empty cell. */
        public void beforeEmptyWrite(ItemStack source) {
            observedMutation |= !storeInput.isEmpty();
            if (cell == null || !cell.before.isEmpty() || !permitsSource(false)
                    || !exactSource(source) || !unchangedCell()) {
                return;
            }
            pendingWrite = new CellWrite(cell.index, source.copy(), source.getCount(), true);
        }

        private boolean unchangedCell() {
            return sack.handler.getStackInSlot(cell.index) == cell.stack
                    && ItemStack.matches(cell.before, cell.stack);
        }

        public void beforeSourceChange(ItemStack source, boolean voidSack, boolean zero, int amount) {
            beforeChange = null;
            observedMutation |= !(voidSack ? voidInput : storeInput).isEmpty();
            if (!exactSource(source) || !permitsSource(voidSack)
                    || (zero ? amount != 0 : amount <= 0 || amount > source.getCount())) {
                return;
            }
            if (!voidSack && (pendingWrite == null || pendingWrite.empty != zero
                    || pendingWrite.gain != (zero ? source.getCount() : amount)
                    || !ItemStack.matches(pendingWrite.after, sack.handler.getStackInSlot(pendingWrite.index)))) {
                return;
            }
            beforeChange = source.copy();
        }

        public void afterSourceChange(ItemStack source, boolean voidSack) {
            ItemStack before = beforeChange;
            beforeChange = null;
            if (before == null || attempt.source != source || attempt.entity.getItem() != source) return;

            ItemStack after = source.copy();
            CellWrite write = pendingWrite;
            clearCell();
            int removed = ItemPickupEvidenceVerifier.sackTransferCount(before, after, voidSack ? 0 : write.gain, voidSack);
            if (removed <= 0) return;

            if (voidSack) {
                sack.disposed = true;
                receipts.add(sack);
            } else {
                SackReceipt first = stores.putIfAbsent(sack.handler, sack);
                if ((first != null && first != sack) || sack.cells.putIfAbsent(write.index, write) != null) {
                    invalid = true;
                    return;
                }
                if (first == null) receipts.add(sack);
            }
            sack.amount += removed;
            remainder = after;
        }

        public void commit(ItemEntity entity, ItemStack source) {
            // The same exact commit seen again changes nothing; only a different entity or source invalidates.
            if (entity == attempt.entity && exactSource(source)) committed = true;
            else invalid = true;
        }

        private void clearCell() {
            cell = null;
            pendingWrite = null;
            beforeChange = null;
        }

        private boolean possessed(SackReceipt receipt) {
            Inventory inventory = attempt.player.getInventory();
            return receipt.slot >= 0 && receipt.slot < inventory.getContainerSize()
                    && receipt.slot != inventory.selected && inventory.getItem(receipt.slot) == receipt.stack
                    && ItemStack.matches(receipt.snapshot, receipt.stack) && receipt.autoInsert.getAsBoolean();
        }

        private boolean exactSource(ItemStack source) {
            return source == attempt.source && attempt.entity.getItem() == source
                    && ItemStack.matches(remainder, source);
        }

        private boolean permitsSource(boolean disposing) {
            if (committed || sack == null || !possessed(sack) || remainder.isEmpty()
                    || !exactSource(attempt.source)) {
                return false;
            }
            ItemStack filterInput = disposing ? voidInput : storeInput;
            return (disposing == (sack.handler == null)) && !filterInput.isEmpty()
                    && ItemStack.isSameItemSameComponents(filterInput, remainder);
        }

        /** Writes the proved receipts; returns how many items they are. */
        private int publishReceipts() {
            int witnessed = receipts.stream().mapToInt(sackReceipt -> sackReceipt.amount).sum();
            ItemStack accepted = ItemPickupEvidenceVerifier.acceptedStack(attempt.original, remainder);
            if (witnessed == 0 || witnessed != accepted.getCount()) {
                rejectSack("the source loss did not match the observed writes");
                return 0;
            }

            int written = 0;
            for (SackReceipt receipt : receipts) {
                if (!possessed(receipt) || !receipt.verifiedCells()) {
                    rejectSack("the Sack or its witnessed cells changed after the write");
                    continue;
                }
                written += receipt.amount;
                ItemPickupEvidenceVerifier.verifySackReceipt(attempt.timestamp, attempt.entity.getUUID(), actor,
                                attempt.level.dimension().location(), attempt.position, accepted, receipt.amount,
                                receipt.disposed)
                        .map(evidence -> ItemPickupEvidenceNormalizer.toAuditRecord(
                                evidence, EventTrailManager.getInstance().canAcceptAuditWrite()))
                        .ifPresent(entry -> EventTrailManager.getInstance().log(entry));
            }
            return written;
        }
    }

    /**
     * The ground stack after dispatch is the proven remainder, or the same item and components with fewer items
     * because a later, independent listener took some. The Sack's own writes were proved at commit; a later
     * decrease can lend them nothing, and any increase, swap or component change stays refused.
     */
    private static boolean unchangedOrLaterDecrease(ItemStack proven, ItemStack current) {
        return ItemStack.matches(proven, current)
                || (!current.isEmpty() && ItemStack.isSameItemSameComponents(proven, current)
                && current.getCount() < proven.getCount());
    }

    private static void rejectSack(String reason) {
        FAILURE_DIAGNOSTICS.acquire().ifPresent(emission ->
                LOGGER.warn("Could not reconcile Sack pickup proof ({}); suppressed {} similar pickup failure(s)", reason,
                        emission.suppressedSinceLastEmission()));
    }

    private static final class SackReceipt {
        private final int slot;
        private final ItemStack stack;
        private final ItemStack snapshot;
        private final BooleanSupplier autoInsert;
        private final Map<Integer, CellWrite> cells = new LinkedHashMap<>();
        private IItemHandler handler;
        private int amount;
        private boolean disposed;

        private SackReceipt(int slot, ItemStack stack, BooleanSupplier autoInsert) {
            this.slot = slot;
            this.stack = stack;
            snapshot = stack.copy();
            this.autoInsert = autoInsert;
        }

        private boolean verifiedCells() {
            if (disposed) return handler == null && cells.isEmpty();
            return handler != null && !cells.isEmpty() && cells.values().stream().allMatch(cell ->
                    ItemStack.matches(cell.after, handler.getStackInSlot(cell.index)));
        }
    }

    private record CellRead(int index, ItemStack stack, ItemStack before) {}
    private record CellWrite(int index, ItemStack after, int gain, boolean empty) {}

    static long exactPossessionCount(Inventory inventory, ItemStack identity) {
        if (inventory == null || identity == null || identity.isEmpty()) return 0L;
        long total = 0L;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, identity)) {
                total = Math.addExact(total, stack.getCount());
            }
        }
        return total;
    }

    private static ActorProvenance resolveAuditActor(ServerPlayer player) {
        try {
            return NeoForgePlayerProvenance.captureTaker(
                            player,
                            ActorProvenance.Causality.DIRECT,
                            null)
                    .orElse(null);
        } catch (RuntimeException | LinkageError failure) {
            logFailure("resolve item-pickup actor", failure);
            return null;
        }
    }

    private static void logFailure(String phase, Throwable failure) {
        FAILURE_DIAGNOSTICS.acquire().ifPresent(emission -> {
            long suppressed = emission.suppressedSinceLastEmission();
            if (suppressed == 0L) {
                LOGGER.error("Could not {} ({})",
                        phase, EventTrailDiagnostics.safeFailureSummary(failure));
            } else {
                LOGGER.error("Could not {} ({}); suppressed {} similar pickup failure(s)",
                        phase, EventTrailDiagnostics.safeFailureSummary(failure), suppressed);
            }
        });
    }

    /** Opaque token valid only around one synchronous Inventory.add invocation. */
    public static final class Boundary {
        private PendingInsertion pending;

        private Boundary(PendingInsertion pending) {
            this.pending = pending;
        }

        private synchronized PendingInsertion claim() {
            PendingInsertion claimed = pending;
            pending = null;
            return claimed;
        }
    }

    private static final class PickarangReturn {
        private final ItemEntity entity;
        private final ServerPlayer player;
        private final ServerLevel level;
        private BooleanSupplier commandCheck;
        private boolean sawMatchingPre;
        private boolean claimed;

        private PickarangReturn(ItemEntity entity, ServerPlayer player, ServerLevel level) {
            this.entity = entity;
            this.player = player;
            this.level = level;
        }

        private boolean stillApplies() {
            return PICKARANG_RETURN.get() == this && commandCheck != null
                    && !player.isRemoved() && !commandCheck.getAsBoolean();
        }
    }

    private record PendingInsertion(
            long timestamp,
            ItemEntity itemEntity,
            Inventory inventory,
            ServerPlayer player,
            ItemStack sourceStack,
            ServerLevel level,
            ActorProvenance actor,
            java.util.UUID itemEntityId,
            net.minecraft.core.BlockPos position,
            ItemStack originalStack,
            long possessionBefore,
            PickarangReturn pickarangReturn,
            boolean commandDelivery) {
        private PendingInsertion {
            position = position.immutable();
            originalStack = originalStack.copy();
        }

        @Override
        public ItemStack originalStack() {
            return originalStack.copy();
        }
    }
}
