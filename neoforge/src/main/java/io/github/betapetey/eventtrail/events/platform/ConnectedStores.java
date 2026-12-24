package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator.Transfer;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The drawers, barrels and chests behind a Storage Drawers or Sophisticated Storage controller. A right click on the
 * controller puts items into them, and the row belongs at each block that received some. No hook in either mod: the
 * controller names its blocks, and each is read before and after the click, only for the kinds of item the player carries.
 * With an upgrade in the hand Sophisticated Storage's puts it into the blocks' upgrade places, which are then read too.
 */
final class ConnectedStores {
    /** With more places than this behind a controller nothing is read, and a put there is a counted gap. */
    static final int MAX_PLACES = 16_384;
    /**
     * With more blocks than this, neither the one that swallowed items nor those that took an upgrade are named: that takes
     * the saved data of every block.
     */
    static final int MAX_ASKED = 256;
    private static final String DRAWERS = "com.jaquadro.minecraft.storagedrawers.block.tile.BlockEntityController";
    private static final String SOPHISTICATED = "net.p3pp3rf1y.sophisticatedcore.controller.ControllerBlockEntityBase";
    private static final String UPGRADE = "net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeItemBase";

    /** What one block received: {@code own} is in its own saved data too, {@code marked} is not. */
    record Put(BlockPos position, BlockEntity holder, List<Transfer> own, List<Transfer> marked) {
    }

    /** {@code upgrades}: how many of the upgrade in the hand sit in the block's upgrade places. */
    private record Store(BlockPos position, BlockEntity holder, long[] held, long upgrades) {
    }

    /** One of each kind the player carried at the click's start. */
    private final List<ItemStack> kinds = new ArrayList<>();
    /** Where in {@link #kinds} an item's kinds are. */
    private final Map<Item, List<Integer>> indexes = new HashMap<>();
    private final List<Store> stores = new ArrayList<>();
    /** Which of {@link #kinds} is the upgrade in the hand; -1 without one. */
    private int upgrade = -1;
    private boolean tooMany;
    private boolean incomplete;
    private boolean leftOver;

    private ConnectedStores(Inventory inventory) {
        for (int slot = 0; slot < DirectStoreActions.PLAYER_SLOTS; slot++) {
            ItemStack carried = inventory.getItem(slot);
            if (carried.isEmpty() || kinds.stream().anyMatch(kind -> ItemStack.isSameItemSameComponents(kind, carried))) {
                continue;
            }
            indexes.computeIfAbsent(carried.getItem(), item -> new ArrayList<>()).add(kinds.size());
            kinds.add(carried.copyWithCount(1));
        }
    }

    static boolean isController(BlockEntity holder) {
        return holder != null && controllerClass(holder) != null;
    }

    /** What the blocks behind {@code controller} hold of what the player carries. */
    static ConnectedStores read(Level level, BlockEntity controller, Inventory inventory, ItemStack hand)
            throws DirectStoreSources.Unreadable {
        var connected = new ConnectedStores(inventory);
        if (connected.kinds.isEmpty()) return connected;
        Set<BlockPos> positions = positions(controller);
        if (extendsNamed(controller.getClass(), SOPHISTICATED) && extendsNamed(hand.getItem().getClass(), UPGRADE)) {
            int kind = connected.kind(InventoryItemIdentity.of(hand));
            if (positions.size() <= MAX_ASKED) connected.upgrade = kind;
        }
        long places = 0;
        for (BlockPos position : positions) {
            // Asking the level for a block in a chunk that is not loaded would load it.
            BlockEntity holder = level.hasChunkAt(position) ? level.getBlockEntity(position) : null;
            IItemHandler handler = holder == null || holder == controller ? null : handler(level, position, holder);
            if (handler == null) {
                connected.incomplete = true;
                continue;
            }
            places += handler.getSlots();
            if (places > MAX_PLACES) {
                connected.stores.clear();
                connected.tooMany = true;
                return connected;
            }
            connected.stores.add(new Store(position, holder, connected.held(handler, new long[connected.kinds.size()]),
                    connected.upgrades(level, holder).count()));
        }
        return connected;
    }

