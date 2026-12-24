package io.github.betapetey.eventtrail.inventory.adapters.sophisticated;

import com.mojang.serialization.DynamicOps;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.BalancedTransferWriter;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreClaims;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.DirectPhysicalHandlerResolver;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.items.IItemHandler;
import net.p3pp3rf1y.sophisticatedcore.init.ModCoreDataComponents;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * A backpack's Deposit and Restock upgrades moving items between the backpack and a block with no screen open: the
 * interaction key, or a crouch-use with the backpack in hand. Both routes call one helper, which names the player and
 * the block; each upgrade then makes one transfer call, and what that call moved is read at both ends.
 *
 * <p>A row is written only for items that left one end in exactly the number that arrived at the other: a take at the
 * source and a put at the destination. A block whose items live elsewhere (a link, an interface, a placed backpack)
 * writes no row and counts a gap.</p>
 */
public final class BackpackUpgradeTransferActions {
    private static final ThreadLocal<Action> CURRENT = new ThreadLocal<>();
    private static final SophisticatedBackpacksMenuAdapter ADAPTER = new SophisticatedBackpacksMenuAdapter();
    private static final String SITE = "adapter:BackpackUpgradeTransferActions";
    private static final String STORAGE_BLOCK = "net.p3pp3rf1y.sophisticatedstorage.block.StorageBlockEntity";
    /** A storage controller, and an input or output block at one: they hand items on to the barrels and chests there. */
    private static final Set<String> NETWORK_BLOCKS = Set.of(
            "net.p3pp3rf1y.sophisticatedcore.controller.ControllerBlockEntityBase",
            "net.p3pp3rf1y.sophisticatedstorage.block.StorageIOBlockEntity");

    /** The proof of a vanilla chest, barrel or shulker box by its own handler. */
    interface Chests {
        Optional<DirectPhysicalHandlerResolver.Binding> resolve(ServerLevel level, BlockHitResult hit, Direction face,
                                                                IItemHandler handler);
    }

    // Package-private for the test, whose double chest needs the compound's halves read without the game's mixin.
    static Chests chests = DirectPhysicalHandlerResolver::resolve;

    /** One press or use by one player on one block; it lasts only while the helper runs. */
    private static final class Action {
        final ServerPlayer player;
        final ServerLevel level;
        final BlockPos pos;
        /** The other half of a chest pair at {@code pos}, or null. */
        final BlockPos other;
        final ItemStack backpack;
        final long when = System.currentTimeMillis();
        final long commandMark = CommandEntryCount.count();
        final boolean commandAtStart = CommandPresence.inCommand();
        long sequence;
        long id;

        Action(ServerPlayer player, ServerLevel level, BlockPos pos, ItemStack backpack) {
            this.player = player;
            this.level = level;
            this.pos = pos;
            this.other = otherHalf(level, pos);
            this.backpack = backpack;
        }
    }

    /** One transfer's readings, taken before the mod's call. */
    private static final class Reading {
        Map<InventoryItemIdentity, Long> source;
        Map<InventoryItemIdentity, Long> destination;
        BlockEntity block;
        Map<InventoryItemIdentity, Long> saved;
        DirectPhysicalHandlerResolver.Binding chest;
    }

    private BackpackUpgradeTransferActions() {
    }

