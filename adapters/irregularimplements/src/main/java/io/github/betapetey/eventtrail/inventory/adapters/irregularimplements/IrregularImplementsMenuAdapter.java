package io.github.betapetey.eventtrail.inventory.adapters.irregularimplements;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Records player clicks in the Irregular Implements Ender Mailbox at the opened block. The backing key
 * identifies the opener's letter store by UUID, which stays the same across mailbox blocks.
 *
 * <p>Each call proves the exact menu, its container and opener, the live mailbox block, and the slots by
 * container identity. This covers the Ender Mailbox screen. Sending a letter through an Ender Letter is
 * outside that screen. The adapter uses the public members observed in Irregular Implements 1.12.2 build 292.</p>
 */
public final class IrregularImplementsMenuAdapter implements MenuTransactionAdapter {
    private static final String MENU_CLASS =
            "dev.aaronhowser.mods.irregular_implements.menu.ender_mailbox.EnderMailboxMenu";
    private static final String CONTAINER_CLASS =
            "dev.aaronhowser.mods.irregular_implements.handler.ender_letter.EnderMailboxContainer";
    private static final String BLOCK_CLASS =
            "dev.aaronhowser.mods.irregular_implements.block.EnderMailboxBlock";
    private static final String MOD_ID = "irregular_implements";
    private static final int MAILBOX_SLOTS = 9;
    private static final int PLAYER_SLOTS = 36;

    public IrregularImplementsMenuAdapter() {
    }

    @Override public String adapterId() { return "irregular_implements-ender-mailbox"; }
    @Override public boolean exact() { return true; }
    @Override public boolean usesHandlerBackedView() { return true; }
    @Override public boolean usesIndependentBackingTarget() { return true; }
    @Override public ObservationStrategy observationStrategy() { return ObservationStrategy.ACTION_SCOPED_PHYSICAL; }

    @Override
    public AdapterMatch match(MenuAdapterContext context) {
        if (!isMailboxMenu(context)) return AdapterMatch.NO_MATCH;
        return current(context).isPresent() ? AdapterMatch.SUPPORTED : AdapterMatch.AMBIGUOUS;
    }

    @Override
    public Optional<ContainerTarget> resolveMenuBackingTarget(MenuAdapterContext context) {
        return current(context).map(IrregularImplementsMenuAdapter::target);
    }

    @Override
    public Optional<MenuAccessTarget> resolveContainerAccessTarget(MenuAdapterContext context) {
        return current(context).map(anchor -> new MenuAccessTarget(target(anchor), anchor.blockId().toString()));
    }

    @Override
    public Optional<MenuPhysicalBacking.Description> describePhysicalBacking(MenuAdapterContext context) {
        return current(context).flatMap(anchor -> {
            Container mailbox = anchor.container();
            Container playerInventory = context.player().getInventory();
            List<Slot> menuSlots = context.menu().slots;
            List<MenuPhysicalBacking.DeclaredSlot> declared = new ArrayList<>(menuSlots.size());
            for (int index = 0; index < menuSlots.size(); index++) {
                Slot slot = menuSlots.get(index);
                if (slot == null) return Optional.empty();
                boolean storage = slot.container == mailbox;
                if (!storage && slot.container != playerInventory) return Optional.empty();
                int cell = slot.getContainerSlot();
                if (cell < 0 || cell >= (storage ? MAILBOX_SLOTS : PLAYER_SLOTS)) return Optional.empty();
                Optional<MenuSlotAccess> access = storage
                        ? Optional.of(new MenuSlotAccess(mailbox, cell, () -> mailbox.getItem(cell)))
                        : Optional.empty();
                declared.add(new MenuPhysicalBacking.DeclaredSlot(index, slot,
                        storage ? InventorySlotRole.STORAGE : InventorySlotRole.PLAYER, access));
            }
            return Optional.of(new MenuPhysicalBacking.Description(mailbox,
                    List.of(new MenuPhysicalBacking.Backing(mailbox, MAILBOX_SLOTS, mailbox::getItem)), declared, true));
        });
    }

    @Override
    public InventorySlotRole classifySlot(MenuAdapterContext context, int menuSlotIndex, Slot slot) {
        if (context == null || context.player() == null || slot == null || slot.container == null) {
            return InventorySlotRole.UNKNOWN;
        }
        if (slot.container == context.player().getInventory()) return InventorySlotRole.PLAYER;
        return current(context).filter(anchor -> slot.container == anchor.container()).isPresent()
                ? InventorySlotRole.STORAGE : InventorySlotRole.UNKNOWN;
    }