    boolean tooMany() {
        return tooMany;
    }

    /** One of the blocks could not be read: only the controller's own handler may show what went into it. */
    boolean incomplete() {
        return incomplete;
    }

    /**
     * Where the items went that left the player, by what the blocks show now. Null when no block shows that anything went
     * in or out. Empty when one does but the numbers do not fit, as when a barrel makes another item of what came in, and
     * for a put when there were too many places to read.
     * {@code otherJoined}: an item was used and made something, as a rocket does, so what is missing went into no block.
     */
    List<Put> puts(Level level, List<Transfer> moved, boolean otherJoined) {
        boolean allPut = !moved.isEmpty()
                && moved.stream().allMatch(transfer -> transfer.direction() == TransactionDirection.DEPOSIT);
        if (tooMany) return allPut ? List.of() : null;
        List<long[]> now = new ArrayList<>(stores.size());
        List<long[]> shown = new ArrayList<>(stores.size());
        var saved = new DirectStoreSources.Saved[stores.size()];
        List<DirectStoreSources.Upgrades> upgradesNow = new ArrayList<>(stores.size());
        boolean changed = false;
        for (Store store : stores) {
            IItemHandler handler = level.hasChunkAt(store.position()) && !store.holder().isRemoved()
                    && level.getBlockEntity(store.position()) == store.holder()
                    ? handler(level, store.position(), store.holder()) : null;
            if (handler == null) return allPut ? List.of() : null;
            shown.add(new long[kinds.size()]);
            long[] held = held(handler, shown.getLast());
            var upgrades = upgrades(level, store.holder());
            changed |= !Arrays.equals(store.held(), held) || store.upgrades() != upgrades.count();
            now.add(held);
            upgradesNow.add(upgrades);
        }
        boolean[] putIn = new boolean[kinds.size()];
        for (Transfer transfer : moved) {
            int kind = kind(transfer.item());
            if (kind >= 0) putIn[kind] = true;
        }
        Put[] puts = new Put[stores.size()];
        boolean fits = allPut;
        for (Transfer transfer : moved) {
            int kind = kind(transfer.item());
            if (!fits || kind < 0) {
                fits = false;
                break;
            }
            long rest = transfer.quantity();
            for (int i = 0; i < puts.length; i++) {
                long gained = now.get(i)[kind] - stores.get(i).held()[kind];
                long upgraded = kind == upgrade ? upgradesNow.get(i).count() - stores.get(i).upgrades() : 0;
                if (gained < 0 || upgraded < 0) fits = false;
                rest -= gained + upgraded;
            }
            int swallowed = -1;
            if (rest > 0 && !otherJoined) {
                // A void upgrade takes what has no room and shows nothing: it is the one block that holds the kind and has
                // one, and nothing else behind the controller can have taken the items either.
                for (int i = 0; i < puts.length; i++) {
                    if (now.get(i)[kind] == 0 || !saved(level, saved, i).swallows()) continue;
                    if (swallowed >= 0 || incomplete) fits = false;
                    swallowed = i;
                    changed = true;
                }
                if (swallowed >= 0 && fits && anotherTookPart(level, saved, now, upgradesNow, putIn, swallowed)) {
                    fits = false;
                }
            }
            if (rest < 0 || rest > 0 && swallowed < 0) fits = false;
            if (fits && noCertainPlace(level, saved, now, shown, kind)) fits = false;
            for (int i = 0; i < puts.length && fits; i++) {
                Store store = stores.get(i);
                long gained = now.get(i)[kind] - store.held()[kind];
                long upgraded = kind == upgrade ? upgradesNow.get(i).count() - store.upgrades() : 0;
                long count = gained + upgraded + (i == swallowed ? rest : 0);
                if (count == 0) continue;
                if (puts[i] == null) puts[i] = new Put(store.position(), store.holder(), new ArrayList<>(), new ArrayList<>());
                // Not so for a block that shares its items with others, or shows one number of items in several forms.
                boolean own = i != swallowed && (upgraded == 0 || !upgradesNow.get(i).shared())
                        && (gained == 0
                        || saved(level, saved, i).holds(kinds.get(kind).getItem(), shown.get(i)[kind]));
                (own ? puts[i].own() : puts[i].marked()).add(
                        new Transfer(TransactionDirection.DEPOSIT, transfer.item(), count));
            }
        }
        if (!fits) return changed ? List.of() : null;
        return Arrays.stream(puts).filter(put -> put != null).toList();
    }