    /** Around the one helper both routes call. {@code original} runs exactly once, whatever happens here. */
    public static boolean interaction(BlockPos pos, Level level, ItemStack backpack, Player actor,
                                      BooleanSupplier original) {
        Action previous = CURRENT.get();
        Action action = null;
        try {
            // A Sophisticated build EventTrail cannot place records nothing here either (and switches its key off).
            if (pos != null && backpack != null && actor instanceof ServerPlayer player && live(player)
                    && level == player.serverLevel() && player.serverLevel().hasChunkAt(pos)
                    && SophisticatedBackpacksMenuAdapter.recordingPath().records()) {
                action = new Action(player, player.serverLevel(), pos.immutable(), backpack);
            }
        } catch (RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.SOPHISTICATED_BACKPACKS, SITE + ".interaction", failure);
        }
        // A call with no bound player leaves no binding, even inside another player's: its moves are nobody's rows.
        CURRENT.set(action);
        try {
            return original.getAsBoolean();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    /**
     * Around one upgrade's single transfer call. {@code deposit} true: {@code inventory} is the source and
     * {@code block} receives; false: the other way round. {@code original} runs exactly once.
     */
    public static void transfer(boolean deposit, IItemHandler inventory, IItemHandler block, Runnable original) {
        Action action = CURRENT.get();
        if (action == null || inventory == null || block == null) {
            original.run();
            return;
        }
        try (DirectStoreClaims.Claim clicked = DirectStoreClaims.claim(action.level, action.pos);
             DirectStoreClaims.Claim paired = DirectStoreClaims.claim(action.level, action.other)) {
            Reading before = null;
            try {
                before = before(action, deposit, inventory, block);
            } catch (RuntimeException | LinkageError failure) {
                AdapterFailSafe.report(AdapterKey.SOPHISTICATED_BACKPACKS, SITE + ".before", failure);
            }
            original.run();
            if (before == null) return;
            try {
                after(action, deposit, inventory, block, before);
            } catch (RuntimeException | LinkageError failure) {
                AdapterFailSafe.report(AdapterKey.SOPHISTICATED_BACKPACKS, SITE + ".after", failure);
            }
        }
    }

    private static Reading before(Action action, boolean deposit, IItemHandler inventory, IItemHandler block) {
        if (!EventTrailManager.getInstance().admitCapture()) return null;
        BlockEntity entity = action.level.getBlockEntity(action.pos);
        if (entity == null) {
            gap("the block holds no block entity");
            return null;
        }
        // Reading an unrolled loot chest would roll it with no player, so it is left to the mod alone.
        if (unrolled(entity) || action.other != null && unrolled(action.level.getBlockEntity(action.other))) {
            gap("the block's loot is not rolled yet");
            return null;
        }
        Reading reading = new Reading();
        reading.block = entity;
        reading.chest = chests.resolve(action.level, hit(action.pos), null, block).orElse(null);
        if (reading.chest == null) reading.saved = saved(action, entity);
        reading.source = BalancedTransferWriter.totals(deposit ? inventory : block);
        reading.destination = BalancedTransferWriter.totals(deposit ? block : inventory);
        return reading;
    }

    private static void after(Action action, boolean deposit, IItemHandler inventory, IItemHandler block,
                              Reading before) {
        Map<InventoryItemIdentity, Long> source = BalancedTransferWriter.totals(deposit ? inventory : block);
        Map<InventoryItemIdentity, Long> destination = BalancedTransferWriter.totals(deposit ? block : inventory);
        BalancedTransferWriter.Moves moves = BalancedTransferWriter.between(
                List.of(before.source, before.destination), List.of(source, destination));
        if (moves.nothing()) return;
        if (action.commandAtStart || CommandPresence.inCommand() || CommandEntryCount.count() != action.commandMark) {
            gap("a command ran during the move");
            return;
        }
        // Only the direction this upgrade moves: something going back the other way is not its move.
        boolean unbalanced = moves.unbalanced() | moves.moved().values().removeIf(change -> change[0] > 0);
        if (unbalanced) gap("what left one end is not what arrived at the other");
        if (moves.moved().isEmpty()) return;
        ContainerTarget at = blockTarget(action, before,
                deposit ? change(before.destination, destination) : change(before.source, source));
        ContainerTarget backpack = backpackTarget(action);
        if (at == null || backpack == null || !live(action.player)) {
            gap(at == null ? "the block does not hold these items itself" : "the backpack or the player is unproved");
            return;
        }
        if (action.id == 0) action.id = BalancedTransferWriter.newAction();
        BalancedTransferWriter.write(action.player, action.when, action.id, ++action.sequence, moves,
                deposit ? List.of(backpack, at) : List.of(at, backpack), ADAPTER.adapterId());
    }

    /**
     * The block the player acted on. A vanilla chest, barrel or shulker box is proved by its own handler (a double
     * chest names both halves and stands at the clicked one). Any other block must save the items itself: what it saves
     * changed by exactly what its store gained or lost. A link, an interface, a placed backpack or one part of a shared
     * store saves none of them or not all. A Sophisticated Storage block that shows items it does not hold is never named,
     * whatever it saves.
     */
    private static ContainerTarget blockTarget(Action action, Reading before, Map<InventoryItemIdentity, Long> changed) {
        if (before.chest != null) return before.chest.committedTarget().orElse(null);
        BlockEntity entity = action.level.getBlockEntity(action.pos);
        if (entity == null || entity != before.block || entity.isRemoved()) return null;
        if (showsOtherItems(action, entity)) return null;
        if (!change(before.saved, saved(action, entity)).equals(changed)) return null;
        String dimension = action.level.dimension().location().toString();
        BlockPos pos = action.pos;
        ContainerTarget at = ContainerTarget.block(dimension, pos,
                DisplayNameResolver.blockDisplayName(action.level.getBlockState(pos).getBlock()),
                BackingContextKind.WORLD_BLOCK,
                dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
        return PhysicalContainerLocationBinding.capture(action.level, at, List.of(entity), () -> !entity.isRemoved())
                .flatMap(PhysicalContainerLocationBinding::currentTarget).orElse(null);
    }

    /** Whether a block shows items that it does not hold: those of a Linked Storage group or of a controller's network. */
    private enum Link {
        /** Not a block of Sophisticated Storage, or of a version from before such groups (1.6). */
        UNKNOWN_HERE,
        NO,
        /** Also when the block can't be asked. */
        YES
    }

    /** A joined chest keeps the link at its main half, so both halves must say no. */
    private static boolean showsOtherItems(Action action, BlockEntity entity) {
        Link link = link(entity);
        if (link != Link.NO || !joined(action.level.getBlockState(action.pos))) return link == Link.YES;
        return link(action.other == null ? null : action.level.getBlockEntity(action.other)) != Link.NO;
    }

    /** A barrel linked to a storage controller is not meant: it holds its own items. */
    private static Link link(BlockEntity entity) {
        Class<?> type = entity == null ? null : entity.getClass();
        while (type != null && !type.getName().equals(STORAGE_BLOCK)) {
            if (NETWORK_BLOCKS.contains(type.getName())) return Link.YES;
            type = type.getSuperclass();
        }
        if (type == null) return Link.UNKNOWN_HERE;
        try {
            if (Arrays.stream(type.getMethods()).anyMatch(method -> method.getName().equals("isLinkedStorage"))) {
                return (boolean) type.getMethod("isLinkedStorage").invoke(entity) ? Link.YES : Link.NO;
            }
            // Storage before 1.6 has no link groups: its wrapper has no place for one either.
            Class<?> wrapper = Class.forName(SophisticatedStorageMarkers.STORAGE_WRAPPER, false, type.getClassLoader());
            return Arrays.stream(wrapper.getDeclaredFields()).anyMatch(kept -> kept.getName().equals("linkedStorage"))
                    ? Link.YES : Link.UNKNOWN_HERE;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return Link.YES;
        }
    }

    /** The same form as a held or worn backpack's screen rows: the player's position and the backpack's contents. */
    private static ContainerTarget backpackTarget(Action action) {
        UUID uuid = action.backpack.get(ModCoreDataComponents.STORAGE_UUID);
        if (uuid == null) return null;
        BlockPos access = action.player.blockPosition();
        return new ContainerTarget(action.level.dimension().location().toString(), access.getX(), access.getY(),
                access.getZ(), DisplayNameResolver.itemContainerLabel(action.backpack), AccessKind.PORTABLE_MENU,
                BackingContextKind.ITEM_BOUND, "sophisticatedbackpacks:contents:" + uuid);
    }

    /** Every item whose count is another one now, with the difference. */
    private static Map<InventoryItemIdentity, Long> change(Map<InventoryItemIdentity, Long> before,
                                                           Map<InventoryItemIdentity, Long> after) {
        Map<InventoryItemIdentity, Long> change = new HashMap<>(after);
        before.forEach((item, count) -> change.merge(item, -count, Long::sum));
        change.values().removeIf(count -> count == 0);
        return change;
    }

    /** The items in the saved data of the block, and of the other half for a chest-shaped pair. */
    private static Map<InventoryItemIdentity, Long> saved(Action action, BlockEntity entity) {
        Map<InventoryItemIdentity, Long> items = new HashMap<>();
        addSaved(action, entity, items);
        BlockEntity partner = action.other == null ? null : action.level.getBlockEntity(action.other);
        if (partner != null) addSaved(action, partner, items);
        return items;
    }

    private static void addSaved(Action action, BlockEntity entity, Map<InventoryItemIdentity, Long> items) {
        var registries = action.level.registryAccess();
        CompoundTag data = entity.saveWithoutMetadata(registries).copy();
        // Sophisticated's picture of what the block shows names items too, also on a block that holds none of them.
        if (data.get("storageWrapper") instanceof CompoundTag wrapper) wrapper.remove("renderInfo");
        addItems(data, registries.createSerializationContext(NbtOps.INSTANCE), items);
    }

    /**
     * Every stack in the game's own form, wherever a mod keeps it, and Storage Drawers' form: an item with its number
     * beside it. What an item holds inside is not looked at.
     */
    private static void addItems(Tag data, DynamicOps<Tag> registries, Map<InventoryItemIdentity, Long> items) {
        if (data instanceof ListTag list) {
            for (Tag entry : list) addItems(entry, registries, items);
        } else if (data instanceof CompoundTag entry) {
            boolean plain = entry.contains("id", Tag.TAG_STRING);
            CompoundTag item = plain ? entry : entry.getCompound("Item");
            String number = plain ? "count" : "Count";
            if (item.contains("id", Tag.TAG_STRING) && entry.contains(number, Tag.TAG_ANY_NUMERIC)) {
                // A store can hold more in one cell than the game's own reading of a stack allows.
                CompoundTag one = item.copy();
                one.putInt("count", 1);
                Optional<ItemStack> stack = ItemStack.CODEC.parse(registries, one).result();
                if (stack.isPresent()) {
                    items.merge(InventoryItemIdentity.of(stack.orElseThrow()), entry.getLong(number), Long::sum);
                    return;
                }
            }
            for (String key : entry.getAllKeys()) addItems(entry.get(key), registries, items);
        }
    }

    /** Any block paired the way chests are (vanilla's two properties, which modded chests reuse). */
    private static BlockPos otherHalf(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!joined(state)) return null;
        BlockPos other = pos.relative(ChestBlock.getConnectedDirection(state));
        return level.hasChunkAt(other) ? other : null;
    }

    private static boolean joined(BlockState state) {
        return state.hasProperty(BlockStateProperties.CHEST_TYPE)
                && state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                && state.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.SINGLE;
    }

    private static boolean unrolled(BlockEntity entity) {
        return entity instanceof RandomizableContainer container && container.getLootTable() != null;
    }

    private static BlockHitResult hit(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }

    private static boolean live(ServerPlayer player) {
        return player.server != null && player.server.isSameThread() && !player.isRemoved() && !player.isSpectator()
                && NeoForgePlayerProvenance.isAdmittedPlayer(player)
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static void gap(String detail) {
        UniversalContainerTracker.reportUnattributableAction(ADAPTER, "backpack Deposit or Restock: " + detail);
    }
}
