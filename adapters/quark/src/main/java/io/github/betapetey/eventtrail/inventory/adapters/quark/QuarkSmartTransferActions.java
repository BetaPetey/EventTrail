package io.github.betapetey.eventtrail.inventory.adapters.quark;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.UniversalContainerTracker;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.InvWrapper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Proof of one non-restock Quark packet's exact movement from the player's slots to a live chest. */
public final class QuarkSmartTransferActions {
    private static final String HANDLER = "org.violetmoon.quark.base.handler.InventoryTransferHandler";
    private static final String TRANSFER = HANDLER + "$Transfer";
    static final List<String> NATIVE_CALLERS = List.of(
            TRANSFER + "#execute()V",
            HANDLER + "#transfer(Lnet/minecraft/world/entity/player/Player;ZZ)V",
            "org.violetmoon.quark.base.network.message.InventoryTransferMessage"
                    + "#handle(Lnet/minecraft/server/level/ServerPlayer;)V",
            "org.violetmoon.quark.catnip.net.base.CatnipPacketRegistry#lambda$registerAllPackets$2("
                    + "Lorg/violetmoon/quark/catnip/net/base/ServerboundPacketPayload;"
                    + "Lnet/neoforged/neoforge/network/handling/IPayloadContext;)V");
    private static final StackWalker WALKER = StackWalker.getInstance();
    private static final QuarkHeldShulkerMenuAdapter QUARK = new QuarkHeldShulkerMenuAdapter();
    private static final AtomicLong NEXT_ACTION = new AtomicLong();
    private static final String PROVIDER = "quark-smart-deposit-4.1-488";

    private final ServerPlayer player;
    private final Inventory inventory;
    private final ChestMenu menu;
    private final ChestBlockEntity chest;
    private final ServerLevel level;
    private final BlockPos pos;
    private final PhysicalContainerLocationBinding binding;
    private final ContainerTarget target;
    private final List<ItemStack> expectedPlayer;
    private final ItemStack cursor;
    private final long when = System.currentTimeMillis();
    private final long commandMark;
    private final boolean commandAtOpen;
    private final long hookMark = AdapterFailSafe.countedOnThisThread(AdapterKey.QUARK);
    private final List<ItemStack> paid = new ArrayList<>();

    private List<ItemStack> expectedChest;
    private IItemHandler selected;
    private int nextSource = Inventory.getSelectionSize();
    private int sourceSlot = -1;
    private ItemStack offered = ItemStack.EMPTY;
    private ItemStack remainder = ItemStack.EMPTY;
    private boolean attempted;
    private int accepted;
    private boolean smartOpen;
    private boolean smartSeen;
    private String refusal;

    /**
     * Catnip's serverbound task calls the message with the context's player in both the queued and inline cases.
     * The consecutive frames distinguish that task from callers of the otherwise public transfer helpers.
     */
    public static QuarkSmartTransferActions beginNative(Player actor, boolean smart, String receiver) {
        return begin(actor, smart, receiver, QuarkSmartTransferActions::nativeCallers);
    }

    static List<String> nativeCallers() {
        return WALKER.walk(frames -> frames.dropWhile(frame -> !TRANSFER.equals(frame.getClassName())
                        || !"execute".equals(frame.getMethodName()))
                .limit(NATIVE_CALLERS.size())
                .map(frame -> frame.getClassName() + "#" + frame.getMethodName() + frame.getDescriptor())
                .toList());
    }