    /**
     * The same for a click that a listener cancelled, or in which one moved items before the controller's own use: a script
     * that charges a fee does. Here a put is only what the blocks show, kind by kind: what arrived where, and never more
     * than left the player after that use began ({@code atUse}). A barrel may turn nuggets into the very ingot that was the
     * fee. When the use never began ({@code atUse} is null), what arrived counts only if nothing of another kind moved, or as
     * an upgrade in its own place. A script may have taken one item as a fee then and put another in, so that is a put "store
     * not verified". So is the upgrade of Sophisticated Storage's own sneak-click, which the mod cancels: nothing here sees
     * that it was the mod. A kind of which a part is missing counts nowhere, and none
     * does when a block that may turn items into others changed. For anything beyond that, see {@link #leftOver}. Null when no
     * block shows a thing and none can have taken items without a trace.
     */
    List<Put> arrived(Level level, List<Transfer> moved, Map<InventoryItemIdentity, Long> before,
                      Map<InventoryItemIdentity, Long> atUse, boolean otherJoined) {
        boolean allPut = !moved.isEmpty()
                && moved.stream().allMatch(transfer -> transfer.direction() == TransactionDirection.DEPOSIT);
        if (tooMany) return allPut ? List.of() : null;
        var saved = new DirectStoreSources.Saved[stores.size()];
        List<long[]> now = new ArrayList<>(stores.size());
        List<long[]> shown = new ArrayList<>(stores.size());
        List<DirectStoreSources.Upgrades> upgradesNow = new ArrayList<>(stores.size());
        boolean trace = false;
        boolean converted = false;
        for (Store store : stores) {
            IItemHandler handler = level.hasChunkAt(store.position()) && !store.holder().isRemoved()
                    && level.getBlockEntity(store.position()) == store.holder()
                    ? handler(level, store.position(), store.holder()) : null;
            shown.add(new long[kinds.size()]);
            // A block that cannot be read any more shows no arrival.
            now.add(handler == null ? store.held() : held(handler, shown.getLast()));
            upgradesNow.add(handler == null ? new DirectStoreSources.Upgrades(store.upgrades(), false)
                    : upgrades(level, store.holder()));
            boolean itemsChanged = !Arrays.equals(store.held(), now.getLast());
            trace |= handler == null || itemsChanged || store.upgrades() != upgradesNow.getLast().count();
            // It may have made any of the kinds itself, while another block swallowed what the player put in. An upgrade that
            // went into its own place makes no item: Sophisticated Storage cancels its own sneak-click with one.
            converted |= itemsChanged && saved(level, saved, now.size() - 1).converts();
        }
        Put[] puts = new Put[stores.size()];
        boolean onlyPuts = true;
        for (Transfer transfer : moved) {
            onlyPuts &= left(transfer, fee(transfer, before, atUse)) >= 0 || atUse == null;
        }
        // As many put in as a script had given: in the end the player has what they had, and nothing seems to have moved.
        leftOver = atUse != null && atUse.entrySet().stream().anyMatch(
                held -> held.getValue() > before.getOrDefault(held.getKey(), 0L)
                        && moved.stream().noneMatch(transfer -> transfer.item().equals(held.getKey())));
        for (Transfer transfer : moved) {
            int kind = kind(transfer.item());
            long fee = fee(transfer, before, atUse);
            long rest = left(transfer, fee);
            boolean clear = kind >= 0 && onlyPuts;
            for (int i = 0; i < puts.length && clear; i++) {
                long gained = now.get(i)[kind] - stores.get(i).held()[kind];
                long upgraded = kind == upgrade ? upgradesNow.get(i).count() - stores.get(i).upgrades() : 0;
                clear = gained >= 0 && upgraded >= 0 && (gained == 0 || atUse != null || moved.size() == 1);
                rest -= gained + upgraded;
            }
            // More arrived than left the player, or a block lost some: nothing says whose they are.
            clear &= rest >= 0;
            boolean unsure = clear && noCertainPlace(level, saved, now, shown, kind);
            leftOver |= !clear || unsure || converted || rest > 0 || fee != 0;
            for (int i = 0; i < puts.length && clear; i++) {
                Store store = stores.get(i);
                trace |= rest + fee > 0 && !otherJoined && now.get(i)[kind] != 0 && saved(level, saved, i).swallows();
                long gained = now.get(i)[kind] - store.held()[kind];
                long upgraded = kind == upgrade ? upgradesNow.get(i).count() - store.upgrades() : 0;
                if (unsure || rest > 0 || converted || gained + upgraded == 0) continue;
                if (puts[i] == null) puts[i] = new Put(store.position(), store.holder(), new ArrayList<>(), new ArrayList<>());
                boolean own = atUse != null && (upgraded == 0 || !upgradesNow.get(i).shared()) && (gained == 0
                        || saved(level, saved, i).holds(kinds.get(kind).getItem(), shown.get(i)[kind]));
                (own ? puts[i].own() : puts[i].marked()).add(
                        new Transfer(TransactionDirection.DEPOSIT, transfer.item(), gained + upgraded));
            }
        }
        return trace ? Arrays.stream(puts).filter(put -> put != null).toList() : null;
    }

