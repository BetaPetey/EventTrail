package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.SidedInvWrapper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GF-DIRECTSTORE (ML-4): the item stores of a clicked block entity, read at the click's start and again at its end.
 *
 * <p>Sources, from the block entity's own class chain below the stop class ({@code BlockEntity} in production),
 * final or not; static fields are never read:</p>
 * <ul>
 *     <li>plain item fields: an {@link ItemStack}, an {@code ItemStack[]}, a {@link List} whose declared element type
 *     is {@link ItemStack} (a {@code NonNullList<ItemStack>}). These are proven stores of the block entity.</li>
 *     <li>owned leaf handlers: an {@link ItemStackHandler} or {@link SimpleContainer} subclass that declares none of the
 *     read methods below the base, whose own fields hold only plain values or the block entity itself, at least one of
 *     them the block entity (an anonymous {@code new ItemStackHandler(n) {...}} of the block entity).
 *     Stateless lambdas count as plain values for {@code ItemStackHandler} subclasses. Also proven is a
 *     {@code SimpleContainer} whose every listener is the block entity. A strict stand-in for GF-OWNEDBACKING's leaf
 *     proof, which has not landed: an exact plain class, or one shared with anything else, is not proven.</li>
 *     <li>Cooking for Blockheads' verified Balm backing, with the Oven's five exact views read once as
 *     the full owned store.</li>
 *     <li>Cyclic 1.14.2's verified Ender Shelf handler: its exact owner, bound inventory, four fields and five slots.</li>
 *     <li>Brandon's Core's verified {@code TileItemStackHandler}, bound to the owner by its own final field.</li>
 *     <li>unproven views: the block entity itself when it is a {@link Container}, and every other
 *     {@link IItemHandler} or {@link Container} field. They are read only to see whether they changed.</li>
 * </ul>
 *
 * <p>An {@code Item} field (an item type, not a stack) is never a store and is not read. A candidate field that cannot
 * be made accessible refuses the whole class (fail closed). Each field is read again at each snapshot, so a reassigned
 * field is seen. Bounds: {@link #MAX_FIELDS} candidates, {@link #MAX_SLOTS} slots per source.</p>
 *
 * <p>Two sources are one store when their stack references are element-wise identical, with the same size above
 * zero, at both snapshots (a {@code Container} block entity's {@code getItem} reading its own list). Exactly one
 * changed store is selected, and it must contain a proven source.</p>
 */
final class DirectStoreSources {
    static final int MAX_FIELDS = 32;
    static final int MAX_SLOTS = 1024;

    enum Shape { SINGLE, ARRAY, LIST, HANDLER, CONTAINER }

    record Candidate(Field field, Shape shape) {
    }

    /** One class's candidate fields; {@code refused} when one cannot be read or the bound is passed. */
    record Layout(List<Candidate> candidates, boolean refused) {
        static final Layout REFUSED = new Layout(List.of(), true);
    }

    /** One source read once: the live stack references, their copies, and whether it is a proven store. */
    record Reading(List<ItemStack> refs, List<ItemStack> copies, boolean proven, List<Object> ownership) {
        Reading(List<ItemStack> refs, List<ItemStack> copies, boolean proven) {
            this(refs, copies, proven, List.of());
        }
    }

    /** What the selection found. */
    enum Outcome {
        /** No store changed. */
        NONE,
        /** Exactly one changed store, proven. */
        ONE,
        /** Two or more distinct stores changed. */
        MANY,
        /** The one changed store has no proven source. */
        UNPROVEN
    }

    record Selection(Outcome outcome, int index) {
    }

    /** Source sizes or contents could not be read: the action is refused. */
    static final class Unreadable extends Exception {
        Unreadable(String message) {
            super(message, null, false, false);
        }
    }

    private static final Map<Class<?>, Layout> LAYOUTS = new ConcurrentHashMap<>();
    private static final int MAX_CACHED = 4096;

    private static final Set<String> HANDLER_READS = Set.of("getStackInSlot", "getSlots", "setStackInSlot");
    private static final Set<String> CONTAINER_READS = Set.of("getItem", "getContainerSize", "setItem", "getItems");

    private static final String BRANDONS_STORE = "com.brandon3055.brandonscore.inventory.TileItemStackHandler";
    private static final String KITCHEN_ENTITY = "net.blay09.mods.cookingforblockheads.block.entity.";
    private static final String NEST_BLOCK = "net.blay09.mods.farmingforblockheads.block.ChickenNestBlock";
    private static final String NEST_HOLDER = "net.blay09.mods.farmingforblockheads.block.entity.ChickenNestBlockEntity";
    private static final String TROUGH_BLOCK = "net.blay09.mods.farmingforblockheads.block.FeedingTroughBlock";
    private static final String TROUGH_HOLDER =
            "net.blay09.mods.farmingforblockheads.block.entity.FeedingTroughBlockEntity";
    private static final String BALM_CONTAINER = "net.blay09.mods.balm.api.container.";
    private static final String CYCLIC_BLOCK = "com.lothrazar.cyclic.block.";
    private static final String CYCLIC_SHELF = CYCLIC_BLOCK + "endershelf.";
    private static final List<OvenView> OVEN_VIEWS = List.of(
            new OvenView("inputContainer", 0, 3),
            new OvenView("fuelContainer", 3, 4),
            new OvenView("outputContainer", 4, 7),
            new OvenView("processingContainer", 7, 16),
            new OvenView("toolsContainer", 16, 20));

    private record OvenView(String name, int min, int max) {
    }

    private record BalmStore(Field field, Container backing, List<Field> aliases, List<Object> identity) {
    }

    private static final String FRAME_BLOCK = "fuzs.fastitemframes.world.level.block.ItemFrameBlock";
    private static final String FRAME_HOLDER = "fuzs.fastitemframes.world.level.block.entity.ItemFrameBlockEntity";
    private static final ResourceLocation FRAME = ResourceLocation.parse("fastitemframes:item_frame");
    private static final ResourceLocation GLOW_FRAME = ResourceLocation.parse("fastitemframes:glow_item_frame");

    static boolean fastItemFramesHolder(Block block, BlockEntity holder) {
        if (holder == null || !holder.getClass().getName().equals(FRAME_HOLDER)
                || !block.getClass().getName().equals(FRAME_BLOCK)) return false;
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(block);
        return FRAME.equals(id) || GLOW_FRAME.equals(id);
    }

    /** Read the live field without calling the mod's lazy representation initializer. */
    static ItemFrame fastItemFramesReceiver(Block block, BlockEntity holder) throws Unreadable {
        if (!fastItemFramesHolder(block, holder)) return null;
        try {
            Field field = holder.getClass().getDeclaredField("itemFrame");
            if (field.getType() != ItemFrame.class || !Modifier.isPrivate(field.getModifiers())
                    || Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) return null;
            Object value = field.get(holder);
            Class<?> variant = GLOW_FRAME.equals(BuiltInRegistries.BLOCK.getKey(block))
                    ? GlowItemFrame.class : ItemFrame.class;
            return value != null && value.getClass() == variant ? (ItemFrame) value : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError denied) {
            throw new Unreadable("frame representation");
        }
    }

    private record EnderShelfStore(Field field, ItemStackHandler handler, List<Object> identity) {
    }

    enum MysticalPedestal {
        INFUSION("InfusionPedestal", "infusion_pedestal"),
        AWAKENING("AwakeningPedestal", "awakening_pedestal");

        private static final String MOD = "com.blakebr0.mysticalagriculture.";
        private final String blockClass;
        private final String tileClass;
        private final ResourceLocation blockId;

        MysticalPedestal(String classStem, String blockPath) {
            this.blockClass = MOD + "block." + classStem + "Block";
            this.tileClass = MOD + "tileentity." + classStem + "TileEntity";
            this.blockId = ResourceLocation.fromNamespaceAndPath("mysticalagriculture", blockPath);
        }

        static MysticalPedestal of(Block block) {
            String name = block.getClass().getName();
            if (INFUSION.blockClass.equals(name)) return INFUSION;
            if (AWAKENING.blockClass.equals(name)) return AWAKENING;
            return null;
        }

        OwnedBackingProof.Leaf backing(Block block, BlockEntity holder, Layout layout)
                throws ReflectiveOperationException {
            if (!blockId.equals(BuiltInRegistries.BLOCK.getKey(block))
                    || !tileClass.equals(holder.getClass().getName()) || holder instanceof Container
                    || layout.refused() || layout.candidates().size() != 1) return null;
            Candidate candidate = layout.candidates().getFirst();
            Field field = candidate.field();
            if (candidate.shape() != Shape.HANDLER || field.getDeclaringClass() != holder.getClass()
                    || !field.getName().equals("inventory") || !Modifier.isPrivate(field.getModifiers())
                    || !Modifier.isFinal(field.getModifiers())) return null;
            Object value = field.get(holder);
            if (value == null || value.getClass() != field.getType()) return null;
            return OwnedBackingProof.cucumberLeaf(holder, value, 1);
        }
    }

    private DirectStoreSources() {
    }

    /** {@link #layout(Class, Class)} cached per class, for the production stop class. */
    static Layout cachedLayout(Class<?> type, Class<?> stop) {
        Layout cached = LAYOUTS.get(type);
        if (cached != null) return cached;
        Layout layout = layout(type, stop);
        if (LAYOUTS.size() < MAX_CACHED) LAYOUTS.put(type, layout);
        return layout;
    }

    /** The candidate fields of {@code type}'s chain below {@code stop}, nearest class first. */
    static Layout layout(Class<?> type, Class<?> stop) {
        if (type == null || stop == null || !stop.isAssignableFrom(type)) return Layout.REFUSED;
        List<Candidate> candidates = new ArrayList<>();
        for (Class<?> at = type; at != null && at != stop; at = at.getSuperclass()) {
            Field[] fields;
            try {
                fields = at.getDeclaredFields();
            } catch (Throwable unreadable) {
                return Layout.REFUSED;
            }
            Arrays.sort(fields, (a, b) -> a.getName().compareTo(b.getName()));
            for (Field field : fields) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                Shape shape = shape(field);
                if (shape == null) continue;
                if (candidates.size() >= MAX_FIELDS) return Layout.REFUSED;
                try {
                    if (!field.trySetAccessible()) return Layout.REFUSED;
                } catch (Throwable denied) {
                    return Layout.REFUSED;
                }
                candidates.add(new Candidate(field, shape));
            }
        }
        return new Layout(List.copyOf(candidates), false);
    }

    /** The shape of a candidate field by its declared type; null when it is no item store (an {@code Item} field). */
    static Shape shape(Field field) {
        Class<?> type = field.getType();
        if (type == ItemStack.class) return Shape.SINGLE;
        if (type == ItemStack[].class) return Shape.ARRAY;
        if (List.class.isAssignableFrom(type)) return stackList(field.getGenericType()) ? Shape.LIST : null;
        if (IItemHandler.class.isAssignableFrom(type)) return Shape.HANDLER;
        if (Container.class.isAssignableFrom(type)) return Shape.CONTAINER;
        return null;
    }

    private static boolean stackList(Type generic) {
        if (!(generic instanceof ParameterizedType parameterized)) return false;
        Type[] arguments = parameterized.getActualTypeArguments();
        return arguments.length == 1 && arguments[0] == ItemStack.class;
    }

    /**
     * Every source of {@code owner} now: one reading per candidate field in layout order, then the owner itself when it
     * is a {@link Container} (an unproven view). The verified Cooking for Blockheads Oven views are skipped, because
     * the full backing stands for them, so a reading's index in the result is not its candidate's index in the layout.
     */
    static List<Reading> read(Object owner, Layout layout) throws Unreadable {
        if (owner == null || layout == null || layout.refused()) throw new Unreadable("layout");
        BalmStore owned = balmStore(owner);
        EnderShelfStore shelf = enderShelfStore(owner);
        List<Reading> readings = new ArrayList<>();
        for (Candidate candidate : layout.candidates()) {
            if (owned != null) {
                // Only the verified views of this backing are redundant. Read every other candidate as usual.
                if (owned.aliases().contains(candidate.field())) continue;
                if (owned.field().equals(candidate.field())) {
                    Reading backing = readValue(owner, candidate.shape(), owned.backing());
                    readings.add(new Reading(backing.refs(), backing.copies(), true, owned.identity()));
                    continue;
                }
            }
            if (shelf != null && shelf.field().equals(candidate.field())) {
                Reading r = readValue(owner, candidate.shape(), shelf.handler());
                readings.add(new Reading(r.refs(), r.copies(), true, shelf.identity()));
                continue;
            }
            Object value;
            try {
                value = candidate.field().get(owner);
            } catch (Throwable denied) {
                throw new Unreadable("field");
            }
            readings.add(readValue(owner, candidate.shape(), value));
        }
        if (owner instanceof Container self) {
            if (lootBehind(self)) throw new Unreadable("loot");
            readings.add(readContainer(self, false));
        }
        return readings;
    }

    /**
     * What a block shows through its item handler, and how many of each item id the block entity's own saved data holds:
     * by the item's own count, and by the count written beside the item (a drawer saves one item and a number).
     * {@code upgrades}: how many of each id sit where a drawer or a barrel saves its upgrades. {@code whole}: a copy of all
     * its data but the redraw note when one of them voids or gives without end, else null. {@code linked}: a Sophisticated
     * Storage block that shares its items and upgrades with others and saves only their picture. {@code missing}: how many
     * of its drawers Storage Drawers' Drawer Puller has pulled out.
     */
    record HandlerStore(Reading contents, Map<String, long[]> saved, Map<String, Long> upgrades, CompoundTag whole,
                        boolean linked, int missing) {
        private static final long[] NONE = new long[2];

        /** Whether such an upgrade is in the block and nothing at all in it changed, its look included. */
        boolean sameWithEndlessUpgrade(HandlerStore after) {
            return whole != null && whole.equals(after.whole);
        }

        boolean vending() {
            return upgrades.containsKey(VENDING_UPGRADE) || upgrades.containsKey(FUNCTIONAL_VENDING);
        }

        /** Functional Storage's drawers: the hook at their own click says what they took and gave. */
        boolean tellsWhatMoved() {
            return upgrades.containsKey(FUNCTIONAL_VENDING) || upgrades.containsKey(FUNCTIONAL_VOID);
        }

        /** How many upgrades of {@code held}'s kind came in; 0 when none did or any other upgrade came or went too. */
        long upgradesGained(ItemStack held, HandlerStore after) {
            Map<String, Long> moved = new HashMap<>(after.upgrades);
            upgrades.forEach((id, count) -> moved.merge(id, -count, Long::sum));
            moved.values().removeIf(count -> count == 0);
            return moved.size() != 1 ? 0
                    : Math.max(0, moved.getOrDefault(InventoryItemIdentity.of(held).registryId(), 0L));
        }

        /**
         * Whether the block's own saved data gained and lost exactly the items its handler did. A handler alone does not
         * say whose items it shows: a controller's shows its whole network's, which the controller does not save.
         */
        boolean ownItemsMoved(HandlerStore after) {
            Map<String, Long> moved = new HashMap<>();
            totals(contents).forEach((item, count) -> moved.merge(item.registryId(), -count, Math::addExact));
            totals(after.contents).forEach((item, count) -> moved.merge(item.registryId(), count, Math::addExact));
            moved.values().removeIf(count -> count == 0);
            for (Map.Entry<String, Long> change : moved.entrySet()) {
                long[] was = saved.getOrDefault(change.getKey(), NONE);
                long[] now = after.saved.getOrDefault(change.getKey(), NONE);
                if (now[0] - was[0] != change.getValue() && now[1] - was[1] != change.getValue()) return false;
            }
            return !moved.isEmpty();
        }
    }

    /**
     * The clicked block's NeoForge item handler, the view a pipe has, for a block whose items sit in no field this class
     * can read (a drawer's count is a plain number inside the mod's own object). Null when there is none, it is too
     * large, or a loot table is still to roll.
     */
    static HandlerStore handlerStore(Level level, BlockPos position, BlockEntity holder) throws Unreadable {
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, position, holder.getBlockState(),
                holder, null);
        if (handler == null || handler.getSlots() > MAX_SLOTS || lootBehind(handler)) return null;
        Map<String, long[]> saved = new HashMap<>();
        CompoundTag data = savedData(level, holder);
        savedItems(data, null, saved, savedPicture(data));
        Map<String, Long> upgrades = savedUpgrades(data);
        if (enderDrawerVoids(holder)) upgrades.merge(FUNCTIONAL_VOID, 1L, Long::sum);
        CompoundTag whole = Collections.disjoint(upgrades.keySet(), ENDLESS_UPGRADES) ? null : data.copy();
        if (whole != null) whole.remove(REDRAW_NOTE);
        return new HandlerStore(readHandler(handler, false), saved, upgrades, whole, linked(data), missingDrawers(data));
    }

    /**
     * The items the clicked block's NeoForge item handler shows; null only when the block has none. One that is too large, or
     * has a loot table still to roll, is unreadable, and none of its slots is asked.
     */
    static Reading handlerItems(Level level, BlockPos position, BlockEntity holder) throws Unreadable {
        IItemHandler handler = level.getCapability(Capabilities.ItemHandler.BLOCK, position, holder.getBlockState(),
                holder, null);
        if (handler == null) return null;
        if (lootBehind(handler)) throw new Unreadable("loot");
        return readHandler(handler, false);
    }

    private static CompoundTag savedData(Level level, BlockEntity holder) {
        CompoundTag data = holder.saveWithoutMetadata(level.registryAccess());
        keepRedrawNote(holder, data);
        return data;
    }

    /**
     * A block's own saved data: its items, whether it has an upgrade that takes or gives some without showing it, and
     * whether it has one that may turn what comes in into another item or send it on.
     */
    record Saved(Map<String, long[]> items, boolean swallows, boolean converts) {
        /** Whether it holds exactly {@code count} of {@code item}, counted either way. */
        boolean holds(Item item, long count) {
            long[] amounts = items.get(BuiltInRegistries.ITEM.getKey(item).toString());
            return amounts != null && (amounts[0] == count || amounts[1] == count);
        }
    }

    /** Slow for a large block: it writes out all its items. */
    static Saved saved(Level level, BlockEntity holder) {
        CompoundTag data = savedData(level, holder);
        Map<String, long[]> items = new HashMap<>();
        savedItems(data, null, items, savedPicture(data));
        Set<String> upgrades = savedUpgrades(data).keySet();
        return new Saved(items, !Collections.disjoint(upgrades, ENDLESS_UPGRADES),
                !upgrades.stream().allMatch(DirectStoreSources::leavesItemsAsTheyAre));
    }

    /**
     * Upgrades that change only how much fits, how the block looks or what redstone it gives. A drawer's void upgrade
     * takes only what the drawer holds; a barrel's can also take what its filter names, so it is not here. Any upgrade
     * not known counts as one that may convert.
     */
    private static final Set<String> PLAIN_UPGRADES = Set.of("obsidian_storage_upgrade", "copper_storage_upgrade",
            "iron_storage_upgrade", "gold_storage_upgrade", "emerald_storage_upgrade", "diamond_storage_upgrade",
            "netherite_storage_upgrade", "creative_storage_upgrade", "one_stack_upgrade", "void_upgrade",
            "redstone_upgrade", "min_redstone_upgrade", "max_redstone_upgrade", "illumination_upgrade",
            "fill_level_upgrade", "portability_upgrade");

    private static boolean leavesItemsAsTheyAre(String upgrade) {
        return upgrade.startsWith("sophisticatedstorage:stack_upgrade_")
                || upgrade.startsWith("sophisticatedstorage:stack_downgrade_")
                || upgrade.startsWith("storagedrawers:")
                && PLAIN_UPGRADES.contains(upgrade.substring("storagedrawers:".length()));
    }

    /** How many upgrades of one kind a block holds; {@code shared}: they are its whole linked group's. */
    record Upgrades(long count, boolean shared) {
        static final Upgrades NONE = new Upgrades(0, false);
    }

    static Upgrades upgrades(Level level, BlockEntity holder, Item upgrade) {
        CompoundTag data = savedData(level, holder);
        return new Upgrades(savedUpgrades(data).getOrDefault(BuiltInRegistries.ITEM.getKey(upgrade).toString(), 0L),
                linked(data));
    }

    /** Sophisticated Storage's note to redraw a block. It says nothing about items, and any save of the block clears it. */
    private static final String REDRAW_NOTE = "updateBlockRender";

    /** Sets the note again that reading {@code holder} has just cleared, so that the mod finds its block as it was. */
    private static void keepRedrawNote(BlockEntity holder, CompoundTag data) {
        if (!data.getBoolean(REDRAW_NOTE)) return;
        try {
            holder.getClass().getMethod("setUpdateBlockRender").invoke(holder);
        } catch (ReflectiveOperationException | LinkageError otherBlock) {
            // Another mod's block with a field of that name: there is nothing to set.
        }
    }

    /** Storage Drawers' creative upgrade: the drawer always shows the same huge number, whatever goes in or out. */
    private static final String VENDING_UPGRADE = "storagedrawers:creative_vending_upgrade";
    /** Functional Storage's one, of the same kind. Its ordinary drawers have an adapter; this is for its other ones. */
    private static final String FUNCTIONAL_VENDING = "functionalstorage:creative_vending_upgrade";
    private static final String FUNCTIONAL_VOID = "functionalstorage:void_upgrade";

    static boolean vendingUpgrade(ItemStack stack) {
        return InventoryItemIdentity.of(stack).registryId().equals(VENDING_UPGRADE);
    }

    /** That one, and those that let a full drawer or barrel swallow more of what it holds. */
    private static final Set<String> ENDLESS_UPGRADES = Set.of(VENDING_UPGRADE, "storagedrawers:void_upgrade",
            "sophisticatedstorage:void_upgrade", "sophisticatedstorage:advanced_void_upgrade", FUNCTIONAL_VENDING,
            FUNCTIONAL_VOID);

    /**
     * Whether {@code holder} is an Ender Drawer of Functional Storage that voids. Within half a second it uses up the void
     * upgrade put into it, and from then on all Ender Drawers of its frequency void: the world's data says so, not the block.
     */
    private static boolean enderDrawerVoids(BlockEntity holder) {
        if (!holder.getClass().getName().equals("com.buuz135.functionalstorage.block.tile.EnderDrawerTile")) return false;
        try {
            return (boolean) holder.getClass().getMethod("isVoid").invoke(holder);
        } catch (ReflectiveOperationException | LinkageError otherVersion) {
            return false; // what it voids is then missing from the log
        }
    }

    /**
     * The upgrades in a drawer of Storage Drawers or Functional Storage or in a Sophisticated Storage block: only the
     * places where these mods save them, so an upgrade that lies in the block as an item is none. A linked block saves
     * none of its own, only the picture of the group's, with an empty entry for each empty place; any other block's
     * picture would count twice.
     */
    private static Map<String, Long> savedUpgrades(CompoundTag data) {
        ListTag drawer = data.getList("Upgrades", Tag.TAG_COMPOUND);
        CompoundTag wrapper = data.getCompound("storageWrapper");
        ListTag barrel = linked(data) ? wrapper.getCompound("renderInfo").getList("upgradeItems", Tag.TAG_COMPOUND)
                : wrapper.getCompound("contents").getCompound("upgradeInventory").getList("Items", Tag.TAG_COMPOUND);
        Map<String, Long> upgrades = new HashMap<>();
        ListTag storage = data.getCompound("storageUpgrades").getList("Items", Tag.TAG_COMPOUND);
        ListTag utility = data.getCompound("utilityUpgrades").getList("Items", Tag.TAG_COMPOUND);
        for (ListTag list : List.of(drawer, barrel, storage, utility)) {
            for (Tag tag : list) {
                CompoundTag upgrade = (CompoundTag) tag;
                if (upgrade.isEmpty()) continue;
                upgrades.merge(upgrade.getString("id"),
                        upgrade.contains("count", Tag.TAG_ANY_NUMERIC) ? upgrade.getLong("count") : 1, Long::sum);
            }
        }
        return upgrades;
    }

    /** What Storage Drawers' Drawer Puller gives: the drawer as an item, without or with what was in it. */
    static final Set<String> PULLED_DRAWERS = Set.of("storagedrawers:detached_drawer",
            "storagedrawers:detached_drawer_full");

    private static int missingDrawers(CompoundTag data) {
        int missing = 0;
        for (Tag drawer : data.getList("Drawers", Tag.TAG_COMPOUND)) {
            if (((CompoundTag) drawer).getBoolean("Missing")) missing++;
        }
        return missing;
    }

    private static boolean linked(CompoundTag data) {
        return data.contains("linkedStorageEndpoint", Tag.TAG_COMPOUND);
    }

    /**
     * The picture on a Sophisticated Storage block's front, saved beside its items: one copy of each item shown, gone when
     * its slot is empty. It is no item in the block. Only this one place in the data; any other field of that name counts.
     * The same for Storage Drawers' Compacting Drawers: one of each form beside one number for all of them, so the first
     * item in would look like that one. An ordinary drawer saves a list there, each item with its own number.
     */
    private static Tag savedPicture(CompoundTag data) {
        if (data.get("Drawers") instanceof CompoundTag pool) return pool.get("Items");
        return data.get("storageWrapper") instanceof CompoundTag wrapper ? wrapper.get("renderInfo") : null;
    }

    /** The names a saved item count goes by; any other number (a use counter, a timer) proves nothing. */
    private static final List<String> SAVED_COUNT_NAMES = List.of("count", "Count", "amount", "Amount", "amt");

    /**
     * Adds every saved item below {@code tag} but not below {@code picture}; {@code beside} is the count of the compound
     * around it, or null.
     */
    private static void savedItems(Tag tag, Long beside, Map<String, long[]> saved, Tag picture) {
        if (tag == picture) return;
        if (tag instanceof ListTag list) {
            for (Tag element : list) savedItems(element, null, saved, picture);
        } else if (tag instanceof CompoundTag compound) {
            Long count = null;
            for (String name : SAVED_COUNT_NAMES) {
                if (count == null && compound.contains(name, Tag.TAG_ANY_NUMERIC)) count = compound.getLong(name);
            }
            if (compound.contains("id", Tag.TAG_STRING)) {
                long own = count == null ? 1 : count;
                long[] amounts = saved.computeIfAbsent(compound.getString("id"), id -> new long[2]);
                amounts[0] += own;
                amounts[1] += beside == null ? own : beside;
            }
            for (String key : compound.getAllKeys()) savedItems(compound.get(key), count, saved, picture);
        }
    }

    /**
     * A loot table still to roll behind {@code value}: a {@link RandomizableContainer} itself, one behind an
     * {@link InvWrapper} or {@link SidedInvWrapper}, or any part of a joined store (either half of a double chest), however
     * deep. Reading any slot of it would roll the loot with no player and change the game, so it is never read (the plan's
     * loot-table refusal, as DirectPhysicalHandlerResolver's). A part that cannot be reached counts as pending (fail
     * closed). Other forwarding handlers are not looked through (NOTES, KL).
     */
    static boolean lootBehind(Object value) {
        try {
            return lootBehind(value, MAX_NESTED);
        } catch (Throwable unreadable) {
            return true;
        }
    }

    private static final int MAX_NESTED = 8;

    private static boolean lootBehind(Object value, int deeper) throws ReflectiveOperationException {
        if (value instanceof RandomizableContainer randomizable && randomizable.getLootTable() != null) return true;
        List<?> parts = switch (value) {
            case InvWrapper wrapper -> Collections.singletonList(wrapper.getInv());
            case SidedInvWrapper wrapper -> Collections.singletonList(part(SidedInvWrapper.class, "inv", wrapper));
            case CombinedInvWrapper joined -> Arrays.asList((Object[]) part(CombinedInvWrapper.class, "itemHandler", joined));
            case CompoundContainer joined -> Arrays.asList(part(CompoundContainer.class, "container1", joined),
                    part(CompoundContainer.class, "container2", joined));
            case null, default -> List.of();
        };
        if (!parts.isEmpty() && deeper == 0) return true;
        for (Object part : parts) if (lootBehind(part, deeper - 1)) return true;
        return false;
    }

    private static Object part(Class<?> type, String name, Object owner) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    static Reading readValue(Object owner, Shape shape, Object value) throws Unreadable {
        if ((shape == Shape.HANDLER || shape == Shape.CONTAINER) && value != null && lootBehind(value)) {
            throw new Unreadable("loot");
        }
        return switch (shape) {
            case SINGLE -> stacks(List.of(value == null ? ItemStack.EMPTY : (ItemStack) value), true);
            case ARRAY -> value == null ? stacks(List.of(), true) : stacks(Arrays.asList((ItemStack[]) value), true);
            case LIST -> value == null ? stacks(List.of(), true) : stacks(listOf((List<?>) value), true);
            case HANDLER -> value == null ? stacks(List.of(), false)
                    : readHandler((IItemHandler) value, ownedHandler(owner, value));
            case CONTAINER -> value == null ? stacks(List.of(), false)
                    : readContainer((Container) value, ownedContainer(owner, value));
        };
    }

    private static List<ItemStack> listOf(List<?> list) throws Unreadable {
        int size = list.size();
        if (size < 0 || size > MAX_SLOTS) throw new Unreadable("bound");
        List<ItemStack> stacks = new ArrayList<>(size);
        for (Object element : list) {
            if (!(element instanceof ItemStack stack)) throw new Unreadable("element");
            stacks.add(stack);
        }
        return stacks;
    }

    private static Reading readHandler(IItemHandler handler, boolean proven) throws Unreadable {
        int slots = handler.getSlots();
        if (slots < 0 || slots > MAX_SLOTS) throw new Unreadable("bound");
        List<ItemStack> refs = new ArrayList<>(slots);
        for (int slot = 0; slot < slots; slot++) refs.add(handler.getStackInSlot(slot));
        return stacks(refs, proven);
    }

    private static Reading readContainer(Container container, boolean proven) throws Unreadable {
        int slots = container.getContainerSize();
        if (slots < 0 || slots > MAX_SLOTS) throw new Unreadable("bound");
        List<ItemStack> refs = new ArrayList<>(slots);
        for (int slot = 0; slot < slots; slot++) refs.add(container.getItem(slot));
        return stacks(refs, proven);
    }

    private static Reading stacks(List<ItemStack> refs, boolean proven) throws Unreadable {
        if (refs.size() > MAX_SLOTS) throw new Unreadable("bound");
        List<ItemStack> copies = new ArrayList<>(refs.size());
        for (ItemStack stack : refs) {
            if (stack == null || stack.getCount() < 0) throw new Unreadable("stack");
            copies.add(stack.copy());
        }
        return new Reading(List.copyOf(refs), List.copyOf(copies), proven);
    }

    private static final String FARMERS_DELIGHT_BLOCK = "vectorwing.farmersdelight.common.block.";
    private static final String STOVE_BLOCK = FARMERS_DELIGHT_BLOCK + "StoveBlock";
    private static final String STOVE_HOLDER = FARMERS_DELIGHT_BLOCK + "entity.StoveBlockEntity";
    private static final String STOVE_ITEMS_OWNER = FARMERS_DELIGHT_BLOCK + "entity.AbstractStoveBlockEntity";

    static boolean isStoveHolder(BlockEntity holder) {
        return holder != null && holder.getClass().getName().equals(STOVE_HOLDER)
                && holder.getClass().getSuperclass().getName().equals(STOVE_ITEMS_OWNER);
    }

    record StoveStore(ItemStackHandler backing, NonNullList<?> cells, Reading reading) {
        boolean sameBacking(StoveStore other) {
            return other != null && backing == other.backing && cells == other.cells;
        }
    }

    /**
     * Reads the pinned Stove's six cells for the native placement witness. The factory's ownerless handler
     * needs the constructor identity supplied by the native bridge before any row can use this snapshot.
     */
    static StoveStore stoveStore(Block block, BlockEntity holder) throws Unreadable {
        if (!isStoveHolder(holder) || !block.getClass().getName().equals(STOVE_BLOCK)
                || !block.getClass().getSuperclass().getName().equals(FARMERS_DELIGHT_BLOCK + "AbstractStoveBlock")) {
            return null;
        }
        Class<?> owner = holder.getClass().getSuperclass();
        try {
            Field items = privateFinalField(owner, "items");
            if (items.getType() != ItemStackHandler.class
                    || !(items.get(holder) instanceof ItemStackHandler backing)) return null;
            Class<?> type = backing.getClass();
            if (!type.getName().equals(STOVE_ITEMS_OWNER + "$1") || type.getClassLoader() != owner.getClassLoader()
                    || type.getSuperclass() != ItemStackHandler.class || type.getDeclaredFields().length != 0
                    || !readsUnchanged(type, ItemStackHandler.class, HANDLER_READS) || backing.getSlots() != 6) {
                return null;
            }
            Field stacks = ItemStackHandler.class.getDeclaredField("stacks");
            if (stacks.getType() != NonNullList.class || !stacks.trySetAccessible()
                    || !(stacks.get(backing) instanceof NonNullList<?> cells) || cells.size() != 6) return null;
            return new StoveStore(backing, cells, readHandler(backing, false));
        } catch (ReflectiveOperationException | SecurityException failure) {
            throw new Unreadable("stove backing");
        }
    }

    /** An owned leaf {@link ItemStackHandler}: a proven subclass bound to the owner (see the class comment). */
    static boolean ownedHandler(Object owner, Object value) {
        return value instanceof ItemStackHandler && (leafOwned(owner, value, ItemStackHandler.class, HANDLER_READS)
                || brandonsCoreStore(owner, value) || framedShelfStore(owner, value));
    }

    /**
     * Brandon's Core 3.2.1.309's one item store (Draconic Evolution's pedestal, injector and placed items). Its slot
     * checks and its copy of the previous stack are no plain values, but neither changes what the slots read: exactly
     * this class, directly over {@link ItemStackHandler} with its slot reads and setter inherited, whose own final
     * {@code tile} is the owner.
     */
    private static boolean brandonsCoreStore(Object owner, Object value) {
        Class<?> type = value.getClass();
        if (owner == null || !type.getName().equals(BRANDONS_STORE) || type.getSuperclass() != ItemStackHandler.class
                || !readsUnchanged(type, ItemStackHandler.class, HANDLER_READS)) return false;
        try {
            Field tile = privateFinalField(type, "tile");
            return tile.getType() == BlockEntity.class && tile.get(value) == owner;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private static final String FRAMED_SHELF =
            "xfacthd.framedblocks.common.blockentity.special.FramedChiseledBookshelfBlockEntity";

    static boolean framedShelfHolder(Object owner) {
        return owner != null && owner.getClass().getName().equals(FRAMED_SHELF);
    }

    /**
     * FramedBlocks 10.6.3's chiseled bookshelf: a plain six-slot handler that names no owner, but only this block
     * entity's constructor makes it, into its own private final field.
     */
    private static boolean framedShelfStore(Object owner, Object value) {
        if (!framedShelfHolder(owner) || value == null || value.getClass() != ItemStackHandler.class) return false;
        try {
            return privateFinalField(owner.getClass(), "itemHandler").get(owner) == value
                    && ((ItemStackHandler) value).getSlots() == 6;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** Draconic Evolution's Placed Item: the mod removes the block in the same click that gives out its last item. */
    static boolean placedItem(Object owner) {
        return owner != null
                && owner.getClass().getName().equals("com.brandon3055.draconicevolution.blocks.tileentity.TilePlacedItem");
    }

    /** An owned leaf {@link SimpleContainer}: a proven bound subclass, or every listener the owner. */
    static boolean ownedContainer(Object owner, Object value) {
        if (!(value instanceof SimpleContainer container)) return false;
        if (leafOwned(owner, value, SimpleContainer.class, CONTAINER_READS)) return true;
        if (!readsUnchanged(value.getClass(), SimpleContainer.class, CONTAINER_READS)) return false;
        if (!plainFields(owner, value, SimpleContainer.class, false)) return false;
        return listenersAreOwner(owner, container);
    }

    static boolean chickenNestBlock(Block block) {
        return block != null && block.getClass().getName().equals(NEST_BLOCK);
    }

    static boolean chickenNestHolder(BlockEntity holder) {
        return holder != null && holder.getClass().getName().equals(NEST_HOLDER);
    }

    static boolean feedingTroughBlock(Block block) {
        return block != null && block.getClass().getName().equals(TROUGH_BLOCK);
    }

    static boolean feedingTroughHolder(BlockEntity holder) {
        return holder != null && holder.getClass().getName().equals(TROUGH_HOLDER);
    }

    /**
     * Cooking for Blockheads 21.1.24 and Farming for Blockheads 21.1.14 construct these exact Balm 21.0.66 stores.
     * The anonymous container's enclosing instance must be the clicked owner, including an inherited Cabinet.
     */
    private static BalmStore balmStore(Object owner) {
        Class<?> type = owner.getClass();
        String name = type.getName();
        boolean cabinet = name.equals(KITCHEN_ENTITY + "CabinetBlockEntity");
        Class<?> declaring = cabinet ? type.getSuperclass() : type;
        if (cabinet && !declaring.getName().equals(KITCHEN_ENTITY + "CounterBlockEntity")) return null;

        int slots = switch (declaring.getName()) {
            case KITCHEN_ENTITY + "CounterBlockEntity" -> 27;
            case KITCHEN_ENTITY + "FridgeBlockEntity" -> 27;
            case KITCHEN_ENTITY + "OvenBlockEntity" -> 20;
            case KITCHEN_ENTITY + "ToasterBlockEntity", KITCHEN_ENTITY + "ToolRackBlockEntity" -> 2;
            case NEST_HOLDER, TROUGH_HOLDER -> 1;
            default -> 0;
        };
        if (slots == 0) return null;

        try {
            Field field = privateFinalField(declaring, "container");
            Class<?> balm = field.getType();
            if (!balm.getName().equals(BALM_CONTAINER + "DefaultContainer")) return null;
            if (!(field.get(owner) instanceof Container backing)) return null;
            Class<?> implementation = backing.getClass();
            if (!implementation.getName().equals(declaring.getName() + "$1")
                    || implementation.getSuperclass() != balm
                    || !readsUnchanged(implementation, balm, CONTAINER_READS)) return null;
            Field enclosing = implementation.getDeclaredField("this$0");
            if (!enclosing.isSynthetic() || !Modifier.isFinal(enclosing.getModifiers())
                    || Modifier.isStatic(enclosing.getModifiers()) || enclosing.getType() != declaring
                    || !enclosing.trySetAccessible() || enclosing.get(backing) != owner) return null;

            Field itemsField = balm.getDeclaredField("items");
            if (itemsField.getType() != NonNullList.class || Modifier.isStatic(itemsField.getModifiers())
                    || !itemsField.trySetAccessible() || !(itemsField.get(backing) instanceof NonNullList<?> items)) {
                return null;
            }
            int size = items.size();
            if (size != slots && !(declaring.getName().equals(KITCHEN_ENTITY + "CounterBlockEntity") && size == 54)) {
                return null;
            }

            List<Object> identity = new ArrayList<>();
            identity.add(backing);
            identity.add(items);
            List<Field> aliases = new ArrayList<>();
            if (name.equals(KITCHEN_ENTITY + "OvenBlockEntity")) {
                for (OvenView spec : OVEN_VIEWS) {
                    Field alias = privateFinalField(declaring, spec.name());
                    Object view = alias.get(owner);
                    if (!ovenAlias(alias.getType(), view, backing, spec)) return null;
                    aliases.add(alias);
                    identity.add(view);
                }
            }
            return new BalmStore(field, backing, List.copyOf(aliases), List.copyOf(identity));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** Cyclic 1.14.2's Ender Shelf owns one handler whose three arrays contain no items. */
    private static EnderShelfStore enderShelfStore(Object owner) {
        Class<?> type = owner.getClass();
        if (!type.getName().equals(CYCLIC_SHELF + "TileEnderShelf")
                || !type.getSuperclass().getName().equals(CYCLIC_BLOCK + "TileBlockEntityCyclic")) return null;

        try {
            Field field = type.getDeclaredField("inventory");
            int modifiers = field.getModifiers();
            Class<?> handlerType = field.getType();
            if (Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers) || !Modifier.isPublic(modifiers)
                    || !handlerType.getName().equals(CYCLIC_SHELF + "EnderShelfItemHandler")
                    || !field.trySetAccessible()) return null;
            if (!(field.get(owner) instanceof ItemStackHandler handler) || handler.getClass() != handlerType
                    || handlerType.getSuperclass() != ItemStackHandler.class
                    || !readsUnchanged(handlerType, ItemStackHandler.class, HANDLER_READS)) return null;

            var fields = Map.of("shelf", type, "nameCache", String[].class, "enchantmentIdCache", String[].class,
                    "extraBooks", int[].class);
            long instanceFields = Arrays.stream(handlerType.getDeclaredFields())
                    .filter(member -> !Modifier.isStatic(member.getModifiers())).count();
            if (instanceFields != fields.size()) return null;
            for (var expected : fields.entrySet()) {
                Field member = handlerType.getDeclaredField(expected.getKey());
                if (Modifier.isStatic(member.getModifiers()) || member.getType() != expected.getValue()
                        || !member.trySetAccessible()) return null;
                if (member.getName().equals("shelf") && member.get(handler) != owner) return null;
            }
            if (handler.getSlots() != 5) return null;
            return new EnderShelfStore(field, handler, List.of(handler));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static boolean ovenAlias(Class<?> type, Object view, Container backing, OvenView spec)
            throws ReflectiveOperationException {
        if (!type.getName().equals(BALM_CONTAINER + "SubContainer") || view == null || view.getClass() != type) {
            return false;
        }
        Field container = privateFinalField(type, "container");
        Field min = privateFinalField(type, "minSlot");
        Field max = privateFinalField(type, "maxSlot");
        return container.getType() == Container.class && container.get(view) == backing
                && min.getType() == int.class && min.getInt(view) == spec.min()
                && max.getType() == int.class && max.getInt(view) == spec.max();
    }

    private static Field privateFinalField(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        int modifiers = field.getModifiers();
        if (!Modifier.isPrivate(modifiers) || !Modifier.isFinal(modifiers) || Modifier.isStatic(modifiers)
                || !field.trySetAccessible()) throw new IllegalAccessException(name);
        return field;
    }

    private static boolean sameOwnership(Reading before, Reading after) {
        List<Object> first = before.ownership();
        List<Object> second = after.ownership();
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            if (first.get(i) != second.get(i)) return false;
        }
        return true;
    }

    private static boolean listenersAreOwner(Object owner, SimpleContainer container) {
        try {
            Field listeners = SimpleContainer.class.getDeclaredField("listeners");
            if (!listeners.trySetAccessible()) return false;
            Object list = listeners.get(container);
            if (!(list instanceof List<?> entries) || entries.isEmpty()) return false;
            for (Object entry : entries) if (entry != owner) return false;
            return true;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static boolean leafOwned(Object owner, Object value, Class<?> base, Set<String> reads) {
        if (owner == null || value.getClass() == base) return false;
        return readsUnchanged(value.getClass(), base, reads) && plainFields(owner, value, base, true);
    }

    /** No class between {@code type} and {@code base} declares one of {@code reads}. */
    static boolean readsUnchanged(Class<?> type, Class<?> base, Set<String> reads) {
        try {
            for (Class<?> at = type; at != null && at != base; at = at.getSuperclass()) {
                for (Method method : at.getDeclaredMethods()) {
                    if (!Modifier.isStatic(method.getModifiers()) && reads.contains(method.getName())) return false;
                }
            }
            return true;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * The fields declared below {@code base} hold only null, primitives, boxed values, strings, enums or the owner.
     * Stateless lambdas also count as plain values for {@code ItemStackHandler} subclasses.
     * With {@code needOwner}, at least one field holds the owner.
     */
    static boolean plainFields(Object owner, Object value, Class<?> base, boolean needOwner) {
        boolean bound = false;
        try {
            for (Class<?> at = value.getClass(); at != null && at != base; at = at.getSuperclass()) {
                for (Field field : at.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    if (field.getType().isPrimitive()) continue;
                    if (!field.trySetAccessible()) return false;
                    Object held = field.get(value);
                    if (held == null || plainValue(held)) continue;
                    if (held == owner) {
                        bound = true;
                        continue;
                    }
                    if (base == ItemStackHandler.class && statelessLambda(held)) continue;
                    return false;
                }
            }
        } catch (Throwable unreadable) {
            return false;
        }
        return bound || !needOwner;
    }

    private static boolean statelessLambda(Object held) {
        try {
            Class<?> type = held.getClass();
            if (!type.isHidden() || !type.isSynthetic()) return false;
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) return false;
            }
            return true;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static boolean plainValue(Object held) {
        return held instanceof String || held instanceof Number || held instanceof Boolean
                || held instanceof Character || held instanceof Enum<?>;
    }

    /**
     * Exactly one changed store (sources merged when they alias at both snapshots), and it must be proven. Readings
     * are matched by index; a different number of sources at the two snapshots is unreadable.
     */
    static Selection select(List<Reading> before, List<Reading> after) throws Unreadable {
        if (before == null || after == null || before.size() != after.size()) throw new Unreadable("sources");
        int count = before.size();
        int[] group = new int[count];
        for (int i = 0; i < count; i++) {
            if (!sameOwnership(before.get(i), after.get(i))) throw new Unreadable("ownership changed");
            group[i] = i;
        }
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < i; j++) {
                if (group[j] != j) continue;
                if (alias(before.get(i), before.get(j)) && alias(after.get(i), after.get(j))) {
                    group[i] = j;
                    break;
                }
            }
        }
        Map<Integer, Boolean> changed = new HashMap<>();
        Map<Integer, Integer> provenMember = new HashMap<>();
        for (int i = 0; i < count; i++) {
            int root = group[i];
            if (changed(before.get(i), after.get(i))) changed.put(root, true);
            if (before.get(i).proven() && after.get(i).proven()) provenMember.putIfAbsent(root, i);
        }
        if (changed.isEmpty()) return new Selection(Outcome.NONE, -1);
        if (changed.size() > 1) return new Selection(Outcome.MANY, -1);
        int root = changed.keySet().iterator().next();
        Integer proven = provenMember.get(root);
        if (proven == null) return new Selection(Outcome.UNPROVEN, -1);
        return new Selection(Outcome.ONE, proven);
    }

    /** Element-wise identical stack references, same size above zero. */
    static boolean alias(Reading left, Reading right) {
        List<ItemStack> a = left.refs();
        List<ItemStack> b = right.refs();
        if (a.isEmpty() || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (a.get(i) != b.get(i)) return false;
        return true;
    }

    static boolean changed(Reading before, Reading after) {
        List<ItemStack> a = before.copies();
        List<ItemStack> b = after.copies();
        if (a.size() != b.size()) return true;
        for (int i = 0; i < a.size(); i++) if (!ItemStack.matches(a.get(i), b.get(i))) return true;
        return false;
    }

    /** The exact item totals of one reading's copies. */
    static Map<InventoryItemIdentity, Long> totals(Reading reading) {
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        for (ItemStack stack : reading.copies()) {
            if (!stack.isEmpty()) totals.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
        }
        return totals;
    }
}