    public static QuarkSmartTransferActions begin(Player actor, boolean smart, String receiver,
                                                 Supplier<List<String>> callers) {
        if (!smart || !TRANSFER.equals(receiver) || !NATIVE_CALLERS.equals(callers.get())
                || !(actor instanceof ServerPlayer player) || !live(player)
                || player.containerMenu == null) return null;
        if (player.containerMenu.getClass() != ChestMenu.class) {
            // A Smart Deposit into a shulker box, dispenser, hopper or modded storage screen is not proved here.
            // With no screen open there is no target, so that case stays silent.
            if (player.containerMenu != player.inventoryMenu && EventTrailManager.getInstance().admitCapture()) {
                UniversalContainerTracker.reportUnattributableAction(QUARK, "Smart Deposit target screen unproved");
            }
            return null;
        }
        if (!EventTrailManager.getInstance().admitCapture()) return null;
        long commandMark = CommandEntryCount.count();
        boolean commandAtOpen = CommandPresence.inCommand();
        ChestMenu menu = (ChestMenu) player.containerMenu;
        if (!(menu.getContainer() instanceof ChestBlockEntity chest) || !current(player, menu, chest)
                || !ownsMenuSlots(menu, chest, player.getInventory())) {
            UniversalContainerTracker.reportUnattributableAction(QUARK, "Smart Deposit chest backing unproved");
            return null;
        }

        ServerLevel level = player.serverLevel();
        BlockPos pos = chest.getBlockPos().immutable();
        String dimension = level.dimension().location().toString();
        ContainerTarget at = ContainerTarget.block(dimension, pos, Blocks.CHEST.getName().getString(),
                BackingContextKind.WORLD_BLOCK, dimension + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
        var binding = PhysicalContainerLocationBinding.capture(level, at, List.of(chest),
                () -> player.serverLevel() == level && current(player, menu, chest)).orElse(null);
        var target = binding == null ? null : binding.currentTarget().orElse(null);
        if (target == null || target.backingContextKind() != BackingContextKind.WORLD_BLOCK) {
            UniversalContainerTracker.reportUnattributableAction(QUARK, "Smart Deposit chest location unproved");
            return null;
        }
        return new QuarkSmartTransferActions(player, menu, chest, binding, target, commandMark, commandAtOpen);
    }

    private QuarkSmartTransferActions(ServerPlayer player, ChestMenu menu, ChestBlockEntity chest,
                                      PhysicalContainerLocationBinding binding, ContainerTarget target, long commandMark, boolean commandAtOpen) {
        this.player = player;
        inventory = player.getInventory();
        this.menu = menu;
        this.chest = chest;
        level = player.serverLevel();
        pos = chest.getBlockPos().immutable();
        this.binding = binding;
        this.target = target;
        this.commandMark = commandMark;
        this.commandAtOpen = commandAtOpen;
        expectedPlayer = copyCells(inventory);
        expectedChest = copyCells(chest);
        cursor = menu.getCarried().copy();
    }

    private static boolean live(ServerPlayer player) {
        return player.server != null && player.server.isSameThread() && !player.isRemoved() && !player.isSpectator()
                && NeoForgePlayerProvenance.isAdmittedPlayer(player)
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean current(ServerPlayer player, ChestMenu menu, ChestBlockEntity chest) {
        if (player.containerMenu != menu || chest.getClass() != ChestBlockEntity.class || chest.isRemoved()
                || chest.getLootTable() != null || chest.getLevel() != player.serverLevel()
                || !player.serverLevel().hasChunkAt(chest.getBlockPos())
                || player.serverLevel().getBlockEntity(chest.getBlockPos()) != chest) return false;
        var state = player.serverLevel().getBlockState(chest.getBlockPos());
        return state == chest.getBlockState() && state.is(Blocks.CHEST)
                && state.getValue(ChestBlock.TYPE) == ChestType.SINGLE && menu.stillValid(player);
    }

    private static boolean ownsMenuSlots(ChestMenu menu, ChestBlockEntity chest, Inventory player) {
        int chestCells = chest.getContainerSize();
        int playerCells = player.items.size();
        if (chestCells != 27 || playerCells != 36 || menu.slots.size() != chestCells + playerCells) return false;
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            Container backing = index < chestCells ? chest : player;
            int cell = index < chestCells ? index : (index - chestCells + Inventory.getSelectionSize()) % playerCells;
            if (slot.getClass() != Slot.class || slot.container != backing || slot.index != index
                    || slot.getSlotIndex() != cell) return false;
        }
        return true;
    }

    public void selected(Slot slot, AbstractContainerMenu actualMenu, IItemHandler handler, boolean nativeWrapper) {
        // Quark takes the first non-player slot, and its wrapper maps each placement back to a menu slot.
        Slot first = menu.slots.stream().filter(candidate -> candidate.container != inventory).findFirst().orElse(null);
        if (smartSeen || selected != null || actualMenu != menu || first != slot || slot == null
                || slot.getClass() != Slot.class || slot.container != chest || !nativeWrapper
                || !(handler instanceof InvWrapper wrapper) || wrapper.getInv() != chest || !wrapsMenu(wrapper, menu)
                || handler.getSlots() != expectedChest.size()) {
            refuse("Smart Deposit selected an unproved handler");
            return;
        }
        selected = handler;
    }

    private static boolean wrapsMenu(InvWrapper wrapper, ChestMenu menu) {
        // The exact Quark wrapper also retains the screen it consults for placement permission.
        try {
            Field screen = wrapper.getClass().getDeclaredField("container");
            return screen.getType() == AbstractContainerMenu.class && screen.trySetAccessible()
                    && screen.get(wrapper) == menu;
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return false;
        }
    }

    public void smartTransfer(Runnable original) {
        if (smartSeen || selected == null) refuse("Smart Deposit has no unique selected handler");
        smartSeen = true;
        smartOpen = true;
        try {
            original.run();
        } finally {
            smartOpen = false;
        }
    }

    public void source(Inventory actualInventory, int slot, ItemStack stack) {
        if (!smartOpen || refusal != null) return;
        if (accepted != 0 || actualInventory != inventory || slot != nextSource
                || slot >= inventory.items.size() || !unchanged() || !ItemStack.matches(expectedPlayer.get(slot), stack)) {
            refuse("Smart Deposit source slot changed or an insertion was unpaid");
            return;
        }
        nextSource++;
        sourceSlot = slot;
        offered = stack.copy();
        attempted = false;
    }

    public void insert(IItemHandler handler, ItemStack stack, boolean simulate, Supplier<ItemStack> original) {
        if (!smartOpen || refusal != null) {
            original.get();
            return;
        }
        if (attempted || handler != selected || sourceSlot < 0 || offered.isEmpty() || !ItemStack.matches(offered, stack)
                || !unchanged() || !stillBound()) {
            refuse("Smart Deposit insertion has no matching native source and destination");
            original.get();
            return;
        }
        attempted = true;
        ItemStack result = original.get();
        List<ItemStack> actualChest = copyCells(chest);
        if (simulate) {
            if (!unchanged() || !stillBound()) refuse("simulated Smart Deposit changed custody");
            return;
        }
        int count = offered.getCount() - result.getCount();
        if (count < 0
                || !ItemStack.matches(offered.copyWithCount(offered.getCount() - count), result)
                || !stillBound() || !matchesCells(inventory, expectedPlayer) || !ItemStack.matches(cursor, menu.getCarried())
                || !provesReceipt(actualChest, count)) {
            refuse("Smart Deposit insertion was not conserved at the native destination");
            return;
        }
        expectedChest = actualChest;
        accepted = count;
        remainder = result.copy();
    }

    private boolean provesReceipt(List<ItemStack> actual, int count) {
        int added = 0;
        boolean match = false;
        for (int i = 0; i < expectedChest.size(); i++) {
            ItemStack before = expectedChest.get(i);
            ItemStack after = actual.get(i);
            boolean matching = !before.isEmpty() && ItemStack.isSameItemSameComponents(before, offered);
            match |= matching;
            if (ItemStack.matches(before, after)) continue;
            if ((!before.isEmpty() && !matching) || !ItemStack.isSameItemSameComponents(after, offered)
                    || after.getCount() <= before.getCount()) return false;
            added += after.getCount() - before.getCount();
        }
        return added == count && (count == 0 || match);
    }

    public void pay(Inventory actualInventory, int slot, ItemStack actualRemainder, Runnable original) {
        if (!smartOpen || refusal != null) {
            original.run();
            return;
        }
        if (accepted <= 0 || actualInventory != inventory || slot != sourceSlot
                || !ItemStack.matches(actualRemainder, remainder) || !unchanged()) {
            refuse("Smart Deposit wrote a different source slot or remainder");
            original.run();
            return;
        }
        original.run();
        expectedPlayer.set(slot, remainder);
        if (!unchanged()) {
            refuse("Smart Deposit source write did not pay for the insertion");
            return;
        }
        paid.add(offered.copyWithCount(accepted));
        accepted = 0;
    }

    public void refuse(String detail) {
        if (refusal == null) refusal = detail;
    }

    public void finish() {
        record();
        // Quark changed the inventory outside the tracker: a stack still held on the mouse is kept, with fresh totals.
        UniversalContainerTracker.onCommittedPlayerInventoryMutation(player);
    }

    private void record() {
        if (!smartSeen && refusal == null) return;
        if (commandAtOpen || CommandPresence.inCommand() || CommandEntryCount.count() != commandMark) {
            refuse("command during Quark Smart Deposit");
        }
        if (accepted != 0 || nextSource != inventory.items.size() || !unchanged() || !stillBound()
                || AdapterFailSafe.countedOnThisThread(AdapterKey.QUARK) != hookMark) {
            refuse("Smart Deposit ended with unproved movement or an invalid binding");
        }
        if (refusal != null) {
            UniversalContainerTracker.reportUnattributableAction(QUARK, refusal);
            return;
        }
        EventTrailManager manager = EventTrailManager.getInstance();
        if (paid.isEmpty() || !manager.admitCapture()) return;
        long id = NEXT_ACTION.incrementAndGet();
        if (id <= 0) return;
        var evidence = paid.stream().map(stack -> new InventoryTransactionEvidence(when, player.getUUID(),
                player.getGameProfile().getName(), false, id, 1L, TransactionDirection.DEPOSIT,
                InventoryItemIdentity.of(stack), stack.getCount(), target, PROVIDER,
                EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE)).toList();
        UniversalContainerTracker.publishAction(evidence, true, ContainerTransactionRecordingPolicy::enabled,
                manager.canAcceptAuditWrite(), manager::tryLogAll);
    }

    private boolean stillBound() {
        return live(player) && player.serverLevel() == level && player.getInventory() == inventory
                && pos.equals(chest.getBlockPos()) && ownsMenuSlots(menu, chest, inventory) && binding.currentTarget().filter(target::equals).isPresent();
    }

    private boolean unchanged() {
        return ItemStack.matches(cursor, menu.getCarried())
                && matchesCells(inventory, expectedPlayer) && matchesCells(chest, expectedChest);
    }

    private static List<ItemStack> copyCells(Container container) {
        List<ItemStack> result = new ArrayList<>(container.getContainerSize());
        for (int slot = 0; slot < container.getContainerSize(); slot++) result.add(container.getItem(slot).copy());
        return result;
    }

    private static boolean matchesCells(Container container, List<ItemStack> expected) {
        if (container.getContainerSize() != expected.size()) return false;
        for (int slot = 0; slot < expected.size(); slot++) {
            if (!ItemStack.matches(container.getItem(slot), expected.get(slot))) return false;
        }
        return true;
    }
}