    /** What a script took before the controller's own use began; less than nothing if it gave some. */
    private static long fee(Transfer transfer, Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> atUse) {
        return atUse == null ? 0 : before.getOrDefault(transfer.item(), 0L) - atUse.getOrDefault(transfer.item(), 0L);
    }

    /** What left the player after that; less than nothing if some reached the player. */
    private static long left(Transfer transfer, long fee) {
        return (transfer.direction() == TransactionDirection.DEPOSIT ? transfer.quantity() : -transfer.quantity()) - fee;
    }

    /** Whether {@link #arrived} found items that left or reached the player and that no block accounts for. */
    boolean leftOver() {
        return leftOver;
    }

    /**
     * Whether nothing says where what the player put in of {@code kind} went. A block shows more of it that its own saved data
     * does not hold in that number, as Compacting Drawers show nine nuggets as an ingot too, and another block that holds the
     * kind may have swallowed the player's.
     */
    private boolean noCertainPlace(Level level, DirectStoreSources.Saved[] saved, List<long[]> now, List<long[]> shown,
                                   int kind) {
        for (int i = 0; i < stores.size(); i++) {
            if (now.get(i)[kind] <= stores.get(i).held()[kind]
                    || saved(level, saved, i).holds(kinds.get(kind).getItem(), shown.get(i)[kind])) continue;
            if (incomplete) return true;
            for (int other = 0; other < stores.size(); other++) {
                if (other != i && now.get(other)[kind] != 0 && saved(level, saved, other).swallows()) return true;
            }
        }
        return false;
    }

    /**
     * Whether another block may have taken the missing items: it changed in a way that what the player put in does not
     * explain, or it could have made something else of them without a trace. {@code putIn}: the kinds that left the player.
     */
    private boolean anotherTookPart(Level level, DirectStoreSources.Saved[] saved, List<long[]> now,
                                    List<DirectStoreSources.Upgrades> upgradesNow, boolean[] putIn, int swallowed) {
        if (stores.size() > MAX_ASKED) return true;
        for (int i = 0; i < stores.size(); i++) {
            if (i == swallowed) continue;
            if (stores.get(i).upgrades() != upgradesNow.get(i).count()) return true;
            if (!explained(stores.get(i).held(), now.get(i), putIn) || saved(level, saved, i).converts()) return true;
        }
        return false;
    }

