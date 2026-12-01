package io.github.betapetey.eventtrail.inventory.adapters.apothicenchanting;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;

/** A fresh proof of the library block and the three slots owned by its menu. */
record ApothicEnchantingBinding(ServerPlayer player, AbstractContainerMenu menu, SimpleContainer io,
                                BlockEntity tile, ServerLevel level, BlockPos pos, GameType openingMode) {
    private static final String LIBRARY_MENU = "dev.shadowsoffire.apothic_enchanting.library.EnchLibraryContainer";
    private static final String LIBRARY_TILE = "dev.shadowsoffire.apothic_enchanting.library.EnchLibraryTile";
    private static final String BLOCK_ENTITY_MENU = "dev.shadowsoffire.placebo.menu.BlockEntityMenu";
    private static final String BACKING_NAMESPACE = "apothicenchanting:1.6.4:library:";

    static boolean isLibraryMenu(AbstractContainerMenu menu) {
        return menu != null && menu.getClass().getName().equals(LIBRARY_MENU);
    }

    static boolean isLibraryMenuFamily(AbstractContainerMenu menu) {
        return menu != null && namedSuperclass(menu.getClass(), LIBRARY_MENU) != null;
    }

    static ApothicEnchantingBinding bind(MenuAdapterContext context) {
        if (context == null || context.menu() == null || !human(context.player())) return null;
        ServerPlayer player = context.player();
        AbstractContainerMenu menu = context.menu();
        if (player.containerMenu != menu || !isLibraryMenu(menu)
                || !AdapterFailSafe.active(AdapterKey.APOTHIC_ENCHANTING)) return null;

        SimpleContainer io = menuSlots(menu, player.getInventory());
        if (io == null) return null;
        Class<?> declaringClass = namedSuperclass(menu.getClass(), BLOCK_ENTITY_MENU);
        if (declaringClass == null) return null;
        Object position = readField(declaringClass, menu, "pos", BlockPos.class, "Lnet/minecraft/core/BlockPos;");
        Object block = readField(declaringClass, menu, "tile", BlockEntity.class,
                "Lnet/minecraft/world/level/block/entity/BlockEntity;");
        ServerLevel level = player.serverLevel();
        if (!(position instanceof BlockPos pos) || !(block instanceof BlockEntity tile)
                || namedSuperclass(tile.getClass(), LIBRARY_TILE) == null
                || !pos.equals(tile.getBlockPos()) || tile.isRemoved() || tile.getLevel() != level
                || !level.hasChunkAt(pos) || level.getBlockEntity(pos) != tile
                || !(player.distanceToSqr(pos.getX(), pos.getY(), pos.getZ()) < 256.0)
                || !stationary(level, pos)) return null;

        return new ApothicEnchantingBinding(player, menu, io, tile, level, pos.immutable(),
                player.gameMode.getGameModeForPlayer());
    }

    static boolean human(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player) && !player.isSpectator()
                && !player.isRemoved() && player.getServer() != null
                && player.getServer().isSameThread() && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static SimpleContainer menuSlots(AbstractContainerMenu menu, Inventory inventory) {
        if (menu.slots.size() != 39) return null;
        Slot deposit = menu.getSlot(0);
        if (deposit == null || !(deposit.container instanceof SimpleContainer io)
                || io.getContainerSize() != 3) return null;

        for (int index = 0; index < 3; index++) {
            Slot slot = menu.getSlot(index);
            if (slot == null || slot.index != index || slot.container != io || slot.getContainerSlot() != index
                    || !slot.getClass().getName().equals(LIBRARY_MENU + "$" + (index + 1))) return null;
        }
        for (int index = 3; index < 39; index++) {
            if (!isPlayerSlot(inventory, index, menu.getSlot(index))) return null;
        }
        return io;
    }

    static boolean isPlayerSlot(Inventory inventory, int index, Slot slot) {
        return index >= 3 && index < 39 && slot != null && slot.getClass() == Slot.class && slot.index == index
                && slot.container == inventory && slot.getContainerSlot() == (index < 30 ? index + 6 : index - 30);
    }

    boolean current() {
        var actual = ApothicEnchantingMenuAdapter.current(new MenuAdapterContext(menu, player, false)).orElse(null);
        return actual != null && actual.menu == menu && actual.tile == tile && actual.io == io
                && actual.level == level && actual.pos.equals(pos) && actual.openingMode == openingMode;
    }

    ContainerTarget target() {
        String dimension = level.dimension().location().toString();
        return new ContainerTarget(dimension, pos.getX(), pos.getY(), pos.getZ(), "Enchantment Library",
                AccessKind.PHYSICAL, BackingContextKind.WORLD_BLOCK,
                BACKING_NAMESPACE + dimension + ":" + pos.getX() + ":" + pos.getY() + ":" + pos.getZ());
    }

    String targetId() {
        return BuiltInRegistries.BLOCK.getKey(tile.getBlockState().getBlock()).toString();
    }

    private static boolean stationary(ServerLevel level, BlockPos pos) {
        return AuditBlockLocations.capture(level, pos).filter(frame -> !frame.moving() && frame.isCurrent()
                && frame.currentLocation().filter(location -> location.position().equals(pos)).isPresent()).isPresent();
    }

    private static Class<?> namedSuperclass(Class<?> actual, String name) {
        for (Class<?> type = actual; type != null; type = type.getSuperclass()) {
            if (type.getName().equals(name)) return type;
        }
        return null;
    }

    private static Object readField(Class<?> declaringClass, AbstractContainerMenu menu, String name,
                                    Class<?> expectedType, String descriptor) {
        try {
            var field = declaringClass.getDeclaredField(name);
            if (field.getType() != expectedType || Modifier.isStatic(field.getModifiers())) {
                throw MissingAdapterMemberException.missing(BLOCK_ENTITY_MENU, name, descriptor, null);
            }
            field.setAccessible(true);
            return field.get(menu);
        } catch (NoSuchFieldException failure) {
            throw MissingAdapterMemberException.missing(BLOCK_ENTITY_MENU, name, descriptor, failure);
        } catch (IllegalAccessException | InaccessibleObjectException | SecurityException failure) {
            throw MissingAdapterMemberException.inaccessible(BLOCK_ENTITY_MENU, name, descriptor, failure);
        }
    }
}
