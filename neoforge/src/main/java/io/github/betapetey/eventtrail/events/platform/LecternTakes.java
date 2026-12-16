package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.LecternMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Watches the one vanilla or SecurityCraft Reinforced Lectern holding the book displayed in the player's menu.
 * The exact vanilla LecternMenu and the named mod lectern menus are admitted. The existing direct-store writer
 * handles the withdrawal when the button scope closes. A page turn leaves the store at NO_CHANGE.
 * A refused claim, an unreadable store and a failure are counted in the direct-store counts, as
 * DirectStoreActions.begin counts them. An unreadable store is counted, not warned.
 */
final class LecternTakes {
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);

    private LecternTakes() {
    }

    /** The two mod lectern screens the Owner named (2:14 PM 12-05), each matched by its exact class name. */
    static final List<String> MOD_LECTERN_SCREENS = List.of(
            "net.mehvahdjukaar.amendments.common.LecternEditMenu",
            "io.github.mortuusars.scholar.menu.LecternSpreadMenu");

    private static final String REINFORCED_LECTERN_MENU = "net.geforcemods.securitycraft.inventory.ReinforcedLecternMenu";
    private static final String REINFORCED_LECTERN = "net.geforcemods.securitycraft.blockentities.ReinforcedLecternBlockEntity";

    static boolean namedModLecternScreen(Object menu) {
        if (menu instanceof LecternMenu && MOD_LECTERN_SCREENS.contains(menu.getClass().getName())) return true;
        return menu instanceof LecternMenu && REINFORCED_LECTERN_MENU.equals(menu.getClass().getName());
    }

    static String refusal(boolean ownMenu, GameType mode, boolean exactInventory, boolean bookPresent) {
        if (!ownMenu) return "menu";
        if (!CreativeStoreMoves.admitsMode(mode)) return "mode";
        if (!exactInventory) return "inventory";
        if (!bookPresent) return "book";
        return null;
    }

    static int radius(double interactionRange) {
        return (int) Math.ceil(interactionRange + 4.0) + 3;
    }

    static LecternBlockEntity onlyLecternHolding(ItemStack book, Object level, Iterable<?> candidates) {
        if (book.isEmpty()) return null;
        LecternBlockEntity match = null;
        for (Object candidate : candidates) {
            if (!(candidate instanceof LecternBlockEntity lectern)) continue;
            Class<?> type = lectern.getClass();
            if (type != LecternBlockEntity.class && !REINFORCED_LECTERN.equals(type.getName())) continue;
            if (lectern.isRemoved() || lectern.getLevel() != level || lectern.getBook() != book) continue;
            if (match != null) return null;
            match = lectern;
        }
        return match;
    }

    static DirectStoreActions.Watch begin(ServerPlayer player, LecternMenu menu) {
        try {
            if (player == null || menu == null || (menu.getClass() != LecternMenu.class && !namedModLecternScreen(menu))) return null;
            GameType mode = player.gameMode.getGameModeForPlayer();
            Inventory inventory = player.getInventory();
            ItemStack book = menu.getBook();
            boolean exactInventory = inventory != null && inventory.getClass() == Inventory.class
                    && inventory.getContainerSize() == DirectStoreActions.PLAYER_SLOTS;
            if (refusal(player.containerMenu == menu, mode, exactInventory, !book.isEmpty()) != null) return null;

            double interactionRange = player.blockInteractionRange();
            int r = radius(interactionRange);
            if (!Double.isFinite(interactionRange) || interactionRange < 0 || r < 0 || r > 16) return null;
            ServerLevel level = player.serverLevel();
            List<BlockEntity> candidates = loadedCandidates(level, player.blockPosition(), r);
            LecternBlockEntity lectern = onlyLecternHolding(book, level, candidates);
            if (lectern == null) return null;

            return watchLectern(player, level, menu, lectern, mode, inventory);
        } catch (Throwable failure) {
            DirectStoreActions.count(DirectStoreActions.Refusal.FAILED);
            warn("begin", failure);
            return null;
        }
    }

    /**
     * From the claim on (FU-398): as DirectStoreActions.begin, a refused claim is counted CLAIMED and an
     * unreadable store or inventory UNREADABLE; null on either, the claim ended. Any other failure propagates to
     * begin, which counts it FAILED. Only begin calls it: it opens a watch without begin's proofs.
     */
    static DirectStoreActions.Watch watchLectern(ServerPlayer player, ServerLevel level, LecternMenu menu,
            LecternBlockEntity lectern, GameType mode, Inventory inventory) {
        BlockPos pos = lectern.getBlockPos().immutable();
        DirectStoreClaims.Watch claims = DirectStoreClaims.beginWatch(new PlayerActionScopeFrame.Key(level, pos), null);
        if (claims == null) {
            DirectStoreActions.count(DirectStoreActions.Refusal.CLAIMED);
            return null;
        }
        boolean handedOff = false;
        try {
            var layout = DirectStoreSources.cachedLayout(lectern.getClass(), BlockEntity.class);
            if (layout.refused()) return null;
            var before = DirectStoreSources.read(lectern, layout);
            var playerBefore = DirectStoreActions.playerTotals(inventory);
            BlockState state = level.getBlockState(pos);
            ContainerTarget nativeTarget = ContainerTarget.block(level.dimension().location().toString(),
                    pos, state.getBlock().getName().getString(), BackingContextKind.WORLD_BLOCK,
                    level.dimension().location() + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
            var location = PhysicalContainerLocationBinding.capture(level, nativeTarget, List.of(lectern), () -> true);
            if (location.isEmpty()) return null;

            var watch = new DirectStoreActions.Watch(claims, player, level, pos, lectern, state.getBlock(), mode,
                    inventory, menu, menu.getCarried().copy(), layout, before, playerBefore, ItemStack.EMPTY,
                    location.get(), pos, null, nativeTarget, false);
            handedOff = true;
            return watch;
        } catch (DirectStoreSources.Unreadable unreadable) {
            DirectStoreActions.count(DirectStoreActions.Refusal.UNREADABLE);
            return null;
        } finally {
            if (!handedOff) DirectStoreClaims.endWatch(claims);
        }
    }

    private static List<BlockEntity> loadedCandidates(ServerLevel level, BlockPos center, int radius) {
        var chunks = level.getChunkSource();
        int minChunkX = (center.getX() - radius) >> 4;
        int maxChunkX = (center.getX() + radius) >> 4;
        int minChunkZ = (center.getZ() - radius) >> 4;
        int maxChunkZ = (center.getZ() + radius) >> 4;
        List<BlockEntity> candidates = new ArrayList<>();
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                LevelChunk chunk = chunks.getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                for (BlockEntity entity : chunk.getBlockEntities().values()) {
                    BlockPos pos = entity.getBlockPos();
                    if (Math.abs(pos.getX() - center.getX()) <= radius
                            && Math.abs(pos.getY() - center.getY()) <= radius
                            && Math.abs(pos.getZ() - center.getZ()) <= radius) {
                        candidates.add(entity);
                    }
                }
            }
        }
        return candidates;
    }

    private static void warn(String site, Throwable failure) {
        try {
            FAILURES.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "[EVENTTRAIL_LECTERN_TAKE] {} failed ({}); the lectern withdrawal was not recorded; "
                            + "suppressed {} such failure(s) since the last warning", site,
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (Throwable ignored) {
            // A warning must never affect the game's call.
        }
    }
}