    /**
     * Whether nothing changed in a block but its number of kinds that left the player. A block that lost some of those, or
     * all blocks together gaining more than left, never gets here as a fit: {@link #puts} counts both.
     */
    private boolean explained(long[] before, long[] after, boolean[] putIn) {
        for (int kind = 0; kind < kinds.size(); kind++) {
            if (after[kind] != before[kind] && !putIn[kind]) return false;
        }
        return after[kinds.size() + 1] == before[kinds.size() + 1];
    }

    /** With an upgrade in the hand: where the blocks behind the controller are. One that ticks changes their state. */
    List<BlockPos> upgradable() {
        return upgrade < 0 ? List.of() : stores.stream().map(Store::position).toList();
    }

    private DirectStoreSources.Upgrades upgrades(Level level, BlockEntity holder) {
        return upgrade < 0 ? DirectStoreSources.Upgrades.NONE
                : DirectStoreSources.upgrades(level, holder, kinds.get(upgrade).getItem());
    }

    /** Each block's saved data is read at most once a click, however many kinds it received. */
    private DirectStoreSources.Saved saved(Level level, DirectStoreSources.Saved[] saved, int store) {
        if (saved[store] == null) saved[store] = DirectStoreSources.saved(level, stores.get(store).holder());
        return saved[store];
    }

    private int kind(InventoryItemIdentity item) {
        for (int kind = 0; kind < kinds.size(); kind++) {
            if (InventoryItemIdentity.of(kinds.get(kind)).equals(item)) return kind;
        }
        return -1;
    }

    /**
     * How many of each kind the block holds, then a number for all that is in it, each place with its item and count, which
     * is another one when anything there changed, and last such a number for what is none of the kinds. {@code shown} gets
     * how many of that item it shows under any name.
     */
    private long[] held(IItemHandler handler, long[] shown) {
        int all = kinds.size();
        int others = all + 1;
        long[] held = new long[all + 2];
        for (int slot = 0; slot < handler.getSlots(); slot++) {
            ItemStack stack = handler.getStackInSlot(slot);
            long here = stack.isEmpty() ? 0 : stack.getItem().hashCode() * 31L + stack.getCount();
            held[all] = held[all] * 1_000_003 + here;
            if (!stack.isEmpty()) {
                for (int kind : indexes.getOrDefault(stack.getItem(), List.of())) {
                    shown[kind] += stack.getCount();
                    if (ItemStack.isSameItemSameComponents(kinds.get(kind), stack)) {
                        held[kind] += stack.getCount();
                        here = 0;
                    }
                }
            }
            held[others] = held[others] * 1_000_003 + here;
        }
        return held;
    }

    /** Null also where loot is still to roll: reading would roll it. */
    private static IItemHandler handler(Level level, BlockPos position, BlockEntity holder) {
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, position, holder.getBlockState(),
                holder, null);
        return handler == null || DirectStoreSources.lootBehind(handler) ? null : handler;
    }

    private static boolean extendsNamed(Class<?> type, String name) {
        for (Class<?> at = type; at != null; at = at.getSuperclass()) if (at.getName().equals(name)) return true;
        return false;
    }

    private static Class<?> controllerClass(BlockEntity holder) {
        for (Class<?> type = holder.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals(DRAWERS) || type.getName().equals(SOPHISTICATED)) return type;
        }
        return null;
    }

    /** The places of the blocks the controller itself uses; a drawer has an entry for each of its fronts. */
    private static Set<BlockPos> positions(BlockEntity controller) throws DirectStoreSources.Unreadable {
        Class<?> type = controllerClass(controller);
        Set<BlockPos> positions = new LinkedHashSet<>();
        try {
            if (type.getName().equals(SOPHISTICATED)) {
                for (Object position : (List<?>) type.getMethod("getStoragePositions").invoke(controller)) {
                    positions.add(((BlockPos) position).immutable());
                }
            } else {
                Field fronts = type.getDeclaredField("drawerSlotList");
                fronts.setAccessible(true);
                for (Object front : (List<?>) fronts.get(controller)) {
                    if (front.getClass().getField("coord").get(front) instanceof BlockPos position) {
                        positions.add(position.immutable());
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException otherVersion) {
            throw new DirectStoreSources.Unreadable("controller");
        }
        return positions;
    }
}