    /** Identifies the exact menu so a broken mailbox chain still blocks generic fallback. */
    private static boolean isMailboxMenu(MenuAdapterContext context) {
        return context != null && context.menu() != null && context.menu().getClass().getName().equals(MENU_CLASS);
    }

    /** Proves one opener, store, loaded block and slot layout for the current action. */
    private static Optional<Anchor> current(MenuAdapterContext context) {
        if (context == null || context.player() == null || context.menu() == null) return Optional.empty();
        ServerPlayer player = context.player();
        if (EventTrailEventHandler.isFakePlayer(player) || player.isSpectator() || player.isRemoved()
                || player.containerMenu != context.menu() || !isMailboxMenu(context)) return Optional.empty();
        try {
            Object candidate = read(context.menu(), "getEnderMailboxContainer", "()Lnet/minecraft/world/Container;");
            if (!(candidate instanceof Container mailbox) || !mailbox.getClass().getName().equals(CONTAINER_CLASS)
                    || read(mailbox, "getPlayer", "()Lnet/minecraft/world/entity/player/Player;") != player
                    || read(mailbox, "getInventory",
                            "()Ldev/aaronhowser/mods/irregular_implements/handler/ender_letter/EnderMailboxInventory;")
                            == null) return Optional.empty();
            Object position = read(mailbox, "getBlockPos", "()Lnet/minecraft/core/BlockPos;");
            Level level = player.level();
            if (!(position instanceof BlockPos pos) || level == null || !level.hasChunkAt(pos)) return Optional.empty();
            Block block = level.getBlockState(pos).getBlock();
            if (!block.getClass().getName().equals(BLOCK_CLASS)) return Optional.empty();
            ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(block);
            if (blockId == null || !MOD_ID.equals(blockId.getNamespace())
                    || mailbox.getContainerSize() != MAILBOX_SLOTS
                    || !hasExactSlots(context.menu().slots, mailbox, player.getInventory())) return Optional.empty();
            return Optional.of(new Anchor(player, level, mailbox, pos.immutable(), block, blockId));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            AdapterFailSafe.report(AdapterKey.IRREGULAR_IMPLEMENTS, "adapter:IrregularImplementsMenuAdapter.current", failure);
            return Optional.empty();
        }
    }

    /** Proves coverage of all nine letter slots and rejects foreign, duplicate or out-of-range cells. */
    private static boolean hasExactSlots(List<Slot> slots, Container mailbox, Container playerInventory) {
        if (playerInventory == null) return false;
        int mailboxCells = 0;
        long playerCells = 0;
        for (Slot slot : slots) {
            if (slot == null) return false;
            int cell = slot.getContainerSlot();
            if (slot.container == mailbox) {
                if (cell < 0 || cell >= MAILBOX_SLOTS) return false;
                int bit = 1 << cell;
                if ((mailboxCells & bit) != 0) return false;
                mailboxCells |= bit;
            } else if (slot.container == playerInventory) {
                if (cell < 0 || cell >= PLAYER_SLOTS) return false;
                long bit = 1L << cell;
                if ((playerCells & bit) != 0) return false;
                playerCells |= bit;
            } else {
                return false;
            }
        }
        return mailboxCells == (1 << MAILBOX_SLOTS) - 1 && playerCells != 0;
    }

    /** Reads only a public instance getter with the exact zero-argument JVM descriptor. */
    private static Object read(Object receiver, String name, String descriptor) throws ReflectiveOperationException {
        Class<?> owner = receiver.getClass();
        Method getter;
        try {
            getter = owner.getMethod(name);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, failure);
        }
        if (Modifier.isStatic(getter.getModifiers()) || !descriptor.equals("()" + getter.getReturnType().descriptorString())) {
            throw MissingAdapterMemberException.missing(owner.getName(), name, descriptor, null);
        }
        try {
            return getter.invoke(receiver);
        } catch (IllegalAccessException failure) {
            throw MissingAdapterMemberException.inaccessible(owner.getName(), name, descriptor, failure);
        }
    }

    /** Locates the access at the mailbox and keys the durable backing to the proven opener. */
    private static ContainerTarget target(Anchor anchor) {
        return ContainerTarget.block(anchor.level().dimension().location().toString(), anchor.position(),
                DisplayNameResolver.blockDisplayName(anchor.block()), BackingContextKind.PLAYER_BOUND,
                MOD_ID + ":ender_mailbox:" + anchor.player().getUUID());
    }

    private record Anchor(ServerPlayer player, Level level, Container container, BlockPos position, Block block,
                          ResourceLocation blockId) {
    }
}
