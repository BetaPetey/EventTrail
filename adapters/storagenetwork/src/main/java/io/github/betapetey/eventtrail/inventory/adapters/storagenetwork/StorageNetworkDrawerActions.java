package io.github.betapetey.eventtrail.inventory.adapters.storagenetwork;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.MissingAdapterMemberException;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.events.EventTrailEventHandler;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Records the stack handed over by a Simple Storage Network drawer's own left-click listener. */
public final class StorageNetworkDrawerActions {
    public static final String DRAWER_BLOCK = "com.lothrazar.storagenetwork.block.drawer.BlockDrawer";
    public static final String TILE_DRAWER = "com.lothrazar.storagenetwork.block.drawer.TileDrawer";
    public static final String TILE_MAIN = "com.lothrazar.storagenetwork.block.main.TileMain";
    public static final String BACKING_NAMESPACE = "storagenetwork:1.13.2:network:";

    /**
     * The classes whose block positions this adapter records itself; GF-DIRECTSTORE, when it lands, refuses these
     * positions.
     */
    public static final Set<String> OWNED_CLASS_NAMES = Set.of(DRAWER_BLOCK);

    private static final ThreadLocal<Scope> SCOPE = new ThreadLocal<>();
    private static final AtomicLong NEXT_SCOPE = new AtomicLong();
    private static final String PROVIDER = "storagenetwork-drawer-1.13.2";
    private static final RateLimitedDiagnosticGate NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);

    private StorageNetworkDrawerActions() {}

    public static Scope beginClick(PlayerInteractEvent.LeftClickBlock event) {
        Scope previous = SCOPE.get();
        if (previous != null) {
            previous.valid = false;
            return null;
        }
        try {
            if (event == null || !(event.getEntity() instanceof ServerPlayer player)
                    || !(event.getLevel() instanceof ServerLevel level) || level != player.serverLevel()) return null;
            BlockPos pos = event.getPos();
            if (pos == null || !level.hasChunkAt(pos) || !isDrawer(level.getBlockState(pos))
                    || CommandPresence.inCommand() || !eligible(player)
                    || !player.canInteractWithBlock(pos, 1.0)) return null;
            var frame = AuditBlockLocations.capture(level, pos);
            if (frame.isEmpty() || !frame.get().isCurrent()
                    || !EventTrailManager.getInstance().admitCapture()) return null;
            long id = NEXT_SCOPE.incrementAndGet();
            if (id <= 0) return null;
            Scope scope = new Scope(player, level, pos.immutable(), frame.get(), id);
            SCOPE.set(scope);
            return scope;
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            failed("adapter:StorageNetworkDrawerActions.beginClick", failure);
            return null;
        }
    }

    public static void finishClick(Scope scope, boolean completed) {
        if (scope == null) return;
        try {
            if (SCOPE.get() != scope || !completed || !scope.valid || scope.handed == null || scope.ownerKey == null
                    || CommandPresence.inCommand() || !enabled(scope.player)
                    || scope.player.serverLevel() != scope.level) return;
            BlockState state = scope.level.getBlockState(scope.pos);
            if (!isDrawer(state)
                    || !ContainerTransactionRecordingPolicy.enabled(TransactionDirection.WITHDRAWAL)) return;
            var located = scope.frame.currentLocation();
            if (located.isEmpty() || scope.player.gameMode.getGameModeForPlayer() != scope.openingMode) return;
            var location = located.get();
            String label = state.isAir() ? "" : state.getBlock().getName().getString();
            ContainerTarget target = ContainerTarget.block(location.dimensionId().toString(), location.position(),
                    label.isBlank() ? AdapterKey.STORAGE_NETWORK.displayName() : label,
                    BackingContextKind.NETWORK, scope.ownerKey);

            EventTrailManager manager = EventTrailManager.getInstance();
            boolean stored = ActionRecordBatch.collect(manager::tryLogAll, batch -> {
                var evidence = new InventoryTransactionEvidence(scope.when, scope.player.getUUID(),
                        scope.player.getGameProfile().getName(), false, scope.id, 1L, TransactionDirection.WITHDRAWAL,
                        InventoryItemIdentity.of(scope.handed), scope.handed.getCount(), target, PROVIDER,
                        EvidenceKind.AUTHORITATIVE_MOD_OPERATION, InventorySlotRole.STORAGE);
                batch.addAll(InventoryTransactionNormalizer.toAuditRecords(evidence, manager.canAcceptAuditWrite()));
            });
            if (!stored) actionNotRecorded(new IllegalStateException("Drawer withdrawal batch refused"));
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            actionNotRecorded(failure);
        } finally {
            scope.valid = false;
            if (SCOPE.get() == scope) SCOPE.remove();
        }
    }

    public static void handOver(Player player, ItemStack stack, Runnable call) {
        Scope scope = SCOPE.get();
        ItemStack before = null;
        String ownerKey = null;
        if (scope != null && scope.valid) {
            String site = "adapter:StorageNetworkDrawerActions.handOver";
            try {
                if (scope.handOverSeen || player != scope.player || stack == null || stack.isEmpty()) {
                    scope.valid = false;
                } else {
                    scope.handOverSeen = true;
                    // The inventory can shrink the mod's stack before the listener returns.
                    before = stack.copy();
                    site = "adapter:StorageNetworkDrawerActions.handOver.owner";
                    ownerKey = readOwner(scope);
                }
            } catch (RuntimeException | LinkageError | StackOverflowError failure) {
                scope.valid = false;
                failed(site, failure);
            }
        }

        boolean completed = false;
        try {
            call.run();
            completed = true;
        } finally {
            if (!completed && scope != null) scope.valid = false;
        }
        if (scope != null && scope.valid && before != null && ownerKey != null) {
            scope.handed = before;
            scope.ownerKey = ownerKey;
        }
    }

    private static String readOwner(Scope scope) {
        var drawer = scope.level.getBlockEntity(scope.pos);
        if (drawer == null || !drawer.getClass().getName().equals(TILE_DRAWER)) {
            throw new IllegalStateException("Clicked drawer does not have a TileDrawer block entity");
        }
        // The extraction has already resolved and, if necessary, adopted the main it used.
        Object main = invoke(drawer, "getMain", "Lcom/lothrazar/storagenetwork/api/DimPos;");
        if (main == null) throw new IllegalStateException("Drawer has no network main");

        String mainDimension = (String) invoke(main, "getDimension", "Ljava/lang/String;");
        BlockPos mainPos = (BlockPos) invoke(main, "getBlockPos", "Lnet/minecraft/core/BlockPos;");
        if (mainPos == null) throw new IllegalStateException("Drawer network main has no position");
        String dimension = scope.level.dimension().location().toString();
        if (mainDimension != null && !mainDimension.isEmpty() && !mainDimension.equals(dimension)) {
            throw new IllegalStateException("Drawer network main is in another dimension");
        }
        if (!scope.level.hasChunkAt(mainPos)) {
            throw new IllegalStateException("Drawer network main is in an unloaded chunk");
        }
        var owner = scope.level.getBlockEntity(mainPos);
        if (owner == null || !owner.getClass().getName().equals(TILE_MAIN)) {
            throw new IllegalStateException("Drawer network main position does not hold a TileMain");
        }
        return BACKING_NAMESPACE + dimension + ":" + mainPos.getX() + ":" + mainPos.getY() + ":" + mainPos.getZ();
    }

    private static Object invoke(Object receiver, String name, String resultDescriptor) {
        Class<?> type = receiver.getClass();
        String owner = type.getName();
        String descriptor = "()" + resultDescriptor;
        try {
            Method method = type.getMethod(name);
            if (Modifier.isStatic(method.getModifiers())
                    || !method.getReturnType().descriptorString().equals(resultDescriptor)) {
                throw MissingAdapterMemberException.missing(owner, name, descriptor, null);
            }
            return method.invoke(receiver);
        } catch (NoSuchMethodException failure) {
            throw MissingAdapterMemberException.missing(owner, name, descriptor, failure);
        } catch (IllegalAccessException | SecurityException failure) {
            throw MissingAdapterMemberException.inaccessible(owner, name, descriptor, failure);
        } catch (InvocationTargetException failure) {
            throw new IllegalStateException(owner + "#" + name + " failed: "
                    + EventTrailDiagnostics.safeFailureSummary(failure.getCause()));
        }
    }

    private static boolean isDrawer(BlockState state) {
        return state.getBlock().getClass().getName().equals(DRAWER_BLOCK);
    }

    private static boolean eligible(ServerPlayer player) {
        return player != null && !EventTrailEventHandler.isFakePlayer(player)
                && player.server != null && player.server.isSameThread() && !player.isRemoved()
                && !player.isSpectator()
                && player.serverLevel().getEntity(player.getUUID()) == player;
    }

    private static boolean enabled(ServerPlayer player) {
        return eligible(player) && EventTrailManager.getInstance().admitCapture();
    }

    private static void failed(String site, Throwable failure) {
        AdapterFailSafe.report(AdapterKey.STORAGE_NETWORK, site, failure);
    }

    private static void actionNotRecorded(Throwable failure) {
        failed("adapter:StorageNetworkDrawerActions.finishClick", failure);
        try {
            NOT_RECORDED.acquire().ifPresent(emission -> LogManager.getLogger("eventtrail").warn(
                    "Could not record a Simple Storage Network drawer withdrawal ({}); none of its rows was written; "
                            + "suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (RuntimeException | LinkageError | StackOverflowError ignored) {
            // A warning must never affect the mod's interaction outcome.
        }
    }

    public static final class Scope {
        private final ServerPlayer player;
        private final GameType openingMode;
        private final ServerLevel level;
        private final BlockPos pos;
        private final AuditBlockLocations.Frame frame;
        private final long when = System.currentTimeMillis();
        private final long id;
        private boolean valid = true;
        private boolean handOverSeen;
        private ItemStack handed;
        private String ownerKey;

        private Scope(ServerPlayer player, ServerLevel level, BlockPos pos, AuditBlockLocations.Frame frame, long id) {
            this.player = player;
            this.openingMode = player.gameMode.getGameModeForPlayer();
            this.level = level;
            this.pos = pos;
            this.frame = frame;
            this.id = id;
        }
    }
}
