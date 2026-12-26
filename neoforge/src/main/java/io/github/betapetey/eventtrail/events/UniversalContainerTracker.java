package io.github.betapetey.eventtrail.events;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.EventTrailIds;
import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.audit.ActionRecordBatch;
import io.github.betapetey.eventtrail.audit.AuditRecord;
import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterFamilyMisses;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.ItemsNotTrackedOpens;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.adapters.hooks.OpenActionAbort;
import io.github.betapetey.eventtrail.inventory.adapters.HeldItemHandlerMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.OtherPlayerStoreMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.PlayerEnderChestRemoteMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.StandardPhysicalMenuAdapter;
import io.github.betapetey.eventtrail.inventory.core.EnderIoConduitStore;
import io.github.betapetey.eventtrail.inventory.core.EntityBackingGuard;
import io.github.betapetey.eventtrail.inventory.core.OwnedBackingProof;
import io.github.betapetey.eventtrail.inventory.adapters.VanillaEnderChestMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2MachineMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.waystones.WaystoneModifierMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.ae2.Ae2WtlibMenuAdapter;
import io.github.betapetey.eventtrail.inventory.action.AuthoritativeTransactionCollector;
import io.github.betapetey.eventtrail.inventory.action.HeldBackingStacks;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionCorrelator;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryActionRolePolicy;
import io.github.betapetey.eventtrail.inventory.action.PhysicalInventoryRoleResolver;
import io.github.betapetey.eventtrail.inventory.action.WorldGridCraft;
import io.github.betapetey.eventtrail.inventory.access.AccessPointTargets;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessPayloadCodec;
import io.github.betapetey.eventtrail.inventory.access.ContainerAccessTargetSnapshot;
import io.github.betapetey.eventtrail.inventory.access.neoforge.NeoForgeContainerAccessAuditBridge;
import io.github.betapetey.eventtrail.inventory.core.ContainerTarget;
import io.github.betapetey.eventtrail.inventory.core.BackingContextKind;
import io.github.betapetey.eventtrail.inventory.action.ItemShellContents;
import io.github.betapetey.eventtrail.inventory.action.ItemShellContents.StashShell;
import io.github.betapetey.eventtrail.inventory.core.DrawerScreen;
import io.github.betapetey.eventtrail.inventory.core.EvidenceKind;
import io.github.betapetey.eventtrail.inventory.core.FramingTableScreen;
import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.inventory.core.InventorySlotRole;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionEvidence;
import io.github.betapetey.eventtrail.inventory.core.InventoryTransactionNormalizer;
import io.github.betapetey.eventtrail.inventory.core.NamedMachineStores;
import io.github.betapetey.eventtrail.inventory.core.RefinedStorageAutocrafterManager;
import io.github.betapetey.eventtrail.inventory.core.SecurityCraftOwnedScreens;
import io.github.betapetey.eventtrail.inventory.core.TackleBoxScreen;
import io.github.betapetey.eventtrail.inventory.core.TransactionDirection;
import io.github.betapetey.eventtrail.inventory.core.DraconicOwnedMachines;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismMenuAdapter;
import io.github.betapetey.eventtrail.inventory.adapters.mekanism.MekanismQioMenuAdapter;
import io.github.betapetey.eventtrail.inventory.core.WholeMenuPhysicalTargetResolver;
import io.github.betapetey.eventtrail.inventory.core.PhysicalContainerLocationBinding;
import io.github.betapetey.eventtrail.inventory.core.AccessKind;
import io.github.betapetey.eventtrail.inventory.moving.MovingStorageEpoch;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import io.github.betapetey.eventtrail.events.platform.CommandPresence;
import io.github.betapetey.eventtrail.events.platform.DirectStoreActions;
import io.github.betapetey.eventtrail.events.platform.LecternTakes;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import io.github.betapetey.eventtrail.events.platform.NeoForgePlayerProvenance;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import io.github.betapetey.eventtrail.events.platform.UnverifiedMoves;
import io.github.betapetey.eventtrail.inventory.optional.OptionalIntegrationCompatibility;
import io.github.betapetey.eventtrail.inventory.optional.OptionalMenuAdapterLoader;
import io.github.betapetey.eventtrail.inventory.spi.AdapterMatch;
import io.github.betapetey.eventtrail.inventory.spi.GuardedMenuAdapter;
import io.github.betapetey.eventtrail.inventory.spi.MenuAdapterContext;
import io.github.betapetey.eventtrail.inventory.spi.MenuAccessTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBlockTarget;
import io.github.betapetey.eventtrail.inventory.spi.MenuPhysicalBacking;
import io.github.betapetey.eventtrail.inventory.spi.MenuObservedSlot;
import io.github.betapetey.eventtrail.inventory.spi.MenuSlotAccess;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapter;
import io.github.betapetey.eventtrail.inventory.spi.MenuTransactionAdapterRegistry;
import io.github.betapetey.eventtrail.inventory.spi.ObservationStrategy;
import io.github.betapetey.eventtrail.inventory.view.BoundedMenuInventoryView;
import static io.github.betapetey.eventtrail.inventory.core.MenuInventoryLimits.MAX_MENU_DESCRIPTORS;
import io.github.betapetey.eventtrail.mixin.CompoundContainerAccessor;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.DisplayNameResolver;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.Nameable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HasCustomInventoryScreen;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.LecternMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.living.LivingSwapItemsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.entity.player.UseItemOnBlockEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.IItemHandlerModifiable;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.items.wrapper.CombinedInvWrapper;
import net.neoforged.neoforge.items.wrapper.EntityArmorInvWrapper;
import net.neoforged.neoforge.items.wrapper.EntityEquipmentInvWrapper;
import net.neoforged.neoforge.items.wrapper.EntityHandsInvWrapper;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerArmorInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerMainInvWrapper;
import net.neoforged.neoforge.items.wrapper.PlayerOffhandInvWrapper;
import net.neoforged.neoforge.items.wrapper.RangedWrapper;
import net.neoforged.neoforge.items.wrapper.SidedInvWrapper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Unified player-driven container transaction tracker.
 *
 * <p>For normal physical containers, one bounded whole-menu resolver proves a
 * single live backing identity before this tracker owns the session. Ordinary
 * server menu actions are then bracketed while device, player inventory, and
 * carried cursor custody are compared synchronously.</p>
 *
 * <p>Exact virtual-storage adapters own their menu session and contribute only
 * committed operation results inside one bounded server-thread action scope.
 * Unsupported nonphysical menus fail closed instead of receiving speculative
 * inventory-delta attribution.</p>
 */
@EventBusSubscriber(modid = EventTrailIds.MOD_ID, value = Dist.DEDICATED_SERVER)
public final class UniversalContainerTracker {
    private static final Logger LOGGER = LogManager.getLogger(EventTrailIds.MOD_ID);
    /** A2-44: at most one "container action not recorded" WARN per minute, with the count suppressed since. */
    private static final RateLimitedDiagnosticGate ACTION_NOT_RECORDED = new RateLimitedDiagnosticGate(60_000);
    /** R2-menu: at most one "tracker entry point failed" WARN per minute, with the count suppressed since. */
    private static final RateLimitedDiagnosticGate ENTRY_FAILED = new RateLimitedDiagnosticGate(60_000);
    /**
     * R2-menu (review-01 MAJOR-1): at most one "cursor provenance lost" WARN per minute, with the count suppressed
     * since, for a session whose adapter has no fail-safe key (EventTrail's own vanilla adapters).
     */
    private static final RateLimitedDiagnosticGate CURSOR_PROVENANCE_LOST = new RateLimitedDiagnosticGate(60_000);
    private static final String CURSOR_PROVENANCE_LOST_REASON = "cursor-provenance-lost";
    /** Catch-all (review-01 m-1): at most one "could not check or count" WARN per minute, with the suppressed count. */
    private static final RateLimitedDiagnosticGate CATCH_ALL_FAILED = new RateLimitedDiagnosticGate(60_000);
    // GF-WARNINGS (B47): the registry's frozen UNSUPPORTED_VERSION split by its three causes.
    static final String CATCH_ALL_ADAPTER_OFF = "adapter off (UNSUPPORTED_VERSION)";
    static final String CATCH_ALL_ADAPTER_NOT_BUILT = "adapter not built (UNSUPPORTED_VERSION)";
    static final String CATCH_ALL_MENU_NOT_SUPPORTED = "this menu not supported by the adapter (UNSUPPORTED_VERSION)";
    /** r3 (review-01 NIT-10): the published status could not be read, so none of the three causes is proven. */
    static final String CATCH_ALL_CAUSE_NOT_KNOWN = "cause not known (UNSUPPORTED_VERSION)";
    /** GF-WARNINGS r2: the ACTION_CONTEXT_CHANGED detail of a click whose adapter action guard was not current. */
    static final String ACTION_GUARD_DETAIL = "action-guard";
    /** Own-slot "opened" line: the prefix of its access target's backing key (only the key's SHA-256 is stored). */
    private static final String ITEMS_NOT_TRACKED_KEY = "eventtrail.items-not-tracked:";
    // R2-menu: fail-safe sites of the tracker's own adapter-failure and integrity reports (a bounded set).
    private static final String SITE_OPEN_TARGET = "menu open target";
    private static final String MEKANISM_BUILDER_MAIN_MENU =
            "mekanism.common.registration.impl.ContainerTypeDeferredRegister$ContainerBuilder$1";
    private static final String MEKANISM_GENERATOR_TILES = "mekanism.generators.common.tile";
    private static final String MEKANISM_BOUNDING_BLOCK = "mekanism:bounding_block";
    private static final ResourceLocation MEKANISM_DIGITAL_MINER = ResourceLocation.fromNamespaceAndPath(
            "mekanism", "digital_miner");
    private static final String SITE_OPEN_BACKING = "menu open backing";
    private static final String SITE_OPEN_ACCESS_TARGET = "menu open access target";
    private static final String SITE_OPEN_ACCESS_GUARD = "menu open access guard";
    private static final String SITE_SLOT_VIEW = "menu slot view";
    private static final String SITE_ACTION_CAPTURE = "menu action capture";
    private static final String UNMATCHED_POUR = "fluid moved without a matching container";
    private static final String UNMATCHED_OWN_CELLS = "the screen's own cells changed without a matching move";
    private static final String SITE_ACTION_ROLE = "menu action role";
    private static final String SITE_OBSERVED_SLOTS = "menu observed slots";
    private static final String SITE_ACTION_RECONCILE = "menu action reconcile";
    private static final String SITE_ACTION_GUARD = "menu action guard";
    private static final String SITE_SESSION_GUARD = "menu session guard";
    private static final String SITE_BACKING_REFRESH = "menu backing refresh";
    private static final String SITE_AUTH_BEGIN = "menu authoritative begin";
    private static final String SITE_ENTRY_POINT = "menu tracker entry point";
    /** AE2's own cell screens, by exact class name, so a server without AE2 never links their adapter. */
    private static final Set<String> AE2_MACHINE_MENUS = Set.of(
            "appeng.menu.implementations.InterfaceMenu",
            "appeng.menu.implementations.DriveMenu",
            "appeng.menu.implementations.MEChestMenu");
    /** AE2's other machine and chest screens, tracked only when {@link #provenAe2Machine} proves the whole open. */
    private static final Set<String> AE2_PROVEN_MACHINE_MENUS = Set.of(
            "appeng.menu.implementations.InscriberMenu",
            "appeng.menu.implementations.IOPortMenu",
            "appeng.menu.implementations.MolecularAssemblerMenu",
            "appeng.menu.implementations.VibrationChamberMenu",
            "appeng.menu.implementations.SkyChestMenu",
            "appeng.menu.implementations.SpatialIOPortMenu",
            "appeng.menu.implementations.CellWorkbenchMenu",
            "appeng.menu.implementations.WirelessAccessPointMenu",
            "appeng.menu.implementations.PatternProviderMenu");
    /** Mekanism's QIO Dashboard, the block and the item, by exact class name for the same reason. */
    private static final Set<String> MEKANISM_DASHBOARDS = Set.of(
            "mekanism.common.inventory.container.tile.QIODashboardContainer",
            "mekanism.common.inventory.container.item.PortableQIODashboardContainer");
    private static final long TARGET_TTL_MS = 5_000L;
    private static final Map<UUID, RecentTarget> RECENT_TARGETS = new ConcurrentHashMap<>();
    /** Own-slot "opened" line, F7 (KL-168): each tracked player's latest input tick and its input count. */
    private static final Map<UUID, InputTick> INPUT_TICKS = new ConcurrentHashMap<>();
    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final ThreadLocal<ActionToken> ACTIVE_AUTHORITATIVE_ACTION = new ThreadLocal<>();
    private static final ThreadLocal<PayloadMenuSwitch> PAYLOAD_MENU_SWITCH = new ThreadLocal<>();
    private static final ThreadLocal<ActionToken> ACTIVE_INVENTORY_STASH = new ThreadLocal<>();
    /** The kind of item in a player's hand that a command overlapped as it was picked up; see endMarkOfAnotherItem. */
    private static final Map<UUID, Item> COMMAND_PICKUP_CURSORS = new ConcurrentHashMap<>();
    /** Each player's last Mekanism screen that was reached by that machine's own buttons from its tracked screen. */
    private static final Map<UUID, MachineScreen> MACHINE_SCREENS = new ConcurrentHashMap<>();
    private static final ThreadLocal<MachineButtonPress> MACHINE_BUTTON_PRESS = new ThreadLocal<>();
    private static final ThreadLocal<DigitalMinerForward> DIGITAL_MINER_FORWARD = new ThreadLocal<>();
    private static final AtomicLong NEXT_SESSION_ID = new AtomicLong();
    private static volatile long runtimeGeneration;
    private static final StandardPhysicalMenuAdapter STANDARD_PHYSICAL = new StandardPhysicalMenuAdapter();
    private static final HeldItemHandlerMenuAdapter HELD_ITEM = new HeldItemHandlerMenuAdapter();
    /** Its screen is titled "Crafting", whatever table it is. All its rows carry the block's own name instead. */
    private static final String VISUAL_WORKBENCH_TABLE =
            "fuzs.visualworkbench.world.level.block.entity.CraftingTableBlockEntity";
    private static final String GLASS_ITEM_FRAME = "org.violetmoon.quark.content.building.entity.GlassItemFrame";
    private static volatile MenuTransactionAdapterRegistry ADAPTERS =
            createAdapterRegistry(List.of());

    // Last step of class initialisation (lead decision L15 G1): a guarded hook skip discards the calling thread's
    // open exact action. No action can be open before this class is initialised, so a skip before this runs has
    // nothing to discard.
    static {
        OpenActionAbort.register(UniversalContainerTracker::abortCurrentAuthoritativeAction);
    }

    private UniversalContainerTracker() {}

    /** Session authority is process-local and revoked whenever runtime state is cleared. */
    public static long runtimeGeneration() { return runtimeGeneration; }

    private static MenuTransactionAdapterRegistry createAdapterRegistry(
            List<? extends MenuTransactionAdapter> optionalAdapters) {
        List<MenuTransactionAdapter> exact = new ArrayList<>(optionalAdapters);
        exact.add(new VanillaEnderChestMenuAdapter());
        exact.add(new PlayerEnderChestRemoteMenuAdapter());
        exact.add(new OtherPlayerStoreMenuAdapter());
        return new MenuTransactionAdapterRegistry(
                exact,
                STANDARD_PHYSICAL,
                OptionalMenuAdapterLoader::isRuntimeAdapterDisabled,
                OptionalMenuAdapterLoader::runtimeDisabledAdapterOwnsContext,
                OptionalMenuAdapterLoader::reportMatchFailure, HELD_ITEM);
    }

    /**
     * Resolves optional integrations once during the server-start lifecycle. The adapter fail-safe starts
     * a fresh OFF table first, so an adapter switched OFF in an earlier server run of this JVM is tried
     * again, and OFF lasts until the next server start.
     */
    public static void startRuntimeCompatibility() {
        NeoForgeContainerAccessAuditBridge.resetRuntimeState();
        AdapterFamilyMisses.reset();
        ItemsNotTrackedOpens.reset();
        try {
            AdapterFailSafe.resetAtServerStart();
            OptionalMenuAdapterLoader.LoadResult result =
                    OptionalMenuAdapterLoader.loadInstalled();
            ADAPTERS = createAdapterRegistry(result.adapters());
            OptionalMenuAdapterLoader.activate(result);
        } catch (Throwable failure) {
            // Optional compatibility must never prevent vanilla EventTrail startup.
            ADAPTERS = createAdapterRegistry(List.of());
            LOGGER.error("[EVENTTRAIL_COMPATIBILITY] Optional inventory compatibility "
                            + "initialization failed; optional adapters are disabled ({})",
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    /**
     * Own-slot "opened" line (review-01 MAJOR-1): HIGHEST, so it runs before every other mod's handler for this click
     * (either hand). From here on a screen may be opened by another mod's handler for this click, by the off-hand item
     * or by the clicked block, so the player's remembered earlier click no longer proves its own block's screen. The
     * LOWEST main-hand record below then remembers this click, unmarked and not armed; the start of the block's own use
     * arms it (r5, {@link #onUseItemOnBlock}), so the block's own screen is still admitted.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onRightClickBlockFirst(PlayerInteractEvent.RightClickBlock event) {
        markClickBeforeOtherHandlers(event);
        PlayerActionScopes.blockClickPosted(event.getEntity(), event.getLevel(), event.getPos(), true, event::isCanceled);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.getLevel().isClientSide()) return;
        // Own-slot "opened" line: an off-hand click was already marked by onRightClickBlockFirst (HIGHEST).
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (!preparePlayerTracking(player)) return;
        MACHINE_SCREENS.remove(player.getUUID());
        if (!anyContainerTrackingEnabled()) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }
        if (!shouldRememberInteraction(event.isCanceled(), event.getUseBlock().isFalse())) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }

        String label;
        try {
            label = blockDisplayName(event.getLevel().getBlockState(event.getPos()).getBlock());
        } catch (Throwable ignored) {
            label = null;
        }
        // Own-slot "opened" line (Owner decision A, 11-14): the click's server tick and the clicked block, read here so
        // the open can prove it is this click's screen. A failure to read them is remembered as unread (the open then
        // writes no "opened" line); the click is remembered as before. r5 (Advisor M-1): the click is stored NOT armed;
        // only the start of the block's own use arms it (onUseItemOnBlock, BLOCK phase). A spectator's click is armed
        // here: vanilla opens the block's menu for a spectator without the block's own use (and without that event).
        long tick = RecentTarget.NO_TICK;
        String blockId = RecentTarget.CLICK_UNREAD;
        boolean armed = false;
        BlockEntity boundingPart = null;
        try {
            tick = currentTick(player);
            String clicked = canonicalBlockId(player, event.getPos());
            if (clicked != null) blockId = clicked;
            if (MEKANISM_BOUNDING_BLOCK.equals(blockId)) {
                boundingPart = event.getLevel().getBlockEntity(event.getPos());
            }
            armed = player.isSpectator();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            tick = RecentTarget.NO_TICK;
            armed = false;
        }
        // Bind the LOWEST record to this same event's HIGHEST input, even if a handler ran in between.
        InputTick latest = INPUT_TICKS.get(player.getUUID());
        InputTick blockInput = latest != null && latest.tick() == tick && latest.isRightClick(event) ? latest : null;
        rememberTarget(player, event.getLevel().dimension(), event.getPos(), label, tick, blockId, false, armed,
                blockInput, boundingPart);
    }

    /**
     * Own-slot "opened" line: a used item (either hand) can open a screen itself, a remote link for one, and so can
     * another mod's handler for this item use. HIGHEST (review-01 MAJOR-1), so the mark is in place before any of
     * those runs: a screen opened after it is not proven to be the clicked block's. Only the click's own-slot proof
     * changes; the remembered target the other paths use is unchanged.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        markClickBeforeOtherHandlers(event);
    }

    /**
     * Own-slot "opened" line (r3, the same rule as MAJOR-1 for an entity use-click): another mod's handler for this
     * entity click can open a screen before the LOWEST record below replaces the player's remembered block click, so
     * that click is marked first. The entity's own screen opens after the record, which never proves a block screen.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onEntityInteractFirst(PlayerInteractEvent.EntityInteract event) {
        markClickBeforeOtherHandlers(event);
    }

    /** Own-slot "opened" line: as {@link #onEntityInteractFirst}, for the click at a point on the entity. */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onEntityInteractSpecificFirst(PlayerInteractEvent.EntityInteractSpecific event) {
        markClickBeforeOtherHandlers(event);
    }

    /**
     * Own-slot "opened" line (r4, re-check MINOR-A): NeoForge posts this event from the held item's {@code useOn}
     * (ITEM_AFTER_BLOCK), after EventTrail's LOWEST record and only once the block's own use passed, so the block's own
     * screen has already opened or never will. Another mod's handler of it (or the item's {@code useOn}) can open a
     * screen, so the click is marked first. ITEM_BEFORE_BLOCK ({@code onItemUseFirst}) and BLOCK run before the block's
     * own use and are never marked: that would refuse every own-slot block screen. r5 (Advisor M-1): the BLOCK phase
     * arms the click instead, in {@link #onUseItemOnBlock}.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onUseItemOnBlockFirst(UseItemOnBlockEvent event) {
        if (event.getUsePhase() != UseItemOnBlockEvent.UsePhase.ITEM_AFTER_BLOCK) return;
        // F7: a phase of the click being handled, not another input, so it is not counted.
        markClickBefore(event::getPlayer, false, null);
    }

    /**
     * Own-slot "opened" line, F7 (KL-168, Owner Q381 "F7: (1)."): a command the player ran (typed, or from a sign or
     * book click with the player as its source) is another input, whose handlers can open a screen. HIGHEST, so it is
     * counted before any other mod's handler of it runs. A command with no player source counts for no one.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onCommandFirst(CommandEvent event) {
        countInputBefore(() -> event.getParseResults().getContext().getSource().getEntity());
    }

    /** F7: as {@link #onCommandFirst}, for a chat line the player sent. */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onServerChatFirst(ServerChatEvent event) {
        countInputBefore(event::getPlayer);
    }

    /**
     * F7: as {@link #onCommandFirst}, for a hit on a block (the start, stop or abort of breaking it). Like a right click's
     * first event, it is also kept for the click's own rows, which ask at the end whether anyone canceled it or forbade
     * the block's part in it: the game then leaves the block alone.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onLeftClickBlockFirst(PlayerInteractEvent.LeftClickBlock event) {
        countInputBefore(event::getEntity);
        PlayerActionScopes.blockClickPosted(event.getEntity(), event.getLevel(), event.getPos(), false,
                () -> event.isCanceled() || event.getUseBlock().isFalse());
    }

    /** F7: as {@link #onCommandFirst}, for an attack on an entity. */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onAttackEntityFirst(AttackEntityEvent event) {
        countInputBefore(event::getEntity);
    }

    /** F7: as {@link #onCommandFirst}, for the swap-hands key. */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onSwapHandsFirst(LivingSwapItemsEvent.Hands event) {
        countInputBefore(event::getEntity);
    }

    /** F7: as {@link #onCommandFirst}, for an item the player tossed (the drop key, or a throw from a screen). */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onItemTossFirst(ItemTossEvent event) {
        countInputBefore(event::getPlayer);
        if (event.getPlayer() instanceof ServerPlayer player) rememberPacketToss(player, event);
    }

    /** With no room left, a container poured into on the screen is thrown out at once: it still came back first. */
    private static void rememberPacketToss(ServerPlayer player, ItemTossEvent event) {
        try {
            Session session = SESSIONS.get(player.getUUID());
            ActionToken exact = ACTIVE_AUTHORITATIVE_ACTION.get();
            ActionToken packet = exact != null ? exact : session == null ? null : session.screenPacket;
            if (packet != null && packet.player == player) packet.tossed.add(event.getEntity().getItem().copy());
        } catch (Throwable failure) {
            entryFailed("item toss", player, failure);
        }
    }

    /**
     * F7: as {@link #onCommandFirst}, for a screen that closes (a mod may open another screen as one closes). The game's
     * own close of an open screen before it opens another counts too: that only refuses more, and a click on a block
     * normally comes with no screen open. Not cancelable, so it takes no canceled events.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onContainerCloseFirst(PlayerContainerEvent.Close event) {
        countInputBefore(event::getEntity);
    }

    /**
     * D-674 (ct-01 check-1 M1): as {@link #onCommandFirst}, for the release of an item in use (a bow or any item held
     * in use; the game's RELEASE_USE_ITEM action posts it), whose handlers, another mod's included, can open a screen.
     * Any other living entity is no player and counts for no one.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
    public static void onUseItemStopFirst(LivingEntityUseItemEvent.Stop event) {
        countInputBefore(event::getEntity);
    }

    /**
     * D-674 (ct-01 check-1 M1): a mod's own network packet (a custom payload: most "open the X screen" keys and buttons)
     * is another input. EventTrail's core payload hook hands each task NeoForge's server payload context runs for a
     * payload through here: the returned task counts one input of the packet's sender on the server thread, then runs
     * {@code work}, so the input is counted before the payload's handler runs. With no play-phase sender (the
     * configuration phase) {@code work} is returned unchanged; a null task stays null. The sender is read from the
     * connection when the task runs. Nothing here or in the count reaches the work short of a
     * {@link VirtualMachineError}: a failed count, as every other, sets the player's click aside (CHECK_FAILED).
     */
    public static Runnable countPayloadInputFirst(Object listener, Runnable work) {
        if (work == null || !(listener instanceof ServerGamePacketListenerImpl connection)) return work;
        return () -> withPayloadMenuSwitch(connection, () -> {
            work.run();
            return null;
        });
    }

    /** D-674: as {@link #countPayloadInputFirst(Object, Runnable)}, for the value-returning form of the work. */
    public static <T> Supplier<T> countPayloadInputFirst(Object listener, Supplier<T> work) {
        if (work == null || !(listener instanceof ServerGamePacketListenerImpl connection)) return work;
        return () -> withPayloadMenuSwitch(connection, work);
    }

    private static <T> T withPayloadMenuSwitch(ServerGamePacketListenerImpl connection, Supplier<T> work) {
        countPayloadSender(connection);
        ServerPlayer player = connection.player;
        Session session = player == null ? null : SESSIONS.get(player.getUUID());
        ActionToken moved = beforeScreenPacket(player, session);
        PayloadMenuSwitch parent = PAYLOAD_MENU_SWITCH.get();
        if (session != null && session.isAdapterEntityMenu() && player.containerMenu == session.menu) {
            PAYLOAD_MENU_SWITCH.set(new PayloadMenuSwitch(player, session));
        } else {
            PAYLOAD_MENU_SWITCH.remove();
        }
        MachineButtonPress parentPress = MACHINE_BUTTON_PRESS.get();
        MACHINE_BUTTON_PRESS.set(machineButtonPress(player, session));
        try {
            T result = work.get();
            afterScreenPacket(player, moved);
            return result;
        } catch (Throwable failure) {
            if (moved != null) {
                moved.session.screenPacket = null;
                menuActionFailed(moved);
            }
            throw failure;
        } finally {
            if (parent == null) PAYLOAD_MENU_SWITCH.remove();
            else PAYLOAD_MENU_SWITCH.set(parent);
            if (parentPress == null) MACHINE_BUTTON_PRESS.remove();
            else MACHINE_BUTTON_PRESS.set(parentPress);
        }
    }

    /**
     * AE2's machine screens also move items by their own packets, which run no vanilla click: space-click moves every
     * slot of a group, and a number key swaps a one-item cell with the hotbar. Each such packet of the open screen is
     * one indirect action, like a menu button; the ones that move nothing in or out end quietly.
     */
    private static ActionToken beforeScreenPacket(ServerPlayer player, Session session) {
        try {
            if (session == null || !session.isAe2Machine() || player.containerMenu != session.menu
                    || player.isSpectator()) return null;
            ActionToken token = captureMenuAction(player, session.menu,
                    AbstractContainerMenu.SLOT_CLICKED_OUTSIDE, -1, ClickType.QUICK_MOVE);
            if (token != null) {
                token.fluidsBefore = machineFluids(player, session);
                session.screenPacket = token;
            }
            return token;
        } catch (Throwable failure) {
            entryFailed("screen packet capture", player, failure);
            return null;
        }
    }

    private static void afterScreenPacket(ServerPlayer player, ActionToken token) {
        if (token == null) return;
        Session session = token.session;
        try {
            // A packet that left the screen (AE2's amount or priority button) was settled by that screen's close.
            if (SESSIONS.get(token.playerId) != session) return;
            afterSuccessfulMenuAction(player, session.menu, token);
        } finally {
            session.screenPacket = null;
        }
    }

    /** Whether the device still holds exactly what it held before this packet. */
    private static boolean deviceUnmoved(ActionToken packet, Session session) {
        return session.physicalBacking.capture()
                .filter(now -> now.slots().equals(packet.before.device().slots())).isPresent()
                && (packet.besideBefore == null || besideUnmoved(packet, session));
    }

    /** Whether the cells beside the block's own store still hold as many of each kind as before this packet. */
    private static boolean besideUnmoved(ActionToken packet, Session session) {
        BesideCells now = packet.besideBefore == null ? null : besideCells(packet.player, session);
        return now != null && packet.besideBefore.cells().sameAs(now.cells())
                && packet.besideBefore.kinds().equals(now.kinds());
    }

    /** The press {@code player}'s packet may be, in the machine screen open for that player now, or null. */
    private static MachineButtonPress machineButtonPress(ServerPlayer player, Session session) {
        try {
            if (player == null || CommandPresence.inCommand()) return null;
            MachineScreen from = session == null ? MACHINE_SCREENS.get(player.getUUID()) : machineScreen(player, session);
            return from == null || from.menu != player.containerMenu ? null
                    : new MachineButtonPress(from, CommandEntryCount.count());
        } catch (RuntimeException | LinkageError unreadable) {
            return null;
        }
    }

    /**
     * A tracked Mekanism block screen as the start of a way through that machine's own screens, or null. The place is the
     * machine's own stored one, which the next screen names too; on a moving ship its place in the world is another.
     */
    private static MachineScreen machineScreen(ServerPlayer player, Session session) {
        if (session.physicalLocation == null || adapterKey(session.adapter) != AdapterKey.MEKANISM) return null;
        return session.adapter.resolvePhysicalBlockTarget(new MenuAdapterContext(session.menu, player, false))
                .map(machine -> new MachineScreen(session.menu, machine.position(), session.digitalMinerBoundingUse))
                .orElse(null);
    }

    /** One machine's screen, open for one player. It counts only while it is that player's current screen. */
    private record MachineScreen(AbstractContainerMenu menu, BlockPos pos, boolean boundingUse) {
    }

    /**
     * One packet of a player whose machine screen is open. Mekanism's settings, frequency and stats screens, and the way
     * back from them, are opened by a button of the machine's own screen and not by a click on the block, so the block
     * is known only from the screen that was left. It counts only for the one screen that Mekanism's own button packet
     * opens for its sender, with no command on the way. How far away the player is doesn't matter, as it doesn't to
     * Mekanism. Whether the new screen is that block's, and the block still stands in the player's level, is proven at the
     * open as for a click.
     */
    private record MachineButtonPress(MachineScreen from, long commands) {
        private MachineScreen opened(AbstractContainerMenu menu) {
            return CommandEntryCount.count() == commands && !CommandPresence.inCommand()
                    && MekanismMenuAdapter.isOwnButtonScreen(from.menu, menu)
                    ? new MachineScreen(menu, from.pos, from.boundingUse) : null;
        }
    }

    /** The machine whose own button opened {@code menu} just now, remembered until the next screen; or null. */
    private static MachineScreen machineScreenOpened(ServerPlayer player, AbstractContainerMenu menu) {
        MachineButtonPress press = MACHINE_BUTTON_PRESS.get();
        MachineScreen screen = null;
        try {
            if (press != null) screen = press.opened(menu);
        } catch (RuntimeException | LinkageError unreadable) {
            screen = null;
        }
        if (screen == null) MACHINE_SCREENS.remove(player.getUUID());
        else MACHINE_SCREENS.put(player.getUUID(), screen);
        return screen;
    }

    /** One bounded custom-payload task, with its exact previously admitted screen and observed close. */
    private static final class PayloadMenuSwitch {
        private final ServerPlayer player;
        private final Session previous;
        private Entity closedEntity;

        private PayloadMenuSwitch(ServerPlayer player, Session previous) {
            this.player = player;
            this.previous = previous;
        }

        private void closed(ServerPlayer actor, AbstractContainerMenu menu, Session session) {
            if (actor != player || session != previous || previous.menu != menu) return;
            if (currentPhysicalTarget(actor, previous).isEmpty()) return;
            closedEntity = (Entity) previous.physicalBacking.ownershipMembers().getFirst();
        }

        private boolean accept(ServerPlayer actor, AbstractContainerMenu menu, MenuTransactionAdapter adapter,
                Entity target) {
            Entity closed = closedEntity;
            closedEntity = null;
            return actor == player && closed == target && previous.adapter == adapter
                    && previous.menu != menu && previous.menu.getType() != menu.getType();
        }
    }

    private static void countPayloadSender(ServerGamePacketListenerImpl connection) {
        countInputBefore(() -> connection.player);
    }

    /**
     * Own-slot "opened" line (r5, Advisor M-1): the click proves the clicked block's screen only from the moment the
     * block's own use starts. NeoForge posts this event's BLOCK phase from {@code BlockStateBase.useItemOn}, which
     * starts the block's own use with or without an item in hand (and before {@code useWithoutItem}). OS-C1: this
     * handler also receives a canceled BLOCK phase. The cancellation skips {@code Block.useItemOn}, and
     * {@code BlockStateBase.useItemOn} returns the cancellation result; only for PASS_TO_DEFAULT_BLOCK_INTERACTION
     * (NeoForge's default, a plain {@code setCanceled(true)}) on the main hand does
     * {@code ServerPlayerGameMode.useItemOn} still run the block's own {@code useWithoutItem}, so only then does a
     * canceled phase arm the click. A canceled phase with any other result never arms it: NeoForge skips the block's
     * own use, and a screen opened then is refused as NO_BLOCK_USE (a row lost and counted, never a wrong row). A
     * screen the canceling handler opens inside its handler opens before the click is armed and is refused the same
     * way; that open uses the click up. A screen it opens later in the same tick (for example through the server's task
     * queue) opens after the click has ended ({@link #blockClickEnded}) and is refused too. A BLOCK-phase handler at
     * LOWEST registered after EventTrail's runs after the arming, canceled or not; the screen it opens is refused by the
     * way it was opened ({@link #openedByListener}). LOWEST, so another mod's BLOCK-phase handler above LOWEST, the held item's
     * {@code onItemUseFirst} (ITEM_BEFORE_BLOCK) and any click handler that runs after EventTrail's record all run
     * before the click is armed: a screen opened there finds it not armed and is refused. Arms only this player's
     * main-hand use, on a server-side level, of the recorded position in the click's own dimension on the click's own
     * server tick; it never clears a mark (an armed and marked click is still refused). A failure once the player is
     * known sets the click aside as unreadable (CHECK_FAILED at the next open); nothing reaches the event short of a
     * {@link VirtualMachineError}.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onUseItemOnBlock(UseItemOnBlockEvent event) {
        ServerPlayer actor = null;
        try {
            if (event.getUsePhase() != UseItemOnBlockEvent.UsePhase.BLOCK) {
                PlayerActionScopes.itemUseListenersRan(event.getPlayer(), event.getLevel(), event.getPos(), event::isCanceled);
                return;
            }
            PlayerActionScopes.blockUseListenersRan(event.getPlayer(), event.getLevel(), event.getPos(), event::isCanceled);
            if (event.getHand() != InteractionHand.MAIN_HAND) return;
            if (event.isCanceled()
                    && event.getCancellationResult() != ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION) {
                return;
            }
            if (!(event.getPlayer() instanceof ServerPlayer player)) return;
            actor = player;
            Level level = event.getLevel();
            if (level == null || level.isClientSide() || !preparePlayerTracking(player)) return;
            ResourceKey<Level> dimension = level.dimension();
            BlockPos pos = event.getPos();
            long tick = currentTick(player);
            RECENT_TARGETS.computeIfPresent(player.getUUID(), (id, target) -> target.armedBy(dimension, pos, tick));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            setAsideClick(actor);
        }
    }

    /**
     * Own-slot "opened" line: the game has finished handling {@code player}'s click on a block, so the block's own use
     * is over. A screen that opens from here on, even in the same tick, is not proven to be that block's. A block that
     * opens its own screen through the server's task queue loses its line this way. The game first hands the packet
     * over on the network thread, where nothing has been handled yet, so only the server's own thread counts.
     */
    public static void blockClickEnded(ServerPlayer player) {
        try {
            if (player == null || player.server == null || !player.server.isSameThread()) return;
            RECENT_TARGETS.computeIfPresent(player.getUUID(), (id, target) -> target.disarmed());
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            setAsideClick(player);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (event.getLevel().isClientSide()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (!preparePlayerTracking(player)) return;
        if (!anyContainerTrackingEnabled()) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }
        if (!shouldRememberInteraction(event.isCanceled(), false)) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }

        String label;
        try {
            label = DisplayNameResolver.entityName(event.getTarget());
        } catch (Throwable ignored) {
            label = null;
        }
        rememberEntityTarget(player, event.getTarget(), event.getLevel(), event.getPos(), label);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (event.getLevel().isClientSide()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (!preparePlayerTracking(player)) return;
        if (!anyContainerTrackingEnabled()) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }
        if (!shouldRememberInteraction(event.isCanceled(), false)) {
            RECENT_TARGETS.remove(player.getUUID());
            return;
        }

        String label;
        try {
            label = DisplayNameResolver.entityName(event.getTarget());
        } catch (Throwable ignored) {
            label = null;
        }
        rememberEntityTarget(player, event.getTarget(), event.getLevel(), event.getPos(), label);
    }

    /**
     * LOWEST is intentional: the interaction boundary records the clicked block
     * first, then this menu boundary proves one whole-menu backing target and takes
     * exclusive ownership of the transaction/access session.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onContainerOpen(PlayerContainerEvent.Open event) {
        DigitalMinerForward forward = DIGITAL_MINER_FORWARD.get();
        if (forward != null && forward.opening) markDigitalMinerNativeOpen(forward.owner, event);
        if (forward != null && forward.nativeOpen == event) {
            forward.observedOpen = true;
            return;
        }
        trackContainerOpen(event, null);
    }

    private static void trackContainerOpen(PlayerContainerEvent.Open event, DigitalMinerForward forward) {
        // R2-menu: the outermost catch of this entry point; nothing EventTrail or an adapter raises reaches the open.
        try {
            openContainer(event, UniversalContainerTracker::installedAe2MachineAdapter, forward);
        } catch (Throwable failure) {
            entryFailed("container open", eventPlayer(event), failure);
        }
    }

    private static MenuTransactionAdapter installedAe2MachineAdapter() {
        ModList mods = ModList.get();
        if (mods == null || !mods.isLoaded("ae2")) return null;
        return new Ae2MachineMenuAdapter();
    }

    private static void openContainer(PlayerContainerEvent.Open event,
            Supplier<MenuTransactionAdapter> ae2MachineAdapter, DigitalMinerForward forward) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;

        AbstractContainerMenu menu = event.getContainer();
        if (forward != null && !MekanismMenuAdapter.isDigitalMinerMainMenuFor(menu, forward.owner)) return;
        if (menu == null) return;
        // fix-3: an untracked synthetic actor can carry a real player's UUID (Create deployers use the owner's), and
        // every step below reads or changes state keyed by that UUID, so it returns before any of them.
        if (!preparePlayerTracking(player)) return;
        if (NeoForgeContainerAccessAuditBridge.suppressDuplicateOpen(player, menu)) return;
        NeoForgeContainerAccessAuditBridge.abandonSupersededSession(player, menu);

        UUID id = player.getUUID();
        if (forward != null && RECENT_TARGETS.get(id) != forward.click) return;
        Session existing = SESSIONS.get(id);
        if (existing != null && existing.digitalMinerBoundingUse && existing.menu == menu
                && player.containerMenu == menu) return;
        SESSIONS.remove(id);
        RecentTarget remembered = framingTableClick(player, menu, glassFrameClick(player, consumeRecentTarget(
                RECENT_TARGETS, id, player.level().dimension(), System.currentTimeMillis())));
        MachineScreen machine = machineScreenOpened(player, menu);
        RecentTarget clicked = remembered == null ? reopenedConduit(player, menu) : remembered;

        if (CommandPresence.inCommand() && WholeMenuPhysicalTargetResolver.isXnetControllerMenu(menu)) {
            reportUnattributableAction(STANDARD_PHYSICAL, "XNet Controller opened during command");
            return;
        }

        // af-2 (Owner R-M1 b): one counted gate per container open. Transaction tracking is on exactly while
        // EventTrail is ready, so a not-ready open returned here before as well (it skips both sessions).
        if (!EventTrailManager.getInstance().admitCapture()) return;
        // af-3 (re-check n1): the counted gate has just admitted, so transaction tracking is on. Re-reading readiness
        // here could return without a count if it flipped in between; the later action gates are counted.
        boolean transactionTracking = true;
        boolean accessTracking = NeoForgeContainerAccessAuditBridge.observesOpen(player, menu)
                && EventTrailManager.getInstance().admitCaptureWithWriteCapacity();
        if (!transactionTracking && !accessTracking) return;

        Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget> clickedPhysical =
                clicked == null || forward != null
                        ? Optional.empty()
                        : WholeMenuPhysicalTargetResolver.resolveLegacy(
                                menu,
                                player.getInventory(),
                                player.level(),
                                clicked.pos,
                                MAX_MENU_DESCRIPTORS);
        // chested-03 fix: the click wins when its proof passes; otherwise a rider's own vehicle screen opens through
        // the riding target, which proves entity ownership only (never a legacy block match). The adapter path and
        // the "items not tracked" rows keep the click, as before.
        OpenTarget opening = openTarget(clicked,
                click -> clickedPhysical.isPresent() || ownedProofPasses(player, menu, click),
                player.serverLevel(), player.getVehicle(), System.currentTimeMillis());
        Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget> physical =
                opening.legacyMatchAllowed() ? clickedPhysical : Optional.empty();
        boolean openedByBacking = false;
        if (forward == null && physical.isEmpty() && (opening.target() == null || opening.legacyMatchAllowed())) {
            var backing = WholeMenuPhysicalTargetResolver.resolveByBacking(
                    menu, player.getInventory(), player.level(), MAX_MENU_DESCRIPTORS);
            if (backing.isPresent() && (clicked == null || !ownedProofPasses(player, menu, clicked))) {
                physical = backing;
                openedByBacking = true;
            }
        }

        // Catch-all (Owner decision A, 11-14): the family whose selected adapter must yield a session, its mark, and
        // whether the open itself failed (the catch below).
        AdapterKey family = null;
        String familyAdapterId = null;
        long familyMark = 0L;
        boolean openFailed = false;
        // GF-WARNINGS (B47): the step of the open last entered, named in the family's miss (null before the first).
        String familyStep = null;
        try {
            MenuAdapterContext contextForSelection = new MenuAdapterContext(menu, player, physical.isPresent());
            MenuTransactionAdapterRegistry.Selection provenAe2 =
                    AE2_PROVEN_MACHINE_MENUS.contains(menu.getClass().getName())
                            ? provenAe2Machine(player, menu, clicked, contextForSelection, ae2MachineAdapter) : null;
            MenuTransactionAdapterRegistry.Selection selection = provenAe2 != null ? provenAe2
                    : AE2_MACHINE_MENUS.contains(menu.getClass().getName())
                    ? selectAe2Machine(contextForSelection, ae2MachineAdapter)
                    : MEKANISM_DASHBOARDS.contains(menu.getClass().getName())
                    ? selectBeside(contextForSelection, MekanismQioMenuAdapter::new, MekanismQioMenuAdapter.ID,
                            "QIO Dashboard adapter")
                    : ADAPTERS.select(contextForSelection);
            if (openedByBacking && selection.adapter() != STANDARD_PHYSICAL) {
                physical = Optional.empty();
                openedByBacking = false;
            }
            if (selection.outcome() == MenuTransactionAdapterRegistry.Outcome.BLOCKED) {
                // R2-menu: an adapter's match failure was reported to the fail-safe where it happened (the guard, or
                // the registry for an unwrapped adapter); a failure no longer switches the adapter off here.
                LOGGER.debug(
                        "Container tracking declined adapter {} for {} ({}); no audit fact will be attributed",
                        EventTrailDiagnostics.sanitizeLogValue(selection.adapterId(), 96),
                        EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                        EventTrailDiagnostics.sanitizeLogValue(selection.reason(), 96));
                if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                familySelectionRefused(selection);
                return;
            }
            if (!selection.selected()) {
                if (forward != null) return;
                // ob-fix-01 (MINOR-2): only an opened owned session returns here. A refused or failed proof (its
                // failure counted once where it was caught) goes on to the base's rows and counts below.
                if (openOwnedPhysical(player, menu, opening.target(), accessTracking)) return;
                // Own-slot "opened" line (Owner decision A, 11-14): no adapter and no vanilla handling takes this
                // screen (NO_MATCH). Only a screen proven to be the clicked block's gets OPEN/CLOSE rows marked "items
                // not tracked"; any other gets no row and a count, as an unresolved target before.
                if (accessTracking && !itemsNotTrackedOpen(player, menu, clicked)) {
                    NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                }
                return;
            }
            family = adapterKey(selection.adapter());
            familyAdapterId = selection.adapterId();
            familyMark = GuardedMenuAdapter.failuresOnThisThread();
            if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(selection.adapterId())) {
                if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                return;
            }
            // R2-menu (design 2.4, OPEN_*): an adapter failure from here on means this open is not tracked.
            long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();

            ObservationStrategy strategy = selection.adapter().observationStrategy();
            familyStep = "adapter checks";
            if (selection.adapter().usesMovingBackingTarget() && !isExactMovingBackingAdapter(selection.adapter())) {
                if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                return;
            }
            if (selection.adapter().usesSharedChannelBacking()
                    && !MenuPhysicalBacking.isExactSharedChannelProducer(selection.adapter())) {
                if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                return;
            }
            Optional<MenuPhysicalBlockTarget> adapterPhysicalTarget = Optional.empty();
            Optional<ContainerTarget> authoritativeTarget = Optional.empty();
            Optional<MenuAccessTarget> authoritativeAccessTarget = Optional.empty();
            Optional<MenuPhysicalBacking> handlerBacking = Optional.empty();
            Optional<ContainerTarget> independentTarget = Optional.empty();
            MenuAdapterContext physicalContext = family == AdapterKey.FRAMED_BLOCKS || family == AdapterKey.SOPHISTICATED_STORAGE
                    ? framedChestOpenContext(player, menu, clicked)
                    : new MenuAdapterContext(menu, player, false);
            familyStep = "target";
            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL
                    && selection.adapter().usesHandlerBackedView()) {
                try {
                    if (selection.adapter().usesIndependentBackingTarget()) {
                        independentTarget = selection.adapter().resolveMenuBackingTarget(
                                new MenuAdapterContext(menu, player, false));
                    } else {
                        var entity = selection.adapter().resolvePhysicalEntity(physicalContext);
                        if (entity.isPresent()) {
                            if (!openAdapterEntity(player, menu, selection.adapter(), entity.orElseThrow(),
                                    clicked, accessTracking) && accessTracking) {
                                NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                            }
                            return;
                        }
                        adapterPhysicalTarget = selection.adapter().resolvePhysicalBlockTarget(physicalContext);
                    }
                } catch (RuntimeException | LinkageError failure) {
                    adapterFailed(selection.adapter(), SITE_OPEN_TARGET, failure);
                    if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                    return;
                }
            } else if (strategy == ObservationStrategy.AUTHORITATIVE_OPERATION
                    && transactionTracking) {
                try {
                    authoritativeTarget = selection.adapter().resolveAuthoritativeTarget(
                            new MenuAdapterContext(menu, player, false));
                } catch (RuntimeException | LinkageError failure) {
                    adapterFailed(selection.adapter(), SITE_OPEN_TARGET, failure);
                    if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                    return;
                }
            }

            boolean digitalMinerBoundingUse = forward != null && family == AdapterKey.MEKANISM
                    && forward.matchesOpen(player, menu, clicked, adapterPhysicalTarget);
            if (forward != null && !digitalMinerBoundingUse) return;
            boolean throughGlass = forward == null && family == AdapterKey.MEKANISM
                    && structuralGlassUse(player, menu, clicked, adapterPhysicalTarget);
            boolean machineReopened = machine != null && clicked == null && forward == null
                    && family == AdapterKey.MEKANISM;
            RecentTarget recent = digitalMinerBoundingUse
                    ? new RecentTarget(clicked.dimension, forward.ownerPos,
                            physicalContainerLabel(player, forward.ownerPos, null), clicked.whenMs)
                    : machineReopened
                    ? new RecentTarget(player.level().dimension(), machine.pos,
                            physicalContainerLabel(player, machine.pos, null), System.currentTimeMillis())
                    : throughGlass
                    ? new RecentTarget(clicked.dimension, adapterPhysicalTarget.orElseThrow().position(),
                            physicalContainerLabel(player, adapterPhysicalTarget.orElseThrow().position(), null), clicked.whenMs)
                    : generatorOwnerClick(player, menu, family, clicked, adapterPhysicalTarget);
            // AE2 reopens its own machine screens after their amount or priority screen without another block click.
            // Only these exact screens can use their current owned backing as the witness in that case.
            BlockPos handlerPosition = matchesResolvedPhysicalTarget(recent, adapterPhysicalTarget)
                    ? recent.pos
                    : recent == null && isAe2MachineAdapter(selection.adapterId())
                            ? adapterPhysicalTarget.map(MenuPhysicalBlockTarget::position).orElse(null) : null;
            String clickLabel = recent == null ? null : recent.label;
            familyStep = "backing";
            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL
                    && selection.adapter().usesHandlerBackedView()
                    && selection.adapter().usesIndependentBackingTarget()
                    && independentTarget.isPresent()) {
                MenuAdapterContext context = new MenuAdapterContext(menu, player, false);
                ContainerTarget expected = independentTarget.orElseThrow();
                Supplier<Optional<MenuPhysicalBacking.Description>> producer = () -> {
                            try {
                                return selection.adapter().resolveMenuBackingTarget(context)
                                        .filter(next -> sameBackingTarget(expected, next, selection.adapter())
                                                && independentAccess(player, selection.adapter(), next))
                                        .flatMap(ignored -> selection.adapter().describePhysicalBacking(context));
                            } catch (RuntimeException | LinkageError failure) {
                                adapterFailed(selection.adapter(), SITE_OPEN_BACKING, failure);
                                return Optional.empty();
                            }
                        };
                handlerBacking = expected.backingContextKind() == BackingContextKind.SHARED_CHANNEL
                        ? MenuPhysicalBacking.resolveExactSharedChannel(menu, player.getInventory(),
                                expected.stableContextKey(), selection.adapter(), producer)
                        : MenuPhysicalBacking.resolve(menu, player.getInventory(), expected.stableContextKey(),
                                expected.backingContextKind(), producer);
            }

            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL
                    && selection.adapter().usesHandlerBackedView()
                    && !selection.adapter().usesIndependentBackingTarget()
                    && handlerPosition != null) {
                MenuPhysicalBlockTarget expectedTarget = adapterPhysicalTarget.orElseThrow();
                // Compound membership supplies the shared identity; the clicked half supplies the audit location.
                boolean framedChest = family == AdapterKey.FRAMED_BLOCKS;
                // A Sophisticated chest is named by its main half, whichever half was clicked.
                BlockPos keyPosition = family == AdapterKey.SOPHISTICATED_STORAGE ? selection.adapter()
                        .resolvePhysicalBlockTarget(new MenuAdapterContext(menu, player, false))
                        .map(MenuPhysicalBlockTarget::position).orElse(handlerPosition) : handlerPosition;
                String backingKey = framedChest ? expectedTarget.dimension().location().toString()
                        : physicalContextKey(player.level().dimension(), keyPosition);
                handlerBacking = MenuPhysicalBacking.resolve(menu, player.getInventory(),
                        selection.adapterId() + ":" + backingKey,
                        () -> {
                            try {
                                if (framedChest) return selection.adapter().describePhysicalBacking(physicalContext);
                                return selection.adapter().resolvePhysicalBlockTarget(physicalContext)
                                        .filter(expectedTarget::equals)
                                        .flatMap(ignored -> selection.adapter().describePhysicalBacking(physicalContext));
                            } catch (RuntimeException | LinkageError failure) {
                                adapterFailed(selection.adapter(), SITE_OPEN_BACKING, failure);
                                return Optional.empty();
                            }
                        });
            }
            // SOPH-LABELS (review-01 MAJOR-1): the adapter's own name for the block this open admitted, read once.
            // A naming failure is never an adapter failure, so it never skips the open; empty keeps today's label.
            Optional<String> adapterLabel = handlerBacking.isPresent() && handlerPosition != null
                    ? adapterLabel(selection.adapter(), new MenuAdapterContext(menu, player, false)) : Optional.empty();

            familyStep = "access target";
            if ((strategy == ObservationStrategy.AUTHORITATIVE_OPERATION
                    || (selection.adapter().usesIndependentBackingTarget() && handlerBacking.isPresent()))
                    && accessTracking) {
                try {
                    authoritativeAccessTarget =
                            selection.adapter().resolveContainerAccessTarget(
                                    new MenuAdapterContext(menu, player, false));
                } catch (RuntimeException | LinkageError failure) {
                    adapterFailed(selection.adapter(), SITE_OPEN_ACCESS_TARGET, failure);
                    NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                    return;
                }
            }

            Optional<PhysicalContainerLocationBinding> physicalLocation = Optional.empty();
            familyStep = "location";
            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
                if (selection.adapter().usesIndependentBackingTarget()) {
                    if (independentTarget.isPresent()
                            && !independentAccess(player, selection.adapter(), independentTarget.orElseThrow())) {
                        if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                        return;
                    }
                } else if (selection.adapter() instanceof VanillaEnderChestMenuAdapter) {
                    if (recent != null && !stationaryNativeAccess(player.level(), recent.pos)) {
                        if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                        return;
                    }
                } else {
                    Level originalLevel = player.level();
                    if (selection.adapter().usesHandlerBackedView()) {
                        if (handlerPosition != null && handlerBacking.isPresent()) {
                            MenuPhysicalBacking backing = handlerBacking.orElseThrow();
                            ContainerTarget nativeTarget = ContainerTarget.block(originalLevel.dimension().location().toString(),
                                    handlerPosition, chosenLabel(adapterLabel,
                                            () -> physicalContainerLabel(player, handlerPosition, clickLabel)),
                                    backing.backingContextKind(), backing.targetIdentity());
                            physicalLocation = PhysicalContainerLocationBinding.capture(originalLevel, nativeTarget,
                                    backing.ownershipMembers(), () -> player.level() == originalLevel
                                            && player.serverLevel().getEntity(player.getUUID()) == player
                                            && player.containerMenu == menu && backing.isCurrent());
                        }
                    } else if (physical.isPresent()) {
                        WholeMenuPhysicalTargetResolver.ResolvedTarget resolved = physical.orElseThrow();
                        ContainerTarget nativeTarget = ContainerTarget.block(originalLevel.dimension().location().toString(),
                                resolved.accessPosition(), physicalContainerLabel(player, resolved.accessPosition(),
                                        openedByBacking || recent == null ? null : recent.label),
                                resolved.backingContextKind(), resolved.stableContextKey());
                        List<Slot> originalSlots = List.copyOf(menu.slots);
                        physicalLocation = PhysicalContainerLocationBinding.capture(originalLevel, nativeTarget,
                                resolved.ownershipMembers(), () -> currentPhysicalMenu(player, menu, originalLevel,
                                        resolved, originalSlots));
                    }
                    if (physicalLocation.isEmpty()) {
                        if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                        return;
                    }
                }
            }

            familyStep = "access row";
            if (adapterFailedSince(adapterFailures)) {
                if (accessTracking) NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                return;
            }
            if (accessTracking && selection.adapter() != HELD_ITEM) {
                Optional<ContainerAccessTargetSnapshot> accessTarget = resolveAccessTarget(
                        player,
                        menu,
                        recent,
                        physical,
                        openedByBacking,
                        selection,
                        strategy,
                        adapterPhysicalTarget,
                        authoritativeAccessTarget,
                        handlerBacking,
                        physicalLocation,
                        adapterLabel);
                if (accessTarget.isPresent()) {
                    if (selection.adapter().usesCapturedAccessAuthority()) {
                        Optional<BooleanSupplier> guard = captureExactAccessGuard(player, menu, selection.adapter());
                        if (guard.isPresent()) {
                            NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                                    accessTarget.orElseThrow(), guard.orElseThrow());
                        } else {
                            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                        }
                    } else if (selection.adapter().usesMovingBackingTarget()) {
                        Optional<BooleanSupplier> guard = captureMovingAccessGuard(player, menu, selection.adapter(),
                                handlerBacking, authoritativeAccessTarget.map(MenuAccessTarget::target));
                        if (guard.isPresent()) {
                            NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                                    accessTarget.orElseThrow(), guard.orElseThrow());
                        } else {
                            // Motion history is an access requirement; current committed
                            // custody can remain provable without an OPEN/CLOSE witness.
                            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                        }
                    } else if (physicalLocation.isPresent()) {
                        NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                                accessTarget.orElseThrow(), physicalLocation.orElseThrow().accessGuard());
                    } else if (OptionalMenuAdapterLoader.isLootrMenu(new MenuAdapterContext(menu, player, false))) {
                        // A private inventory may be refreshed/replaced without replacing its menu.
                        // Retain the exact original owner binding even when transactions are disabled.
                        if (handlerBacking.isEmpty()) return;
                        NeoForgeContainerAccessAuditBridge.observeOpen(
                                player, menu, accessTarget.orElseThrow(), handlerBacking.orElseThrow()::isCurrent);
                    } else if (authoritativeAccessTarget.map(MenuAccessTarget::accessPoint).orElse(false)) {
                        // Access rows B65/B66 (Owner decision 4 A, 11-14; design 4.3): an access point is recorded
                        // only with its close guard, whatever the strategy (it never takes the unguarded path below).
                        // A failure in here never stops item tracking for this open: the failures it counted are
                        // added to this open's baseline.
                        adapterFailures += observeAccessPointOpen(player, menu, selection.adapter(),
                                accessTarget.orElseThrow(), authoritativeAccessTarget.orElseThrow());
                    } else if (authoritativeAccessTarget.filter(access -> standsInTheWorld(access.target())).isPresent()) {
                        // A ship may carry the block on while its screen is open. Only the ship of the opening is asked at
                        // the close: another one may lie at the same address by then.
                        var frame = PhysicalContainerLocationBinding.frame(player, authoritativeAccessTarget.orElseThrow().target());
                        NeoForgeContainerAccessAuditBridge.observeOpen(player, menu, accessTarget.orElseThrow(), () -> true,
                                () -> { }, opened -> frame.map(ship -> !ship.moving() ? opened : ship.currentLocation()
                                        .map(now -> opened.at(now.position())).orElse(null)).orElse(null));
                    } else {
                        NeoForgeContainerAccessAuditBridge.observeOpen(
                                player, menu, accessTarget.orElseThrow());
                    }
                } else {
                    NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                }
            }

            familyStep = "session";
            if (!transactionTracking) return;
            if (adapterFailedSince(adapterFailures)) return;
            if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(selection.adapterId())) return;
            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
                if (selection.adapter() instanceof VanillaEnderChestMenuAdapter) {
                    if (recent == null
                            || !VanillaEnderChestMenuAdapter.isActiveChestAt(player, player.level(), recent.pos)) {
                        return;
                    }
                    Container container = player.getEnderChestInventory();
                    ContainerTarget target = ContainerTarget.block(
                            recent.dimension.location().toString(),
                            recent.pos,
                            physicalContainerLabel(player, recent.pos, recent.label),
                            BackingContextKind.PLAYER_BOUND,
                            "minecraft:ender_chest:" + player.getUUID());
                    BoundedMenuInventoryView view = resolveContainerView(
                            menu, player, selection.adapter(), container, target.stableContextKey());
                    if (view == null) return;
                    openPhysicalSession(id, new Session(
                            menu, target, container, view, strategy, selection.adapter()));
                    return;
                }

                if (selection.adapter().usesHandlerBackedView()) {
                    if (selection.adapter().usesIndependentBackingTarget()) {
                        if (independentTarget.isEmpty() || handlerBacking.isEmpty()) {
                            if (accessTracking && selection.adapter() == HELD_ITEM) {
                                NeoForgeContainerAccessAuditBridge.unresolvedTarget();
                            }
                            return;
                        }
                        Session session = new Session(menu, independentTarget.orElseThrow(), null, null,
                                strategy, selection.adapter(), handlerBacking.orElseThrow());
                        openPhysicalSession(id, session);
                        if (selection.adapter() == HELD_ITEM) {
                            session.heldAccess = HELD_ITEM.captureHeldAccess(
                                    new MenuAdapterContext(menu, player, false)).orElse(null);
                            if (accessTracking) observeHeldItemAccess(player, session);
                        }
                        return;
                    }
                    if (handlerPosition == null || player.level().getBlockEntity(handlerPosition) == null
                            || handlerBacking.isEmpty()) {
                        return;
                    }
                    BlockPos pos = handlerPosition.immutable();
                    String label = chosenLabel(adapterLabel, () -> physicalContainerLabel(player, pos, clickLabel));
                    Optional<ContainerTarget> current = physicalLocation.orElseThrow().currentTarget();
                    // R2-menu (review-01 NIT-3): an adapter failure behind the binding's target is a skipped open.
                    if (current.isEmpty() && adapterFailedSince(adapterFailures)) return;
                    ContainerTarget target = current.orElseThrow();
                    Session session = new Session(menu, target, null, null, strategy, selection.adapter(),
                            handlerBacking.orElseThrow(), physicalLocation.orElseThrow());
                    session.digitalMinerBoundingUse = digitalMinerBoundingUse || machineReopened && machine.boundingUse;
                    openPhysicalSession(id, session);
                    LOGGER.debug("Using exact handler-backed adapter {} for {} at {} ({})",
                            EventTrailDiagnostics.sanitizeLogValue(selection.adapterId(), 96),
                            EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                            pos,
                            EventTrailDiagnostics.sanitizeLogValue(label, 160));
                    return;
                }

                if (physical.isEmpty()) return;
                WholeMenuPhysicalTargetResolver.ResolvedTarget resolved = physical.orElseThrow();
                BlockPos pos = resolved.accessPosition();
                String label = physicalContainerLabel(player, pos,
                        openedByBacking || recent == null ? null : recent.label);
                Optional<ContainerTarget> current = physicalLocation.orElseThrow().currentTarget();
                // R2-menu (review-01 NIT-3): an adapter failure behind the binding's target is a skipped open.
                if (current.isEmpty() && adapterFailedSince(adapterFailures)) return;
                ContainerTarget target = current.orElseThrow();
                BoundedMenuInventoryView view = resolveContainerView(
                        menu,
                        player,
                        selection.adapter(),
                        resolved.backingContainer(),
                        target.stableContextKey());
                if (view == null) return;
                openPhysicalSession(id, new Session(
                        menu,
                        target,
                        resolved.backingContainer(),
                        view,
                        strategy,
                        selection.adapter(),
                        null,
                        physicalLocation.orElseThrow()
                ));

                LOGGER.debug("Using action-scoped physical container tracking for {} at {} ({})",
                        EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64), pos,
                        EventTrailDiagnostics.sanitizeLogValue(label, 160));
                return;
            }

            if (strategy != ObservationStrategy.AUTHORITATIVE_OPERATION) return;
            if (authoritativeTarget.isEmpty()) {
                LOGGER.debug(
                        "Exact virtual adapter {} could not prove an access target for {}; tracking is disabled for this menu",
                        EventTrailDiagnostics.sanitizeLogValue(selection.adapterId(), 96),
                        EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
                return;
            }

            ContainerTarget resolvedTarget = authoritativeTarget.orElseThrow();
            SESSIONS.put(id, new Session(
                    menu,
                    resolvedTarget,
                    null,
                    null,
                    strategy,
                    selection.adapter()));

            LOGGER.debug("Using exact operation adapter {} for {} at {} ({})",
                    EventTrailDiagnostics.sanitizeLogValue(selection.adapterId(), 96),
                    EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                    resolvedTarget.accessPosition(),
                    EventTrailDiagnostics.sanitizeLogValue(resolvedTarget.label(), 160));
        } catch (Throwable t) {
            openFailed = true;
            discardSessionState(id);
            LOGGER.error("Failed to initialize unified container tracking for {} ({}); "
                            + "the session will not be attributed",
                    EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                    EventTrailDiagnostics.safeFailureSummary(t));
        } finally {
            if (family != null) familyOpenEnded(family, familyAdapterId, id, menu, familyMark, openFailed, familyStep);
        }
    }

    /**
     * Catch-all: a selection the registry refused, counted for each adapter family it names (a multiple match names
     * several). An id no family specification names (EventTrail's own vanilla adapters) is not a miss. Nothing it
     * throws reaches the open, short of a {@link VirtualMachineError}, which propagates unchanged (review-01 m-1).
     */
    private static void familySelectionRefused(MenuTransactionAdapterRegistry.Selection selection) {
        try {
            if (selection.adapterId() == null) return;
            // review-01 n-2, re-check m-3: the registry's frozen UNSUPPORTED_VERSION is never a game version. It comes
            // from an OFF or unbuilt guard, or from an adapter that is on but does not support this menu class (AE2).
            // GF-WARNINGS (B47): each family's miss names which of the three it is.
            boolean unsupportedVersion = AdapterMatch.UNSUPPORTED_VERSION.name().equals(selection.reason());
            EnumMap<AdapterKey, String> families = new EnumMap<>(AdapterKey.class);
            for (String adapterId : selection.adapterId().split(",")) {
                AdapterKey key = adapterKeyForId(adapterId);
                if (key != null && !families.containsKey(key)) {
                    families.put(key, unsupportedVersion ? unsupportedVersionCause(adapterId.trim(), key)
                            : selection.reason());
                }
            }
            families.forEach((key, reason) -> AdapterFamilyMisses.miss(key, AdapterFamilyMisses.Path.REFUSED, reason));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            catchAllFailed(failure);
        }
    }

    private static MenuTransactionAdapterRegistry.Selection selectAe2Machine(
            MenuAdapterContext context, Supplier<MenuTransactionAdapter> adapterFactory) {
        return selectBeside(context, adapterFactory, Ae2MachineMenuAdapter.ID, "AE2 machine adapter");
    }

    /**
     * The AE2 machine adapter for one of {@link #AE2_PROVEN_MACHINE_MENUS}, only when the block is the clicked one and
     * every slot of the screen is proven. Null leaves the screen to its usual handling, so a screen that fails the
     * proof keeps the "items not tracked" rows it has without this adapter; the failure is counted where it happens.
     */
    private static MenuTransactionAdapterRegistry.Selection provenAe2Machine(ServerPlayer player,
            AbstractContainerMenu menu, RecentTarget clicked, MenuAdapterContext selecting,
            Supplier<MenuTransactionAdapter> adapterFactory) {
        MenuTransactionAdapterRegistry.Selection selection = selectAe2Machine(selecting, adapterFactory);
        if (!selection.selected()) {
            familySelectionRefused(selection);
            return null;
        }
        MenuTransactionAdapter adapter = selection.adapter();
        MenuAdapterContext context = new MenuAdapterContext(menu, player, false);
        try {
            Optional<MenuPhysicalBlockTarget> block = adapter.resolvePhysicalBlockTarget(context);
            if (block.isEmpty() || clicked != null && !matchesResolvedPhysicalTarget(clicked, block)) return null;
            return MenuPhysicalBacking.resolve(menu, player.getInventory(), adapter.adapterId(), () -> {
                try {
                    return adapter.describePhysicalBacking(context);
                } catch (RuntimeException | LinkageError failure) {
                    adapterFailed(adapter, SITE_OPEN_BACKING, failure);
                    return Optional.empty();
                }
            }).isPresent() ? selection : null;
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_OPEN_TARGET, failure);
            return null;
        }
    }

    /** The mod's second adapter, for the few screens that its registered one can't read. */
    private static MenuTransactionAdapterRegistry.Selection selectBeside(
            MenuAdapterContext context, Supplier<MenuTransactionAdapter> adapterFactory, String id, String what) {
        String reason = what + " unavailable";
        try {
            MenuTransactionAdapter adapter = adapterFactory.get();
            if (adapter != null && adapter.match(context) == AdapterMatch.SUPPORTED) {
                return new MenuTransactionAdapterRegistry.Selection(
                        MenuTransactionAdapterRegistry.Outcome.SELECTED, adapter, id, null);
            }
        } catch (RuntimeException | LinkageError failure) {
            // This screen is independent of the registered terminal adapter and its fail-safe state.
            reason = what + " failed: " + EventTrailDiagnostics.safeFailureSummary(failure);
        }
        return new MenuTransactionAdapterRegistry.Selection(
                MenuTransactionAdapterRegistry.Outcome.BLOCKED, null, id, reason);
    }

    /**
     * Catch-all: a family's selected adapter took this open; no transaction session for this menu is one miss. Nothing
     * it throws reaches the open, short of a {@link VirtualMachineError}, which propagates unchanged (review-01 m-1).
     * A selected adapter found disabled at run time (the open's existing check after selection) is named as such
     * (re-check out-of-scope note). GF-WARNINGS (B47): {@code step} names the step of the open last entered (adapter
     * checks, target, backing, access target, location, access row, session), or is null before the first.
     */
    private static void familyOpenEnded(AdapterKey family, String adapterId, UUID id, AbstractContainerMenu menu,
            long mark, boolean openFailed, String step) {
        try {
            Session session = SESSIONS.get(id);
            if (session != null && isExactMenuIdentity(session.menu, menu)) return;
            String reason = openFailed ? "the open failed (see the error above)"
                    : adapterFailedSince(mark) ? "an adapter call failed during the open"
                    : OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapterId) ? "adapter disabled at run time"
                    : "target or backing not resolved";
            if (step != null) reason = reason + " (failed step: " + step + ")";
            AdapterFamilyMisses.miss(family, AdapterFamilyMisses.Path.UNRESOLVED, reason);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            catchAllFailed(failure);
        }
    }

    /**
     * GF-WARNINGS (B47): which of the three causes an UNSUPPORTED_VERSION refusal of {@code adapterId} (family
     * {@code key}) has. Reads the fail-safe and the published status only; changes nothing.
     */
    private static String unsupportedVersionCause(String adapterId, AdapterKey key) {
        OptionalIntegrationCompatibility.IntegrationState state;
        boolean unreadable = false;
        try {
            state = OptionalMenuAdapterLoader.compatibilitySnapshot().find(key);
        } catch (RuntimeException | LinkageError failure) {
            state = null;
            unreadable = true;
        }
        return unsupportedVersionCause(adapterId != null && adapterId.endsWith("compatibility-block"),
                AdapterFailSafe.switchedOff(key) || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapterId), state,
                unreadable);
    }

    /** B47 decision (test seam) for a published status that was read; see the four-argument form. */
    static String unsupportedVersionCause(boolean blocker, boolean off,
            OptionalIntegrationCompatibility.IntegrationState state) {
        return unsupportedVersionCause(blocker, off, state, false);
    }

    /**
     * B47 decision (test seam): a key switched OFF (or an adapter disabled at run time) is "adapter off"; a key whose
     * adapter could not be built (ADAPTER_UNAVAILABLE, the retry handle) is "adapter not built"; any other blocker
     * (the {@code <id>compatibility-block} form) or a status entry that is not in use is "adapter off"; an adapter
     * that is on and built answers it for a menu class it does not support. r3 (review-01 NIT-10): when the published
     * status could not be read ({@code unreadable}) and nothing above proves a cause, the cause is "not known" rather
     * than a guess of "menu not supported".
     */
    static String unsupportedVersionCause(boolean blocker, boolean off,
            OptionalIntegrationCompatibility.IntegrationState state, boolean unreadable) {
        if (off) return CATCH_ALL_ADAPTER_OFF;
        if (state != null && state.warningReason() == OptionalIntegrationCompatibility.WarningReason.ADAPTER_UNAVAILABLE) {
            return CATCH_ALL_ADAPTER_NOT_BUILT;
        }
        if (blocker || state != null && state.contractState() != OptionalIntegrationCompatibility.ContractState.ABSENT
                && !state.inUse()) {
            return CATCH_ALL_ADAPTER_OFF;
        }
        return unreadable ? CATCH_ALL_CAUSE_NOT_KNOWN : CATCH_ALL_MENU_NOT_SUPPORTED;
    }

    /**
     * Own-slot screens "opened" line (Owner decision A, 11-14), for a screen no adapter and no vanilla handling takes.
     * The OPEN row (its CLOSE is paired by the access bridge) is written only when the screen opened on the same server
     * tick as this player's use-click on that block, after that block's own use started (r5, Advisor M-1: the click is
     * armed at the BLOCK phase of NeoForge's item-on-block event, a spectator's at the click), no item use or later
     * click (whose handlers, another mod's included, run after the HIGHEST marks) could have opened it instead, the
     * clicked block and its block entity are still there, no slot of the screen shows another block's storage, and
     * either some slot is not provably the player's own inventory or the clicked block holds items the server can see
     * (Owner Q16 and decision 32 A: a screen with no slot, or only the player's own inventory, gets no row and is
     * counted NO_ITEM_SLOTS only when the clicked block also exposes no container and no item handler). F7 (KL-168,
     * Owner Q381 "F7: (1)."): also only when the click was the player's only counted input in its tick and the player
     * rides nothing with its own inventory screen (else OTHER_INPUT), and the other-block check reads through NeoForge's
     * sided, range and combined wrappers ({@link #slotStorageRefusal}). The click must still be going on and no event
     * listener or script may have opened the screen ({@link #openedByListener}; else NO_BLOCK_USE). The row names
     * the clicked block and carries the "items not tracked" provider; no item row is ever written for the screen. Any
     * other open gets no row and is counted (one WARN per reason per server start); it never blocks the menu. Returns
     * whether the OPEN was handed to the access bridge. Nothing it throws reaches the open short of a
     * {@link VirtualMachineError}, which propagates unchanged; a failed check is counted and writes nothing.
     */
    private static boolean itemsNotTrackedOpen(ServerPlayer player, AbstractContainerMenu menu, RecentTarget recent) {
        String clickedId = recent == null || RecentTarget.CLICK_UNREAD.equals(recent.blockId) ? null : recent.blockId;
        try {
            ItemsNotTrackedOpens.Refusal refusal = null;
            Level level = player.level();
            BlockEntity block = null;
            BlockItems blockItems = null;
            InputTick inputs = null;
            if (recent == null || recent.blockId == null) {
                refusal = ItemsNotTrackedOpens.Refusal.NO_BLOCK_CLICK;
            } else if (recent.tick == RecentTarget.NO_TICK || clickedId == null) {
                refusal = ItemsNotTrackedOpens.Refusal.CHECK_FAILED;
            } else if (recent.tick != currentTick(player)) {
                refusal = ItemsNotTrackedOpens.Refusal.LATER_TICK;
            } else if (!recent.armed) {
                refusal = ItemsNotTrackedOpens.Refusal.NO_BLOCK_USE;
            } else if (recent.itemMayOpen) {
                refusal = ItemsNotTrackedOpens.Refusal.ITEM_USE;
            } else if ((inputs = INPUT_TICKS.get(player.getUUID())) == null || inputs.tick() != recent.tick) {
                // F7 (KL-168): the click's own input was not counted (its count failed or was cleared).
                refusal = ItemsNotTrackedOpens.Refusal.CHECK_FAILED;
            } else if (inputs.count() > 1 || player.getVehicle() instanceof HasCustomInventoryScreen) {
                // F7 (KL-168, Owner Q381 "F7: (1)."): another input of this player in the click's tick could have
                // opened this screen; so could the inventory key while riding something with its own inventory screen
                // (that key's packet posts no event).
                refusal = ItemsNotTrackedOpens.Refusal.OTHER_INPUT;
            } else if ((block = level.getBlockEntity(recent.pos)) == null) {
                refusal = ItemsNotTrackedOpens.Refusal.NO_BLOCK_ENTITY;
            } else if (!clickedId.equals(canonicalBlockId(player, recent.pos))) {
                refusal = ItemsNotTrackedOpens.Refusal.BLOCK_CHANGED;
            } else if (WholeMenuPhysicalTargetResolver.xnetControllerAccessConflicts(menu, block, player.getInventory())) {
                refusal = ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
            } else if ((refusal = slotStorageRefusal(player, menu, level, recent.pos)) != null) {
                // F7 (KL-168): the refusal is set: OTHER_BLOCK, or CHECK_FAILED when a wrapper's field was unreadable.
            } else if (!hasSlotThatMayHoldThisBlocksItems(player, menu)
                    && !(blockItems = clickedBlockItems(level, recent.pos, block)).held()) {
                // Owner Q16: a screen that stores no items writes no OPEN or CLOSE row. Decision 32 A: only when the
                // clicked block also holds no items the server can see (no container, no item handler).
                refusal = ItemsNotTrackedOpens.Refusal.NO_ITEM_SLOTS;
            } else if (openedByListener()) {
                refusal = ItemsNotTrackedOpens.Refusal.NO_BLOCK_USE;
            }
            if (refusal == null) {
                BlockPos pos = recent.pos;
                BlockEntity opened = block;
                // A lectern's screen has no adapter, but its one item move, the book taken, is logged by LecternTakes.
                boolean lectern = LecternTakes.watches(menu, opened);
                String key = physicalContextKey(level.dimension(), pos);
                ContainerTarget nativeTarget = ContainerTarget.block(level.dimension().location().toString(), pos,
                        containerAccessDisplayLabel(player, pos, recent.label), BackingContextKind.WORLD_BLOCK,
                        lectern ? key : ITEMS_NOT_TRACKED_KEY + key + ":" + clickedId);
                // The CLOSE row's guard (review-01 NIT-2: with the player-entity check the two physical guards carry).
                Optional<PhysicalContainerLocationBinding> binding = PhysicalContainerLocationBinding.capture(level,
                        nativeTarget, List.of(opened), () -> player.level() == level
                                && player.serverLevel().getEntity(player.getUUID()) == player
                                && player.containerMenu == menu && level.getBlockEntity(pos) == opened);
                Optional<ContainerTarget> current = binding.flatMap(PhysicalContainerLocationBinding::currentTarget);
                if (binding.isEmpty() || current.isEmpty()) {
                    refusal = ItemsNotTrackedOpens.Refusal.NOT_BOUND;
                } else {
                    ContainerTarget accessTarget = current.orElseThrow();
                    if (usesWhiteOvenBlockLabel(player, pos, clickedId, accessTarget)) {
                        accessTarget = ContainerTarget.block(accessTarget.dimensionId(), accessTarget.accessPosition(),
                                physicalContainerLabel(player, pos, recent.label), accessTarget.backingContextKind(),
                                accessTarget.stableContextKey());
                    }
                    ContainerAccessTargetSnapshot target = ContainerAccessTargetSnapshot.from(accessTarget,
                            clickedId, lectern ? STANDARD_PHYSICAL.adapterId()
                                    : ContainerAccessPayloadCodec.ITEMS_NOT_TRACKED_PROVIDER);
                    NeoForgeContainerAccessAuditBridge.observeOpen(player, menu, target,
                            binding.orElseThrow().accessGuard());
                    // review-01 NIT-1: counted once the bridge returned, so a failure there is never also "written".
                    if (!lectern) ItemsNotTrackedOpens.written();
                    if (blockItems != null && blockItems.unreadable() != null) {
                        // Decision 32 A: kept because the clicked block's item handler could not be read.
                        ItemsNotTrackedOpens.blockItemsUnread(clickedId, screenId(menu), blockItems.unreadable());
                    }
                    return true;
                }
            }
            ItemsNotTrackedOpens.refused(refusal, clickedId, screenId(menu));
            return false;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            ItemsNotTrackedOpens.refused(ItemsNotTrackedOpens.Refusal.CHECK_FAILED, clickedId, null);
            return false;
        }
    }

    private static final StackWalker OPENER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /**
     * Whether an event listener or a script opened the screen that is opening now: one stands between the {@code
     * openMenu} call and the game's handling of the click. In the clicked block's own use there is none. The listeners
     * of the open event itself, EventTrail's among them, are called by {@code openMenu} and don't count.
     */
    private static boolean openedByListener() {
        return OPENER.walk(stack -> stack
                .dropWhile(frame -> !frame.getMethodName().equals("openMenu")
                        || !Player.class.isAssignableFrom(frame.getDeclaringClass()))
                .takeWhile(frame -> frame.getDeclaringClass() != ServerPlayerGameMode.class)
                .anyMatch(frame -> DirectStoreActions.isListener(frame.getClassName())));
    }

    /**
     * Own-slot "opened" line: OTHER_BLOCK when a slot of the menu visibly holds another block's storage (a block entity
     * at another position or in another level, directly or through a SlotItemHandler), a double container, or a null
     * slot, or when the menu has more slots than are ever checked; null when none does. A slot whose storage shows no
     * block (the mod's own slot object or handler) says nothing either way. F7 (KL-168, Owner Q381 "F7: (1)."): NeoForge's
     * InvWrapper, SidedInvWrapper, RangedWrapper and CombinedInvWrapper (and their subclasses, read through the
     * NeoForge class's own field) are unwrapped, also inside one another, so a slot over another block through them is
     * refused too; more than {@link #MAX_UNWRAP_DEPTH} wrappers inside one another, or more wrappers in one menu than it
     * may have slots, is refused as too many to check. A wrapper whose field could not be opened or read cannot be
     * checked: CHECK_FAILED (that screen gets no line).
     */
    private static ItemsNotTrackedOpens.Refusal slotStorageRefusal(ServerPlayer player, AbstractContainerMenu menu,
            Level level, BlockPos pos) {
        List<Slot> slots = menu.slots;
        if (slots.size() > MAX_MENU_DESCRIPTORS) return ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
        StorageWalk walk = new StorageWalk(player.getInventory(), level, pos, wrapperFields());
        try {
            for (Slot slot : slots) {
                if (slot == null) return ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
                Object storage = slot instanceof SlotItemHandler handlerSlot
                        ? handlerSlot.getItemHandler()
                        : slot.container;
                ItemsNotTrackedOpens.Refusal refusal = walk.refusal(storage, 0);
                if (refusal != null) return refusal;
            }
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return ItemsNotTrackedOpens.Refusal.CHECK_FAILED;
        }
        return null;
    }

    /** F7 (KL-168): how many NeoForge wrappers may hold one another in one slot before it is too many to check. */
    static final int MAX_UNWRAP_DEPTH = 8;

    /**
     * F7 (KL-168): one menu's walk through its slots' storage. A wrapper already found to show no other block (one
     * wrapper behind many slots) is not walked again; at most {@code MAX_MENU_DESCRIPTORS} wrappers are unwrapped per
     * menu.
     */
    private static final class StorageWalk {
        private final Inventory inventory;
        private final Level level;
        private final BlockPos pos;
        private final WrapperFields fields;
        private final Map<Object, Boolean> cleared = new IdentityHashMap<>();
        private int unwrapped;

        StorageWalk(Inventory inventory, Level level, BlockPos pos, WrapperFields fields) {
            this.inventory = inventory;
            this.level = level;
            this.pos = pos;
            this.fields = fields;
        }

        ItemsNotTrackedOpens.Refusal refusal(Object shown, int depth) throws ReflectiveOperationException {
            Object storage = FramingTableScreen.tableOf(shown);
            if (storage == null || storage == inventory) return null;
            if (storage instanceof CompoundContainer) return ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
            if (storage instanceof BlockEntity other) {
                return other.getLevel() == level && pos.equals(other.getBlockPos())
                        ? null
                        : ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
            }
            if (!(storage instanceof InvWrapper || storage instanceof SidedInvWrapper
                    || storage instanceof RangedWrapper || storage instanceof CombinedInvWrapper)) {
                return null;
            }
            if (cleared.containsKey(storage)) return null;
            if (depth >= MAX_UNWRAP_DEPTH || ++unwrapped > MAX_MENU_DESCRIPTORS) {
                return ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
            }
            ItemsNotTrackedOpens.Refusal refusal = unwrap(storage, depth + 1);
            if (refusal == null) cleared.put(storage, Boolean.TRUE);
            return refusal;
        }

        private ItemsNotTrackedOpens.Refusal unwrap(Object wrapper, int depth) throws ReflectiveOperationException {
            if (wrapper instanceof InvWrapper invWrapper) return refusal(invWrapper.getInv(), depth);
            if (wrapper instanceof SidedInvWrapper) return refusalThrough(fields.sidedContainer(), wrapper, depth);
            if (wrapper instanceof RangedWrapper) return refusalThrough(fields.rangedCompose(), wrapper, depth);
            Field parts = fields.combinedParts();
            if (parts == null || !(parts.get(wrapper) instanceof Object[] handlers)) {
                return ItemsNotTrackedOpens.Refusal.CHECK_FAILED;
            }
            if (handlers.length > MAX_MENU_DESCRIPTORS) return ItemsNotTrackedOpens.Refusal.OTHER_BLOCK;
            for (Object part : handlers) {
                ItemsNotTrackedOpens.Refusal refusal = refusal(part, depth);
                if (refusal != null) return refusal;
            }
            return null;
        }

        private ItemsNotTrackedOpens.Refusal refusalThrough(Field field, Object wrapper, int depth)
                throws ReflectiveOperationException {
            if (field == null) return ItemsNotTrackedOpens.Refusal.CHECK_FAILED;
            return refusal(field.get(wrapper), depth);
        }
    }

    /**
     * Owner Q16 ("Opening a screen that stores no items writes no OPEN or CLOSE row"): true when some slot of the menu
     * is not provably this player's own inventory, so its storage may be the clicked block's. False for a menu with no
     * slot at all, or one whose every slot is provably the player's own inventory (such a screen stores no items). A
     * slot whose storage proves nothing (the mod's own slot object) and a null slot count as possibly the block's.
     */
    private static boolean hasSlotThatMayHoldThisBlocksItems(ServerPlayer player, AbstractContainerMenu menu) {
        Inventory inventory = player.getInventory();
        WrapperFields fields = wrapperFields();
        for (Slot slot : menu.slots) {
            if (slot == null || !isPlayersOwnInventorySlot(slot, inventory, fields)) return true;
        }
        return false;
    }

    /**
     * Owner decision 32 A: true when the clicked block holds items the server can see, so a screen whose slots show
     * only the player's own inventory (or that has no slot) keeps its "items not tracked" line. That is when its block
     * entity is a vanilla {@link Container}, or the block exposes NeoForge's item handler capability at its position,
     * on the null side or any side. A lookup that throws counts as holding items (the line is kept, the true row); the
     * caller counts it once the line is written, with one WARN per server start. A {@link VirtualMachineError}
     * propagates unchanged. Terminals are never told apart by slots, class names or mod ids.
     */
    private static BlockItems clickedBlockItems(Level level, BlockPos pos, BlockEntity block) {
        if (block instanceof Container) return BlockItems.HELD;
        try {
            BlockState state = level.getBlockState(pos);
            if (level.getCapability(Capabilities.ItemHandler.BLOCK, pos, state, block, null) != null) {
                return BlockItems.HELD;
            }
            for (Direction side : Direction.values()) {
                if (level.getCapability(Capabilities.ItemHandler.BLOCK, pos, state, block, side) != null) {
                    return BlockItems.HELD;
                }
            }
            return BlockItems.NONE;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            return new BlockItems(true, unreadable);
        }
    }

    /**
     * Decision 32 A: whether the clicked block holds items the server can see; {@code unreadable} is the failure when
     * its item handler could not be read (it then counts as holding items, and is counted once the line is written).
     */
    private record BlockItems(boolean held, Throwable unreadable) {
        static final BlockItems HELD = new BlockItems(true, null);
        static final BlockItems NONE = new BlockItems(false, null);
    }

    /**
     * True only when {@code slot} provably shows {@code inventory}: its container is that inventory, or it is a
     * {@link SlotItemHandler} over a handler {@link #wrapsInventory} proves. Nothing else proves it. A slot whose
     * container is the player's inventory is trusted whatever the slot's class, as {@link #slotStorageRefusal}
     * trusts it (review-01 NIT-3: vanilla's armor and offhand slots are such subclasses).
     */
    private static boolean isPlayersOwnInventorySlot(Slot slot, Inventory inventory, WrapperFields fields) {
        if (slot.container == inventory) return true;
        return slot instanceof SlotItemHandler handlerSlot
                && wrapsInventory(handlerSlot.getItemHandler(), inventory, fields, 0);
    }

    /** review-01 MINOR-1: how many range or combined wrappers may hold one another before nothing is proven. */
    private static final int MAX_WRAPPER_DEPTH = 2;

    /**
     * True only when {@code handler} provably shows {@code inventory}, by exact class (a subclass proves nothing):
     * {@link InvWrapper} over it; {@link PlayerMainInvWrapper} or {@link PlayerArmorInvWrapper} of it (their public
     * getter); {@link EntityHandsInvWrapper} or {@link EntityArmorInvWrapper} of its own player (their protected entity
     * field); and, while fewer than {@link #MAX_WRAPPER_DEPTH} wrappers hold it, {@link RangedWrapper} or
     * {@link PlayerOffhandInvWrapper} whose composed handler is proven (their private compose field), or
     * {@link CombinedInvWrapper} or {@link PlayerInvWrapper} with at least one part and every part proven (their
     * protected parts field). A field that could not be opened, or read, proves nothing, so that screen keeps its line.
     */
    private static boolean wrapsInventory(IItemHandler handler, Inventory inventory, WrapperFields fields, int depth) {
        if (handler == null) return false;
        Class<?> type = handler.getClass();
        if (type == InvWrapper.class) return ((InvWrapper) handler).getInv() == inventory;
        if (type == PlayerMainInvWrapper.class) return ((PlayerMainInvWrapper) handler).getInventoryPlayer() == inventory;
        if (type == PlayerArmorInvWrapper.class) {
            return ((PlayerArmorInvWrapper) handler).getInventoryPlayer() == inventory;
        }
        try {
            if (type == EntityHandsInvWrapper.class || type == EntityArmorInvWrapper.class) {
                Field entity = fields.equipmentEntity();
                return entity != null && inventory.player != null && entity.get(handler) == inventory.player;
            }
            if (depth >= MAX_WRAPPER_DEPTH) return false;
            if (type == RangedWrapper.class || type == PlayerOffhandInvWrapper.class) {
                Field compose = fields.rangedCompose();
                return compose != null && compose.get(handler) instanceof IItemHandler inner
                        && wrapsInventory(inner, inventory, fields, depth + 1);
            }
            if (type == CombinedInvWrapper.class || type == PlayerInvWrapper.class) {
                Field parts = fields.combinedParts();
                if (parts == null || !(parts.get(handler) instanceof IItemHandlerModifiable[] handlers)
                        || handlers.length == 0) {
                    return false;
                }
                for (IItemHandlerModifiable part : handlers) {
                    if (!wrapsInventory(part, inventory, fields, depth + 1)) return false;
                }
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            return false;
        }
        return false;
    }

    /**
     * NeoForge's wrapper fields that have no getter: {@link CombinedInvWrapper}'s parts, {@link RangedWrapper}'s
     * composed handler and {@link EntityEquipmentInvWrapper}'s entity; F7 (KL-168): and {@link SidedInvWrapper}'s
     * container. Each is null when it could not be opened (nothing is proven through it then, and a slot the
     * other-block check must read through it is CHECK_FAILED).
     */
    record WrapperFields(Field combinedParts, Field rangedCompose, Field equipmentEntity, Field sidedContainer) {
        /** The three fields before F7; the sided container's field is then not opened. */
        WrapperFields(Field combinedParts, Field rangedCompose, Field equipmentEntity) {
            this(combinedParts, rangedCompose, equipmentEntity, null);
        }
    }

    /** Test seam (review-01 MINOR-2): the fields the wrapper checks read instead of the opened ones; null restores. */
    private static volatile WrapperFields wrapperFieldsForTests;

    static void useWrapperFieldsForTests(WrapperFields fields) {
        wrapperFieldsForTests = fields;
    }

    private static WrapperFields wrapperFields() {
        WrapperFields forTests = wrapperFieldsForTests;
        return forTests != null ? forTests : NeoForgeWrapperFields.OPENED;
    }

    /** Opens each field once per JVM (this holder's initializer), so a field that failed warns once per JVM. */
    private static final class NeoForgeWrapperFields {
        static final WrapperFields OPENED = new WrapperFields(
                openWrapperField(CombinedInvWrapper.class, "itemHandler", UNWRAP_FIELD_CONSEQUENCE, LOGGER::warn),
                openWrapperField(RangedWrapper.class, "compose", UNWRAP_FIELD_CONSEQUENCE, LOGGER::warn),
                openWrapperField(EntityEquipmentInvWrapper.class, "entity", LOGGER::warn),
                openWrapperField(SidedInvWrapper.class, "inv", UNWRAP_FIELD_CONSEQUENCE, LOGGER::warn));

        private NeoForgeWrapperFields() {
        }
    }

    /**
     * {@code owner}'s field {@code name}, opened with trySetAccessible (the code's existing pattern), or null when it
     * cannot be opened; then one WARN naming the class and field goes to {@code warn} (review-01 MINOR-2). It never
     * throws short of a {@link VirtualMachineError}.
     */
    static Field openWrapperField(Class<?> owner, String name, Consumer<String> warn) {
        return openWrapperField(owner, name, PLAYER_ONLY_FIELD_CONSEQUENCE, warn);
    }

    /** The WARN's consequence for a field only the player's-own-inventory proof reads (the entity field). */
    static final String PLAYER_ONLY_FIELD_CONSEQUENCE = "a screen whose slots show the player's own inventory through"
            + " that NeoForge wrapper keeps its \"items not tracked\" opened line";
    /**
     * F7 (KL-168): the WARN's consequence for a field the other-block check reads (the parts, composed handler and
     * sided container fields). DRAFT TEXT for the Owner.
     */
    static final String UNWRAP_FIELD_CONSEQUENCE = "a screen with a slot shown through that NeoForge wrapper gets no"
            + " \"items not tracked\" opened line, because it cannot be checked for another block's storage (counted"
            + " as a check that could not be read)";

    /** As {@link #openWrapperField(Class, String, Consumer)}, with the WARN's {@code consequence} (F7). */
    static Field openWrapperField(Class<?> owner, String name, String consequence, Consumer<String> warn) {
        Field field = null;
        try {
            Field declared = owner.getDeclaredField(name);
            if (declared.trySetAccessible()) field = declared;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            field = null;
        }
        if (field == null) {
            try {
                warn.accept("EventTrail could not open the field " + name + " of " + owner.getName() + "; "
                        + consequence);
            } catch (RuntimeException | LinkageError ignored) {
                // Only a WARN; the holder's initializer never throws.
            }
        }
        return field;
    }

    /** The menu type's registry id, for a WARN only; null when the menu has none. */
    private static String screenId(AbstractContainerMenu menu) {
        try {
            var key = BuiltInRegistries.MENU.getKey(menu.getType());
            return key == null ? null : key.toString();
        } catch (RuntimeException | LinkageError unknown) {
            return null;
        }
    }

    /**
     * Catch-all (review-01 m-1): its own check or count failed; one rate-limited WARN, the open is unchanged. The text
     * claims nothing about the menu or its rows: the failure can come before the check knows either (re-check n-7).
     */
    private static void catchAllFailed(Throwable failure) {
        try {
            CATCH_ALL_FAILED.acquire().ifPresent(emission -> LOGGER.warn(
                    "EventTrail's unrecorded-menu catch-all could not check or count a container open ({}); the open "
                            + "is unchanged; suppressed {} such failure(s) since the last warning",
                    EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            // Never rethrown.
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onContainerClose(PlayerContainerEvent.Close event) {
        // R2-menu: the outermost catch of this entry point.
        try {
            closeContainer(event);
        } catch (Throwable failure) {
            entryFailed("container close", eventPlayer(event), failure);
        }
    }

    private static void closeContainer(PlayerContainerEvent.Close event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        // fix-3: an untracked synthetic actor touches no state keyed by the (possibly shared) UUID it carries.
        // GF-FAKEPLAYER-ID: the close of an admitted session is type-only; it can run after PlayerList removal.
        if (!trackedActorType(player)) return;

        AbstractContainerMenu menu = event.getContainer();
        Session active = SESSIONS.get(player.getUUID());
        boolean heldAccessFromAnotherObject = active != null && active.menu == menu
                && active.heldAccessOpener != null && active.heldAccessOpener != player;
        if (!heldAccessFromAnotherObject) NeoForgeContainerAccessAuditBridge.observeClose(player, menu);

        Session session = SESSIONS.get(player.getUUID());
        if (session == null || !isExactMenuIdentity(session.menu, menu)) return;
        NeoForgeItemDropAuditBridge.observeMenuClosed(player, menu);
        if (!SESSIONS.remove(player.getUUID(), session)) return;
        PayloadMenuSwitch window = PAYLOAD_MENU_SWITCH.get();
        if (window != null) window.closed(player, menu, session);
        clearActiveAuthoritativeForSession(session);
        if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
            // GF-WARNINGS (GF-QUICKMOVE carry): items held from the device at this close are counted, not dropped
            // silently.
            if (session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent()) {
                closeCursorUntraced(session, "adapter-disabled");
            }
            session.clearActionState();
            return;
        }

        if (session.strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
            RobitInputClose robitClose = session.robitInputClose;
            resolveRobitInputClose(player, session);
            resolvePhysicalClose(player, session, robitClose);
        }
    }

    /*
     * These are non-container changes to the player's inventory that can happen
     * while a menu is open. Resyncing after them prevents the fallback from
     * incorrectly calling them deposits/withdrawals.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onCrafted(PlayerEvent.ItemCraftedEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) resync(player);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onSmelted(PlayerEvent.ItemSmeltedEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) resync(player);
    }

    /*
     * NeoForge removes the stack from inventory even when a toss is cancelled.
     * This handler writes no audit row; it resyncs that real possession change.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onItemToss(ItemTossEvent event) {
        if (event.getPlayer() instanceof ServerPlayer player) resync(player);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onItemPickup(ItemEntityPickupEvent.Post event) {
        if (event.getPlayer() instanceof ServerPlayer player) resync(player);
    }

    /**
     * Resynchronizes physical-menu evidence after another proven operation
     * changes the player's inventory. Some legitimate partial item pickups do
     * not emit NeoForge's pickup Post event, so the exact insertion boundary
     * calls this directly once it proves a real possession gain.
     */
    public static void onCommittedPlayerInventoryMutation(ServerPlayer player) {
        if (player != null) resync(player);
    }

    public static void onPlayerLogout(UUID playerId) {
        SESSIONS.remove(playerId);
        RECENT_TARGETS.remove(playerId);
        MACHINE_SCREENS.remove(playerId);
        INPUT_TICKS.remove(playerId);
        NeoForgeContainerAccessAuditBridge.onPlayerLogout(playerId);
        ActionToken active = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (active != null && active.playerId.equals(playerId)) {
            active.abortAuthoritative();
            ACTIVE_AUTHORITATIVE_ACTION.remove();
        }
    }

    /**
     * deathdrop-fix-01 (Owner 3:40 AM and 4:47 AM 11-28, item 3): a take from the device onto the cursor is held as
     * escrow until a later click or a live close writes it. Whatever closes the screen, when the close puts the cursor
     * on the ground ({@link #cursorFallsOnClose}: a death, a disconnect, a dimension change, or a live close whose
     * inventory cannot take the stack), the drop window records that drop, so the take is published here first:
     * exactly one WITHDRAWAL, then the drop. The menu-close hooks call this before the drop window opens; the logout
     * cleanup calls it before it removes the session (vanilla fires the logout event before it closes the screen). A
     * close that returns the cursor to the inventory is not touched (resolvePhysicalClose writes that take as before),
     * and neither is a close inside a click (resolvePhysicalClose counts that one as before).
     *
     * <p>Every other outcome with a held take clears the escrow, so no later point can write it again: a refused take
     * is counted as a close-cursor drop (as resolvePhysicalClose counts its refusals), and a capture-gate refusal is
     * counted by the gate. The R2-menu outermost catch applies.</p>
     */
    public static void publishHeldTakeBeforeForcedClose(ServerPlayer player) {
        try {
            captureRobitInputClose(player);
            heldTakeBeforeForcedClose(player, PRODUCTION_FORCED_CLOSE_IO);
            handedBackBeforeClose(player);
        } catch (Throwable failure) {
            entryFailed("forced close", player, failure);
        }
    }

    /**
     * Every close of the open screen comes through here before the screen gives anything back. What still lies in cells
     * that only this player's screen has then leaves the block for the player: one take of each stack, as it is now.
     */
    private static void handedBackBeforeClose(ServerPlayer player) {
        Session session = player == null ? null : SESSIONS.get(player.getUUID());
        if (session == null || session.handedBack || !session.isAe2Machine() || !trackedActorType(player)
                || !isExactMenuIdentity(session.menu, player.containerMenu)
                || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) return;
        List<ItemStack> left;
        try {
            left = session.adapter.handedBackOnClose(new MenuAdapterContext(session.menu, player, false));
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_CAPTURE, failure);
            return;
        }
        if (left.isEmpty()) return;
        // A death, a disconnect and a dimension change close the screen twice; the first one is this take.
        session.handedBack = true;
        Optional<ContainerTarget> target = currentPhysicalTarget(player, session)
                .or(() -> lostStoreOfTheHeldTake(player, session));
        // A mod's own packet can open another screen (a key for a backpack); it proves nothing about what it moved first.
        ActionToken packet = session.screenPacket;
        if (session.actionInProgress && (packet == null || !besideUnmoved(packet, session)) || target.isEmpty()) {
            reportUnattributableAction(session.adapter, "handed back on close");
            return;
        }
        if (!EventTrailManager.getInstance().admitCapture()) return;
        long sequence = session.nextActionSequence();
        publishTransfers(player, left.stream().map(stack -> physicalTransferEvidence(player, session, sequence,
                new PhysicalInventoryRoleResolver.RoleTransfer(TransactionDirection.WITHDRAWAL,
                        InventoryItemIdentity.of(stack), stack.getCount(), InventorySlotRole.STORAGE),
                target.orElseThrow())).toList());
    }

    /** What {@link #heldTakeBeforeForcedClose} did; a refusal names the failed check. */
    enum ForcedCloseTake {
        CURSOR_STAYS, UNTRACKED, NO_SESSION, NOT_HELD, IN_CLICK, PUBLISHED, CAPTURE_REFUSED,
        ADAPTER_DISABLED("adapter-disabled"), ESCROW_INCOMPLETE("escrow-incomplete"),
        ESCROW_MISMATCH("escrow-mismatch"), CURSOR_UNREADABLE("cursor-unreadable"),
        NOT_ON_CURSOR("not-on-cursor"), TARGET_LOST("target-lost"), ADAPTER_FAILED("adapter-failed");

        private final String untracedDetail;

        ForcedCloseTake() {
            this(null);
        }

        ForcedCloseTake(String untracedDetail) {
            this.untracedDetail = untracedDetail;
        }

        String untracedDetail() {
            return untracedDetail;
        }
    }

    /** deathdrop-fix-01 test seam: the capture gate, the current target and the publish of the take. */
    interface ForcedCloseIo {
        boolean admitCapture();

        Optional<ContainerTarget> target(Supplier<Optional<ContainerTarget>> current);

        void publish(ServerPlayer player, InventoryTransactionEvidence take);
    }

    private static final ForcedCloseIo PRODUCTION_FORCED_CLOSE_IO = new ForcedCloseIo() {
        @Override
        public boolean admitCapture() {
            return EventTrailManager.getInstance().admitCapture();
        }

        @Override
        public Optional<ContainerTarget> target(Supplier<Optional<ContainerTarget>> current) {
            return current.get();
        }

        @Override
        public void publish(ServerPlayer player, InventoryTransactionEvidence take) {
            publishTransfers(player, List.of(take));
        }
    };

    static ForcedCloseTake heldTakeBeforeForcedClose(ServerPlayer player, ForcedCloseIo io) {
        if (player == null || !cursorFallsOnClose(player)) return ForcedCloseTake.CURSOR_STAYS;
        // GF-FAKEPLAYER-ID: as the close of an admitted session, type-only.
        if (!trackedActorType(player)) return ForcedCloseTake.UNTRACKED;
        Session session = SESSIONS.get(player.getUUID());
        if (session == null
                || session.strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL
                || !isExactMenuIdentity(session.menu, player.containerMenu)) {
            return ForcedCloseTake.NO_SESSION;
        }
        if (session.cursorEscrow.isEmpty() && session.cursorRoleEscrow.isEmpty()) return ForcedCloseTake.NOT_HELD;
        if (session.actionInProgress) return ForcedCloseTake.IN_CLICK;

        ForcedCloseTake outcome = resolveForcedCloseTake(player, session, io);
        if (outcome.untracedDetail() != null) closeCursorUntraced(session, outcome.untracedDetail());
        // Published or refused, the take leaves the escrow here, so it is never written again.
        session.cursorEscrow = Optional.empty();
        session.cursorRoleEscrow = Optional.empty();
        session.robitCraftedCursorQuantity = 0L;
        return outcome;
    }

    private static ForcedCloseTake resolveForcedCloseTake(ServerPlayer player, Session session, ForcedCloseIo io) {
        if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
            return ForcedCloseTake.ADAPTER_DISABLED;
        }
        if (session.cursorEscrow.isEmpty() || session.cursorRoleEscrow.isEmpty()) {
            return ForcedCloseTake.ESCROW_INCOMPLETE;
        }
        PhysicalInventoryActionCorrelator.CursorEscrow escrow = session.cursorEscrow.orElseThrow();
        PhysicalInventoryRoleResolver.RoleEscrow roleEscrow = session.cursorRoleEscrow.orElseThrow();
        if (!roleEscrow.item().equals(escrow.item()) || roleEscrow.quantity() != escrow.quantity()) {
            return ForcedCloseTake.ESCROW_MISMATCH;
        }
        // The cursor is not part of the inventory, so death loot leaves it as it was; the take must still be on it.
        Snapshot cursor = snapshotCursor(session.menu);
        if (!cursor.complete) return ForcedCloseTake.CURSOR_UNREADABLE;
        if (!isHeldOnCursor(cursor.totals, escrow.item(), escrow.quantity())) return ForcedCloseTake.NOT_ON_CURSOR;
        if (!io.admitCapture()) return ForcedCloseTake.CAPTURE_REFUSED;

        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        Optional<ContainerTarget> target = io.target(() -> currentForcedCloseTarget(player, session));
        if (target == null || target.isEmpty()) return ForcedCloseTake.TARGET_LOST;
        if (adapterFailedSince(adapterFailures)) return ForcedCloseTake.ADAPTER_FAILED;

        var held = besideACommand(false, unsureHeld(session), heldTakeEvidence(player, session, session.nextActionSequence(),
                new PhysicalInventoryRoleResolver.RoleTransfer(
                        TransactionDirection.WITHDRAWAL,
                        escrow.item(),
                        escrow.quantity(),
                        roleEscrow.role()),
                target.orElseThrow()));
        if (held.isEmpty()) return ForcedCloseTake.TARGET_LOST;
        held.forEach(take -> io.publish(player, take));
        return ForcedCloseTake.PUBLISHED;
    }

    /**
     * Whether a close of the open screen now puts the carried stack on the ground, as vanilla's
     * AbstractContainerMenu.removed decides: always when the player is not alive (dead, or removed from its world for a
     * dimension change) or has disconnected; on a live close only when the inventory cannot take the whole stack
     * (Inventory.placeItemBackInInventory then drops the rest through Player.drop).
     */
    static boolean cursorFallsOnClose(ServerPlayer player) {
        if (!player.isAlive() || player.hasDisconnected()) return true;
        AbstractContainerMenu menu = player.containerMenu;
        ItemStack carried = menu == null ? ItemStack.EMPTY : menu.getCarried();
        return !carried.isEmpty() && !inventoryTakesWhole(player.getInventory(), carried);
    }

    /**
     * Inventory.placeItemBackInInventory's room for the stack: matching partial stacks in the main inventory and the
     * offhand (getSlotWithRemainingSpace), then empty main-inventory slots (getFreeSlot).
     */
    static boolean inventoryTakesWhole(Inventory inventory, ItemStack stack) {
        int max = stack.getMaxStackSize();
        long room = 0L;
        for (ItemStack slot : inventory.items) {
            room += slot.isEmpty() ? max : roomOnStack(slot, stack, max);
        }
        for (ItemStack slot : inventory.offhand) {
            room += slot.isEmpty() ? 0 : roomOnStack(slot, stack, max);
        }
        return room >= stack.getCount();
    }

    private static int roomOnStack(ItemStack slot, ItemStack stack, int max) {
        return stack.isStackable() && ItemStack.isSameItemSameComponents(slot, stack) && slot.getCount() < max
                ? max - slot.getCount()
                : 0;
    }

    /** The cursor still holds at least the escrowed quantity of the escrowed item, and nothing else. */
    static boolean isHeldOnCursor(
            Map<InventoryItemIdentity, Long> cursorTotals,
            InventoryItemIdentity escrowItem,
            long escrowQuantity) {
        if (cursorTotals == null || escrowItem == null || escrowQuantity <= 0L) return false;
        for (Map.Entry<InventoryItemIdentity, Long> entry : cursorTotals.entrySet()) {
            if (!entry.getKey().equals(escrowItem)) return false;
        }
        return cursorTotals.getOrDefault(escrowItem, 0L) >= escrowQuantity;
    }

    /**
     * Stop/restart cleanup. It never fabricates a close or a transfer. af-3 (Owner decision R-M1/R-m6 b, re-check
     * m4): each open transaction session and an in-flight authoritative action dropped here is counted once as a
     * skipped capture attempt; the container-access bridge counts its own sessions.
     */
    public static void clearRuntimeState() {
        int dropped = 0;
        for (UUID id : SESSIONS.keySet()) {
            if (SESSIONS.remove(id) != null) dropped++;
        }
        RECENT_TARGETS.clear();
        MACHINE_SCREENS.clear();
        INPUT_TICKS.clear();
        ACTIVE_INVENTORY_STASH.remove();
        COMMAND_PICKUP_CURSORS.clear();
        NeoForgeContainerAccessAuditBridge.clearRuntimeState();
        ActionToken active = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (active != null) {
            active.abortAuthoritative();
            dropped++;
        }
        ACTIVE_AUTHORITATIVE_ACTION.remove();
        MovingStorageEpoch.resetRuntime();
        AdapterFamilyMisses.reset();
        ItemsNotTrackedOpens.reset();
        OwnedBackingProof.clear();
        ItemClickOverrideProof.resetRuntime();
        runtimeGeneration = Math.incrementExact(runtimeGeneration);
        if (dropped > 0) EventTrailManager.getInstance().countDroppedCaptures(dropped);
    }

    static boolean trackingEnabled() {
        // Recording switches are applied only after custody/cursor state settles.
        // Retain observation even when both directions are disabled, including
        // config changes during an already-open menu.
        return EventTrailManager.getInstance().isReady();
    }

    private static boolean anyContainerTrackingEnabled() {
        return trackingEnabled() || NeoForgeContainerAccessAuditBridge.trackingEnabled();
    }

    static boolean isExactMenuIdentity(Object trackedMenu, Object observedMenu) {
        return trackedMenu != null && trackedMenu == observedMenu;
    }

    /** Captures immutable pre-state at the proven ordinary-menu packet boundary. */
    public static ActionToken beforeMenuAction(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int clickedSlotIndex,
            ClickType clickType) {
        return beforeMenuAction(player, menu, clickedSlotIndex, -1, clickType);
    }

    /** Captures the same packet boundary with the native button for a quick-craft phase. */
    public static ActionToken beforeMenuAction(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int clickedSlotIndex,
            int button,
            ClickType clickType) {
        // R2-menu: the outermost catch of this entry point; a failure never stops the click itself.
        try {
            ActionToken token = captureMenuAction(player, menu, clickedSlotIndex, button, clickType);
            // A click in the player's own inventory has no session, and no container that a throw could take from.
            if (token != null && token.session != null && !token.authoritative()) {
                token.session.throwClick = ThrowClick.of(player, token);
            }
            return token;
        } catch (Throwable failure) {
            entryFailed("container action capture", player, failure);
            return null;
        }
    }

    /**
     * One click that throws items: outside the window, or the drop key on a cell of the screen. It holds the player's
     * one toss in it, copied before a listener could change it.
     */
    private static final class ThrowClick {
        private final ServerPlayer player;
        /** The drop key only: what the cell showed before the click. */
        private final ItemStack cell;
        private ItemStack tossed = ItemStack.EMPTY;
        private boolean refused;

        private ThrowClick(ServerPlayer player, ItemStack cell) {
            this.player = player;
            this.cell = cell;
        }

        /** Null for a click that throws nothing, or that a Robit's or a Cannon Boat's own route settles. */
        private static ThrowClick of(ServerPlayer player, ActionToken token) {
            Session session = token.session;
            int index = token.clickedSlotIndex;
            if (token.clickType == ClickType.PICKUP || token.clickType == ClickType.QUICK_MOVE) {
                return index == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE ? new ThrowClick(player, ItemStack.EMPTY) : null;
            }
            if (token.clickType != ClickType.THROW || index < 0 || index >= session.menu.slots.size()
                    || !token.clickedRole.isRealDeviceCustody() && token.resultProbe == null
                            && token.clickedRole != InventorySlotRole.PLAYER && token.besideBefore == null
                    || session.isAdapterEntityMenu() || token.isCannonBoatThrow()) return null;
            ItemStack shown = session.menu.slots.get(index).getItem();
            return shown.isEmpty() ? null : new ThrowClick(player, shown.copy());
        }

        private Optional<ItemStack> onlyToss() {
            return refused || tossed.isEmpty() || !cell.isEmpty() && !ItemStack.isSameItemSameComponents(cell, tossed)
                    ? Optional.empty() : Optional.of(tossed);
        }

        /** The container's own proof names this one item, as the cell showed it and as the player threw it. */
        private boolean tossedAs(MenuTransactionAdapter.StackTransition change) {
            return !refused && !cell.isEmpty() && tossed.getCount() == 1
                    && change.source() == MenuTransactionAdapter.PreviousCustody.DEVICE
                    && change.previous().equals(InventoryItemIdentity.of(cell))
                    && change.received().equals(InventoryItemIdentity.of(tossed));
        }
    }

    /**
     * Called for every item toss, before the toss event. It keeps the stack only during the player's own click that
     * throws items. A second toss in that click leaves it unproven. Never throws into the game's toss.
     */
    public static void observeCursorToss(Player player, ItemStack stack) {
        ThrowClick click = null;
        try {
            if (!(player instanceof ServerPlayer actor) || actor.server == null || !actor.server.isSameThread()) return;
            Session session = SESSIONS.get(actor.getUUID());
            if (session == null || !session.actionInProgress || session.throwClick == null
                    || session.throwClick.player != actor) return;
            click = session.throwClick;
            if (!click.tossed.isEmpty() || stack.isEmpty() || actor.containerMenu != session.menu) {
                click.refused = true;
                return;
            }
            click.tossed = stack.copy();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            if (click != null) click.refused = true;
            LOGGER.debug("Could not read an item toss made during a container click ({})",
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    /**
     * GF-RECIPEPLACE: A recipe-book placement is an indirect move, like a shift-click with no clicked slot.
     */
    public static ActionToken beforeRecipePlacement(ServerPlayer player, AbstractContainerMenu menu) {
        try {
            if (player == null || menu == null) return null;
            if (player.server == null || !player.server.isSameThread() || player.isSpectator()) return null;
            if (!(menu instanceof RecipeBookMenu<?, ?>)) return null;
            Session session = SESSIONS.get(player.getUUID());
            if (session == null || session.menu != menu
                    || session.strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
                return null;
            }
            return captureMenuAction(player, menu, AbstractContainerMenu.SLOT_CLICKED_OUTSIDE, -1, ClickType.QUICK_MOVE);
        } catch (Throwable failure) {
            entryFailed("recipe placement capture", player, failure);
            return null;
        }
    }

    private static ActionToken captureMenuAction(
            ServerPlayer player,
            AbstractContainerMenu menu,
            int clickedSlotIndex,
            int button,
            ClickType clickType) {
        if (player == null || menu == null || !preparePlayerTracking(player)) return null;
        // F7 (KL-168): a click in a screen is an input that can open another screen in this tick. Counted after the
        // admission check above, so that check is not run (and a refusal counted) twice.
        countAdmittedInput(player);
        endMarkOfAnotherItem(player, menu);
        Session session = SESSIONS.get(player.getUUID());
        if (session != null
                && OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
            session.clearActionState();
            SESSIONS.remove(player.getUUID(), session);
            return null;
        }
        if (session == null) return captureInventoryStash(player, menu, clickedSlotIndex, clickType);
        if (session.menu != menu) return null;
        // Keep the last committed take for death cleanup. A dead actor cannot claim a new modifier action.
        if (adapterKey(session.adapter) == AdapterKey.WAYSTONES_MODIFIERS && !player.isAlive()) return null;
        if (session.actionInProgress) {
            // R2-menu (lead r3, Q2 site 1): a click seen while this session's action is open runs inside that
            // action (the flag is set only just before a token is returned and every end of that token clears it),
            // so the open action's before/after snapshots span this click: its escrow update, or its own skip exit
            // (which marks the session), already accounts for this click's cursor movement. No mark is needed.
            // P-1: this holds only while every caller ends its token on every exit. The vanilla click bracket once
            // left the token open when the drop boundary's begin or finish failed, and every later click of the
            // session then returned here unseen until close; the P-1 fix ends the token there too, for any
            // throwable. The AE2, Sophisticated Backpacks and Refined Storage brackets do the same (P-1 MINOR-3).
            return null;
        }
        if (clickType != ClickType.QUICK_CRAFT) session.scannerDrag = null;
        boolean admitted = EventTrailManager.getInstance().admitCapture();
        boolean filterCell = admitted && session.isFilterCell(clickedSlotIndex);
        // AE2's filter cells are always observed: a click there is settled below, whatever it did to the stock.
        if (!admitted || filterCell && !session.isAe2Machine() && clickType == ClickType.PICKUP
                && menu.getCarried().isEmpty() && menu.getSlot(clickedSlotIndex).getItem().isEmpty()) {
            // R2-menu (lead r3, Q2 site 1): the Owner's counted not-ready skip (admitCapture counts it) is unchanged.
            // Neither that skip nor an empty-handed click on an empty filter cell observes the cursor, so it may move
            // device items onto or off the cursor; the escrow is cleared and the session is marked, so no later click
            // turns those items into a deposit or a withdrawal. Every other click on a filter cell is observed like
            // any click: it can hold a real item, and a take held on the cursor stays the player's.
            session.clearUnresolvedActionEvidence();
            session.cursorProvenanceLost = true;
            return null;
        }

        if (session.strategy == ObservationStrategy.AUTHORITATIVE_OPERATION) {
            return beginAuthoritativeAction(player, menu, session, clickedSlotIndex, clickType);
        }
        if (session.strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL) return null;

        ChestCommandContext chestCommand = isNativeChest(session)
                ? new ChestCommandContext(CommandEntryCount.count(), CommandPresence.inCommand())
                : null;
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        try {
            Optional<BooleanSupplier> actionGuard = captureActionGuard(session.adapter,
                    new MenuAdapterContext(menu, player, false));
            if (!actionGuardCurrent(session.adapter, actionGuard)) {
                session.clearUnresolvedActionEvidence();
                session.cursorProvenanceLost = true;
                actionGuardRefused(session);
                return null;
            }
            ContainerTarget actionTarget = session.target;
            if (session.physicalLocation != null) {
                var current = currentPhysicalTarget(player, session);
                // The game checks stillValid before it accepts a click. Ask again only once a vehicle has moved.
                if (current.isEmpty() || !current.orElseThrow().accessPosition().equals(session.target.accessPosition())
                        && session.physicalLocation.followsEntity() && !menu.stillValid(player)) {
                    endActionOrSession(player, session, adapterFailures, "native backing target");
                    return null;
                }
                actionTarget = current.orElseThrow();
            }
            if (session.adapter.usesIndependentBackingTarget()) {
                Optional<ContainerTarget> current = currentPhysicalTarget(player, session);
                if (current.isEmpty()) {
                    endActionOrSession(player, session, adapterFailures, "backing target");
                    return null;
                }
                actionTarget = current.orElseThrow();
            }
            CapturedActionState before = capturePhysicalAction(player, session);
            if (before == null) {
                endActionOrSession(player, session, adapterFailures, "pre-action");
                return null;
            }
            if (session.cursorProvenanceLost) {
                if (!before.custody().cursor().isEmpty()) {
                    // R2-menu (review-01 MAJOR-1): an earlier action of this session was not recorded, so the items
                    // on the cursor may have come from the device; returning them would read as a deposit. This
                    // action records nothing (a counted recording gap with a warning; r5g) until a click starts with
                    // an empty cursor, which proves the cursor's provenance again. A filter cell mostly shows a copy,
                    // so a click there is no lost move and isn't counted as one.
                    session.clearUnresolvedActionEvidence();
                    if (!filterCell) markedCursorDrop(session);
                    return null;
                }
                session.cursorProvenanceLost = false;
            }
            session.actionInProgress = true;
            InventorySlotRole clickedRole = classifyClickedRole(
                    player, session, clickedSlotIndex);
            // GF-QUICKMOVE: the before-click half of the deposit role proof. It runs before the two checks below, so
            // a probe failure counted by the fail-safe skips this action like any other capture failure.
            Map<InventoryItemIdentity, Set<InventorySlotRole>> beforeAcceptingDepositRoles =
                    probeDepositRolesBeforeClick(player, session, clickedSlotIndex, clickType, clickedRole);
            List<GuessedOutput> guessedOutputs =
                    probeGuessedOutputs(player, session, clickedSlotIndex, clickType, clickedRole);
            MenuResultProbe resultProbe = clickType == ClickType.THROW && session.isAdapterEntityMenu() ? null
                    : probeMenuResult(player, session, clickedSlotIndex, button, clickType, clickedRole);
            var stackTransition = session.adapter.captureStackTransition(
                    new MenuAdapterContext(menu, player, false), clickedSlotIndex, clickType);
            Map<InventoryItemIdentity, Long> filterCells = filterCells(session);
            if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
                session.clearActionState();
                SESSIONS.remove(player.getUUID(), session);
                return null;
            }
            if (adapterFailedSince(adapterFailures)) {
                // R2-menu (design 2.4): an adapter failed while this action was captured (for example a guard that
                // could not be produced): the action records nothing; the session stays, with no evidence to inherit.
                session.clearActionState();
                session.cursorProvenanceLost = true;
                return null;
            }
            CreativeChestDrag creativeDrag = chestCommand != null && clickType == ClickType.QUICK_CRAFT && button >= 0
                    && AbstractContainerMenu.getQuickcraftHeader(button) == AbstractContainerMenu.QUICKCRAFT_HEADER_END
                    && clickedSlotIndex == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE
                    && before.custody().cursor().size() == 1
                    ? new CreativeChestDrag(player, session, button, before.custody().cursor().entrySet().iterator().next())
                    : null;
            ActionToken token = new ActionToken(
                    player,
                    session,
                    session.nextActionSequence(),
                    menu,
                    before,
                    clickType,
                    clickedRole,
                    clickedSlotIndex,
                    session.cursorRoleEscrow,
                    actionTarget,
                    actionGuard,
                    stackTransition,
                    beforeAcceptingDepositRoles,
                    filterCells,
                    guessedOutputs,
                    resultProbe,
                    chestCommand,
                    creativeDrag);
            session.creativeChestDrag = creativeDrag;
            if (session.isAe2Machine()) {
                token.besideBefore = besideCells(player, session);
                token.withoutFiltersBefore = withoutFilters(player, session);
            }
            return token;
        } catch (RuntimeException | LinkageError failure) {
            endActionOrSession(player, session, adapterFailures, "pre-action");
            LOGGER.warn("Container action capture failed for {}; no transaction was attributed ({})",
                    EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                    EventTrailDiagnostics.safeFailureSummary(failure));
            return null;
        }
    }

    private static boolean isNativeChest(Session session) {
        if (session.menu.getClass() != ChestMenu.class || session.adapter != STANDARD_PHYSICAL
                || session.physicalLocation == null) return false;
        Container backing = ((ChestMenu) session.menu).getContainer();
        if (session.physicalContainer != backing) return false;
        return switch (session.target.backingContextKind()) {
            case WORLD_BLOCK -> isPlacedChest(backing);
            case COMPOUND_BLOCK -> backing instanceof CompoundContainer
                    && backing instanceof CompoundContainerAccessor parts
                    && isPlacedChest(parts.eventtrail$firstContainer()) && isPlacedChest(parts.eventtrail$secondContainer());
            default -> false;
        };
    }

    private static boolean isPlacedChest(Container backing) {
        return backing instanceof ChestBlockEntity chest && chest.getBlockState().is(Blocks.CHEST);
    }

    /** Observes vanilla's own drag state at the native click entry. Packet mode bits do not establish creative mode. */
    public static void observeNativeChestDrag(
            Player player, AbstractContainerMenu menu, int slot, int button, ClickType type,
            int dragType, int dragStatus) {
        if (type != ClickType.QUICK_CRAFT) return;
        CreativeChestDrag drag = null;
        try {
            drag = openCreativeChestDrag(player, menu);
            if (drag == null) return;
            if (drag.nativeCommit || drag.cancelledRelease) {
                drag.invalid = true; // another quick-craft entered during this release
            } else if (slot == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE && drag.button == button) {
                if (dragStatus == AbstractContainerMenu.QUICKCRAFT_HEADER_CONTINUE) {
                    drag.nativeCommit = dragType == AbstractContainerMenu.QUICKCRAFT_TYPE_CLONE;
                } else {
                    drag.cancelledRelease = button == AbstractContainerMenu.getQuickcraftMask(
                            AbstractContainerMenu.QUICKCRAFT_HEADER_END, AbstractContainerMenu.QUICKCRAFT_TYPE_CLONE);
                }
            }
        } catch (Throwable failure) {
            if (drag != null) drag.invalid = true;
        }
    }

    /** Brackets only vanilla's selected-slot setter in the quick-craft commit loop. Never throws into the click. */
    public static Runnable beforeNativeChestDragWrite(
            Player player, AbstractContainerMenu menu, Slot slot, ItemStack proposed) {
        CreativeChestDrag drag = null;
        try {
            drag = openCreativeChestDrag(player, menu);
            return drag != null && drag.nativeCommit ? drag.beforeWrite(slot, proposed) : null;
        } catch (Throwable failure) {
            if (drag != null) drag.invalid = true;
            return null;
        }
    }

    private static CreativeChestDrag openCreativeChestDrag(Player player, AbstractContainerMenu menu) {
        if (!(player instanceof ServerPlayer serverPlayer) || menu.getClass() != ChestMenu.class) return null;
        Session session = SESSIONS.get(serverPlayer.getUUID());
        if (session == null || !session.actionInProgress || session.menu != menu || player.containerMenu != menu) {
            return null;
        }
        CreativeChestDrag drag = session.creativeChestDrag;
        return drag != null && drag.player == player ? drag : null;
    }

    /**
     * GF-QUICKMOVE: before the click runs, probes every real-device-custody slot with {@link Slot#mayPlace} for the
     * stacks that this click can move into the device indirectly, and returns, per exact item, the roles with at least
     * one accepting slot. {@link #isTransferCompatibleWithAction} adds these roles to the roles that accept after the
     * click, for deposits only. A slot whose {@code mayPlace} turns false once the click has filled the device (a
     * shared capacity, for example) is then still proven by its answer from before the click.
     *
     * <p>Bound (per-click mod code): nothing is probed for a click on a device slot (the policy decides it by the
     * clicked role alone), and only two click types are probed: {@link ClickType#QUICK_MOVE} on a menu slot (the
     * clicked slot's stack, and the carried stack) and {@link ClickType#QUICK_CRAFT} outside the menu (the end of a
     * drag; the carried stack). A packet of an AE2 machine screen names no slot and may move any of the player's stacks,
     * so there each of them is probed. Empty stacks are skipped, equal stacks share one probe,
     * and a role is probed only until one of its slots accepts the item, so a single-role menu stops at the first
     * accepting slot. Any failure (counted or not) discards every answer of this probe, so no role is accepted from it.
     * </p>
     */
    private static Map<InventoryItemIdentity, Set<InventorySlotRole>> probeDepositRolesBeforeClick(
            ServerPlayer player,
            Session session,
            int clickedSlotIndex,
            ClickType clickType,
            InventorySlotRole clickedRole) {
        if (clickedRole.isRealDeviceCustody()) return Map.of();
        boolean quickMove = clickType == ClickType.QUICK_MOVE && clickedSlotIndex >= 0;
        boolean dragEnd = clickType == ClickType.QUICK_CRAFT
                && clickedSlotIndex == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE;
        boolean screenPacket = session.isAe2Machine() && clickType == ClickType.QUICK_MOVE
                && clickedSlotIndex == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE;
        if (!quickMove && !dragEnd && !screenPacket) return Map.of();
        MenuAdapterContext context = new MenuAdapterContext(
                session.menu, player, session.physicalContainer != null);
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        try {
            List<MenuObservedSlot> observedSlots = observedHandlerSlots(
                    session.menu, session.adapter, context);
            if (observedSlots == null) return Map.of();
            List<ItemStack> candidates = new ArrayList<>(2);
            if (screenPacket) {
                for (MenuObservedSlot observed : observedSlots) {
                    InventorySlotRole role = physicalSlotRole(session, context, observed);
                    if (role == InventorySlotRole.PLAYER || role == InventorySlotRole.DISPLAY_ONLY) {
                        candidates.add(observed.slot().getItem());
                    }
                }
            } else if (quickMove) {
                for (MenuObservedSlot observed : observedSlots) {
                    if (observed.menuSlotIndex() == clickedSlotIndex) {
                        candidates.add(observed.slot().getItem());
                        break;
                    }
                }
            }
            candidates.add(session.menu.getCarried());
            Map<InventoryItemIdentity, ItemStack> probes = new HashMap<>();
            for (ItemStack candidate : candidates) {
                if (candidate == null || candidate.isEmpty()) continue;
                InventoryItemIdentity item;
                try {
                    item = InventoryItemIdentity.of(candidate);
                } catch (IllegalArgumentException unidentified) {
                    continue; // no audit identity, so no transfer of it can be proven: nothing to probe
                }
                probes.putIfAbsent(item, item.stackWithCount(1));
            }
            if (probes.isEmpty()) return Map.of();
            Map<InventoryItemIdentity, Set<InventorySlotRole>> accepting = new HashMap<>();
            for (MenuObservedSlot observed : observedSlots) {
                Slot slot = observed.slot();
                InventorySlotRole role = physicalSlotRole(session, context, observed);
                if (!role.isRealDeviceCustody()) continue;
                for (Map.Entry<InventoryItemIdentity, ItemStack> probe : probes.entrySet()) {
                    Set<InventorySlotRole> roles = accepting.computeIfAbsent(
                            probe.getKey(), ignored -> EnumSet.noneOf(InventorySlotRole.class));
                    if (!roles.contains(role) && slot.mayPlace(probe.getValue())) roles.add(role);
                }
            }
            // A role the guard answered UNKNOWN after a failure must not narrow or widen this proof silently.
            if (adapterFailedSince(adapterFailures)) return Map.of();
            Map<InventoryItemIdentity, Set<InventorySlotRole>> proven = new HashMap<>();
            accepting.forEach((item, roles) -> {
                if (!roles.isEmpty()) proven.put(item, java.util.Collections.unmodifiableSet(roles));
            });
            return Map.copyOf(proven);
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_ROLE, failure);
            return Map.of();
        }
    }

    /** {@code given}: how many of the shown items the game gives at an ordinary click of this kind. */
    private record MenuResultProbe(WorldGridCraft.Probe result, Optional<BooleanSupplier> repairCommit, long given) {}

    /** An output cell of the general block route before a click: what it held and which items it accepted. */
    private record GuessedOutput(Slot slot, ItemStack held, Set<InventoryItemIdentity> accepted) {
        private long gained(InventoryItemIdentity item) {
            return count(slot.getItem(), item) - count(held, item);
        }

        private static long count(ItemStack stack, InventoryItemIdentity item) {
            return !stack.isEmpty() && InventoryItemIdentity.of(stack).equals(item) ? stack.getCount() : 0L;
        }
    }

    /**
     * The general block route calls a cell an output when it refuses stone, so a filtered input (a mould, a fuel, an
     * upgrade) looks like one. Before the click, each such cell is asked about the exact items this click can put
     * there: the carried stack, the shift-clicked stack, or the hotbar and offhand stacks of a number-key swap. Only
     * the clicked cell is asked for a direct click. No other route has guessed outputs, so none is asked.
     */
    private static List<GuessedOutput> probeGuessedOutputs(ServerPlayer player, Session session, int clickedSlotIndex,
            ClickType clickType, InventorySlotRole clickedRole) {
        if (session.adapter != STANDARD_PHYSICAL || session.physicalBacking == null) return List.of();
        var outputs = session.physicalBacking.slots().stream()
                .filter(declared -> declared.role() == InventorySlotRole.MACHINE_OUTPUT).toList();
        if (outputs.isEmpty()) return List.of();
        try {
            boolean direct = clickType == ClickType.PICKUP || clickType == ClickType.SWAP;
            List<ItemStack> candidates = new ArrayList<>();
            if (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_CRAFT) {
                candidates.add(session.menu.getCarried());
            } else if (clickType == ClickType.QUICK_MOVE && !clickedRole.isRealDeviceCustody()
                    && clickedSlotIndex >= 0 && clickedSlotIndex < session.menu.slots.size()) {
                candidates.add(session.menu.getSlot(clickedSlotIndex).getItem());
            } else if (clickType == ClickType.SWAP) {
                for (int cell = 0; cell < Inventory.getSelectionSize(); cell++) {
                    candidates.add(player.getInventory().getItem(cell));
                }
                candidates.add(player.getInventory().getItem(Inventory.SLOT_OFFHAND));
            }
            Set<InventoryItemIdentity> items = new HashSet<>();
            for (ItemStack candidate : candidates) {
                if (!candidate.isEmpty()) items.add(InventoryItemIdentity.of(candidate));
            }
            List<GuessedOutput> guessed = new ArrayList<>(outputs.size());
            for (var output : outputs) {
                Slot slot = output.slot();
                Set<InventoryItemIdentity> accepted = new HashSet<>();
                if (!direct || output.menuSlotIndex() == clickedSlotIndex) {
                    for (InventoryItemIdentity item : items) {
                        if (slot.mayPlace(item.stackWithCount(1))) accepted.add(item);
                    }
                }
                guessed.add(new GuessedOutput(slot, slot.getItem().copy(), accepted));
            }
            return guessed;
        } catch (IllegalArgumentException unidentified) {
            return List.of(); // an item without an audit identity: no put of it can be proven
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_ROLE, failure);
            return List.of();
        }
    }

    /** Whether the item went only into output cells that had accepted it before the click, with no command running. */
    private static boolean putIntoGuessedOutput(ActionToken token, PhysicalInventoryRoleResolver.RoleTransfer transfer) {
        if (transfer.direction() != TransactionDirection.DEPOSIT
                || transfer.role() != InventorySlotRole.MACHINE_OUTPUT
                || token.commandAtCapture || CommandPresence.inCommand()
                || CommandEntryCount.count() != token.commandEntriesMark) return false;
        try {
            // The cell of a proven trade got the player's stack, also where it now holds no more than before.
            var gained = token.guessedOutputs.stream().filter(output -> output.slot() == token.tradedCell
                    || output.gained(transfer.item()) > 0L).toList();
            return !gained.isEmpty() && gained.stream().allMatch(output -> output.accepted().contains(transfer.item()));
        } catch (IllegalArgumentException unidentified) {
            return false;
        }
    }

    /** The clicks that take a shown crafting result. A creative middle click copies it and uses nothing up. */
    private static boolean takesResult(ClickType clickType) {
        return clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE
                || clickType == ClickType.SWAP || clickType == ClickType.THROW;
    }

    private static MenuResultProbe probeMenuResult(
            ServerPlayer player, Session session, int clickedSlotIndex, int button, ClickType clickType,
            InventorySlotRole clickedRole) {
        try {
            if (clickedRole != InventorySlotRole.CRAFTING_OUTPUT
                    || !takesResult(clickType)
                    || clickedSlotIndex < 0 || clickedSlotIndex >= session.menu.slots.size()) {
                return null;
            }
            MenuAdapterContext context = new MenuAdapterContext(
                    session.menu, player, session.physicalContainer != null);
            Slot slot = session.menu.slots.get(clickedSlotIndex);
            boolean craft = session.adapter.isWorldGridCraftOutput(context, clickedSlotIndex, slot);
            Optional<BooleanSupplier> repair = !craft && session.isAdapterEntityMenu()
                    ? session.adapter.captureRepairResult(context, clickedSlotIndex, slot) : Optional.empty();
            if (!craft && repair.isEmpty()) return null;
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) return null;

            InventoryItemIdentity item;
            try {
                item = InventoryItemIdentity.of(stack);
            } catch (IllegalArgumentException unidentified) {
                return null; // no audit identity, so no transfer of it can be proven: nothing to probe
            }
            // A right click takes half of a Framing Table's cell. Every other table gives all that it shows.
            boolean half = FramingTableScreen.isMenu(session.menu) && clickType == ClickType.PICKUP && button == 1
                    && session.menu.getCarried().isEmpty();
            return new MenuResultProbe(
                    new WorldGridCraft.Probe(item, stack.getCount(), clickType != ClickType.QUICK_MOVE), repair,
                    half ? (stack.getCount() + 1) / 2 : stack.getCount());
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_ROLE, failure);
            return null;
        }
    }

    /** Begins one exact optional-mod action that does not use the vanilla click packet. */
    public static ActionToken beforeAuthoritativeMenuAction(
            ServerPlayer player, AbstractContainerMenu menu) {
        return beforeAuthoritativeMenuAction(player, menu, -1, null);
    }

    /**
     * The same for a mod's own packet that takes a crafting result: the slot it takes from, and QUICK_MOVE when it can
     * craft more than once. Any other packet has no slot and a null click type.
     */
    public static ActionToken beforeAuthoritativeMenuAction(
            ServerPlayer player, AbstractContainerMenu menu, int slotIndex, ClickType clickType) {
        // R2-menu: the outermost catch of this entry point.
        try {
            return startAuthoritativeMenuAction(player, menu, slotIndex, clickType);
        } catch (Throwable failure) {
            entryFailed("exact container action start", player, failure);
            return null;
        }
    }

    private static ActionToken startAuthoritativeMenuAction(
            ServerPlayer player, AbstractContainerMenu menu, int slotIndex, ClickType clickType) {
        if (player == null || menu == null || !preparePlayerTracking(player)) return null;
        Session session = SESSIONS.get(player.getUUID());
        if (session == null
                || session.menu != menu
                || session.strategy != ObservationStrategy.AUTHORITATIVE_OPERATION
                || session.actionInProgress
                || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())
                || !EventTrailManager.getInstance().admitCapture()) {
            return null;
        }
        return beginAuthoritativeAction(player, menu, session, slotIndex, clickType);
    }

    private static ActionToken beginAuthoritativeAction(
            ServerPlayer player, AbstractContainerMenu menu, Session session, int slotIndex, ClickType clickType) {
        if (ACTIVE_AUTHORITATIVE_ACTION.get() != null) {
            invalidateSession(player, session, "nested authoritative action");
            return null;
        }
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        try {
            Optional<ContainerTarget> resolved = session.adapter.resolveAuthoritativeTarget(
                    new MenuAdapterContext(menu, player, false));
            if (resolved.isEmpty()) {
                endActionOrSession(player, session, adapterFailures, "authoritative target");
                return null;
            }
            OwnCellsClick ownCells = beginOwnCells(player, menu, session, slotIndex, clickType);
            session.actionInProgress = true;
            ActionToken token = ActionToken.authoritative(
                    player,
                    session,
                    session.nextActionSequence(),
                    resolved.orElseThrow());
            token.ownCells = ownCells;
            ACTIVE_AUTHORITATIVE_ACTION.set(token);
            return token;
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_AUTH_BEGIN, failure);
            endActionOrSession(player, session, adapterFailures, "authoritative action");
            return null;
        }
    }

    /** Reads the cells the screen keeps beside its item list, or null when it has none. */
    private static OwnCellsClick beginOwnCells(
            ServerPlayer player, AbstractContainerMenu menu, Session session, int slotIndex, ClickType clickType) {
        var context = new MenuAdapterContext(menu, player, false);
        var cells = session.adapter.ownCells(context);
        if (cells.isEmpty()) return null;
        ItemStack result = ItemStack.EMPTY;
        if (takesResult(clickType) && slotIndex >= 0 && slotIndex < menu.slots.size()) {
            Slot slot = menu.getSlot(slotIndex);
            if (session.adapter.isWorldGridCraftOutput(context, slotIndex, slot)) result = slot.getItem();
        }
        return new OwnCellsClick(player, menu, cells.orElseThrow(), result, slotIndex, clickType);
    }

    /**
     * Accepts one exact committed item operation from an optional-mod boundary.
     * Calls outside the currently bracketed player/menu action are ignored.
     */
    public static void recordAuthoritativeTransfer(
            ServerPlayer actor,
            ItemStack stack,
            TransactionDirection direction,
            long quantity) {
        recordAuthoritativeTransfer(actor, stack, direction, quantity, null);
    }

    /**
     * Accepts one exact committed item operation with an optional transfer target.
     * A null {@code at} uses the action's resolved target. A non-null {@code at}
     * must be on the action's block or the whole action is refused.
     */
    public static void recordAuthoritativeTransfer(
            ServerPlayer actor,
            ItemStack stack,
            TransactionDirection direction,
            long quantity,
            ContainerTarget at) {
        // R2-menu: the outermost catch of this entry point; the open action is discarded, never half-recorded.
        try {
            collectAuthoritativeTransfer(actor, stack, direction, quantity, at);
        } catch (Throwable failure) {
            try {
                abortCurrentAuthoritativeAction();
            } catch (Throwable ignored) {
                // entryFailed below still ends the session, which discards its open action.
            }
            entryFailed("exact container transfer", actor, failure);
        }
    }

    private static void collectAuthoritativeTransfer(
            ServerPlayer actor,
            ItemStack stack,
            TransactionDirection direction,
            long quantity,
            ContainerTarget at) {
        if (actor == null || stack == null || stack.isEmpty() || quantity <= 0L) return;
        ActionToken token = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (token == null || !token.authoritative()) return;
        Session session = token.session;
        // GF-WARNINGS (B46, KLL R5): a mismatch inside one exact action is named and counted (once per refused
        // transfer). The capture gate stays last and is not warned here: it counts its own refusals.
        String changed = actor.getServer() == null || !actor.getServer().isSameThread() ? "off-thread"
                : actor != token.player || !actor.getUUID().equals(token.playerId) ? "player"
                : actor.containerMenu != session.menu ? "menu"
                : SESSIONS.get(token.playerId) != session ? "session"
                : !session.actionInProgress ? "not-in-action"
                : OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId()) ? "adapter-disabled"
                : at != null && !sameBlock(at, token.authoritativeTarget) ? "target-other-block"
                : null;
        if (changed != null || !EventTrailManager.getInstance().admitCapture()) {
            if (changed != null) {
                RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.AUTHORITATIVE_CONTEXT_CHANGED, changed);
            }
            token.abortAuthoritative();
            return;
        }

        try {
            if (!token.authoritativeCollector.record(
                    direction, InventoryItemIdentity.of(stack), quantity, at)
                    && token.authoritativeCollector.invalid()
                    && !token.authoritativeOverflowReported) {
                token.authoritativeOverflowReported = true;
                LOGGER.warn(
                        "EventTrail discarded an over-sized exact container action from {}; the {}-transfer bound was exceeded",
                        EventTrailDiagnostics.sanitizeLogValue(actor.getName().getString(), 64),
                        AuthoritativeTransactionCollector.MAX_TRANSFERS_PER_ACTION);
            }
        } catch (RuntimeException | LinkageError failure) {
            token.abortAuthoritative();
            LOGGER.warn("Exact container evidence capture failed for {}; the action was discarded ({})",
                    EventTrailDiagnostics.sanitizeLogValue(actor.getName().getString(), 64),
                    EventTrailDiagnostics.safeFailureSummary(failure));
        }
    }

    /**
     * A terminal's storage took in or gave out a fluid inside the open exact action; {@code moved} is 0 when AE2 only
     * asked whether it could. AE2 asks before it changes the held container, so an action's first call pins what the
     * player holds. The rows are decided when the action completes.
     */
    public static void recordAuthoritativePour(
            ServerPlayer actor, Object fluid, TransactionDirection direction, long moved) {
        ActionToken token = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (token == null || !token.authoritative()) return;
        try {
            if (actor != token.player || actor.containerMenu != token.session.menu
                    || SESSIONS.get(token.playerId) != token.session) {
                if (moved > 0L) reportUnattributableAction(token.session.adapter, UNMATCHED_POUR);
                return;
            }
            if (token.pour == null) token.pour = new Pour(actor, token);
            if (moved > 0L) {
                token.pour.machine.merge(
                        fluid, direction == TransactionDirection.DEPOSIT ? moved : -moved, Long::sum);
            }
        } catch (Throwable failure) {
            token.abortAuthoritative();
            entryFailed("exact container pour", actor, failure);
        }
    }

    /** Adds the containers of a balanced pour to its exact action; any other pour is counted and adds nothing. */
    private static void collectPour(ServerPlayer player, Session session, ActionToken token) {
        Pour pour = token.pour;
        if (pour == null) return;
        pour.machine.values().removeIf(amount -> amount == 0L);
        boolean commandRan = pour.inCommand || token.commandDuringAction();
        if (pour.machine.isEmpty()) {
            // AE2 can neither fill nor put back the bucket it took for an empty hand: the player has it now.
            ItemStack bucket = new ItemStack(Items.BUCKET);
            if (!pour.bucketFromStorage || !ItemStack.matches(session.menu.getCarried(), bucket)) return;
            if (commandRan) reportUnattributableAction(session.adapter, UNMATCHED_POUR);
            else token.authoritativeCollector.record(TransactionDirection.WITHDRAWAL, InventoryItemIdentity.of(bucket), 1L);
            return;
        }
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        Map<InventoryItemIdentity, Long> changed = pour.changed(player, token);
        if (commandRan || !poured(session, pour.machine, changed)
                || adapterFailedSince(adapterFailures)) {
            reportUnattributableAction(session.adapter, UNMATCHED_POUR);
            return;
        }
        if (pour.bucketFromStorage) {
            // The empty bucket never was the player's: only the full one they got is a row.
            changed.merge(InventoryItemIdentity.of(new ItemStack(Items.BUCKET)), 1L, Long::sum);
        }
        for (var move : pourMoves(changed)) {
            token.authoritativeCollector.record(move.direction(), move.item(), move.quantity());
        }
    }

    /** What the player held when a terminal action first touched a fluid, and what the storage gained since. */
    private static final class Pour {
        private final List<ItemStack> inventory = new ArrayList<>();
        private final ItemStack cursor;
        /** The hand was empty, so AE2 took a bucket out of the storage by itself and put it there to fill. */
        private final boolean bucketFromStorage;
        private final boolean inCommand = CommandPresence.inCommand();
        private final Map<Object, Long> machine = new HashMap<>();

        private Pour(ServerPlayer player, ActionToken token) {
            for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
                inventory.add(player.getInventory().getItem(slot).copy());
            }
            cursor = token.session.menu.getCarried().copy();
            bucketFromStorage = token.handWasEmpty && ItemStack.matches(cursor, new ItemStack(Items.BUCKET));
        }

        /**
         * What the player gained and lost since. A slot that still holds as many of the same item was only rewritten in
         * place: the terminal's battery, or the portable cell's own content. A pour fills an empty slot or adds to one.
         */
        private Map<InventoryItemIdentity, Long> changed(ServerPlayer player, ActionToken token) {
            Map<InventoryItemIdentity, Long> changed = new HashMap<>();
            for (int slot = 0; slot < inventory.size(); slot++) {
                ItemStack was = inventory.get(slot);
                ItemStack now = player.getInventory().getItem(slot);
                if (was.getCount() != now.getCount() || !ItemStack.isSameItem(was, now)) replace(changed, was, now);
            }
            replace(changed, cursor, token.session.menu.getCarried());
            token.tossed.forEach(stack -> add(changed, stack));
            changed.values().removeIf(count -> count == 0L);
            return changed;
        }

        private static void replace(Map<InventoryItemIdentity, Long> changed, ItemStack was, ItemStack now) {
            if (!was.isEmpty()) changed.merge(InventoryItemIdentity.of(was), (long) -was.getCount(), Long::sum);
            add(changed, now);
        }
    }

    /**
     * Where a row at a terminal stands. An adapter names the block where the world keeps it, and for a ship that is far away
     * from the ship. A terminal the player carries already stands at the player.
     */
    private static Optional<ContainerTarget> terminalPlace(ServerPlayer player, ContainerTarget target) {
        return standsInTheWorld(target) ? PhysicalContainerLocationBinding.inTheWorld(player, target) : Optional.of(target);
    }

    private static boolean standsInTheWorld(ContainerTarget target) {
        return target.accessKind() == AccessKind.WIRED_NETWORK || target.accessKind() == AccessKind.PHYSICAL;
    }

    private static boolean sameBlock(ContainerTarget extra, ContainerTarget resolved) {
        return extra.hasAccessPosition()
                && resolved.hasAccessPosition()
                && extra.dimensionId().equals(resolved.dimensionId())
                && extra.accessPosition().equals(resolved.accessPosition());
    }

    /**
     * What a click needs its button for: in every screen, the hotbar or off-hand cell that a key press trades with; and
     * for a proven two-cell Cannon Boat session, the native throw receipt.
     */
    public static void beginCannonBoatClick(ActionToken token, int button) {
        // A click in the player's own inventory has no session, and so no store.
        if (token == null || token.session == null) return;
        try {
            if (token.ownCells != null) {
                token.ownCells.pressed(token.player, token.session.menu, button);
            } else if (token.clickType == ClickType.SWAP) {
                if (token.clickedRole.isRealDeviceCustody()) {
                    token.keySwap = KeySwap.of(token.player, token.session.menu, token.clickedSlotIndex, button);
                }
            } else if (token.isCannonBoatThrow() && (button == 0 || button == 1)) {
                token.cannonBoatThrow = NeoForgeItemDropAuditBridge.beginCannonBoatThrow(
                        token.player, token.session.menu, token.clickedSlotIndex, button);
                token.cannonBoatThrowButton = button;
            }
        } catch (Throwable failure) {
            entryFailed("cannon boat click preparation", token.player, failure);
        }
    }

    /** Completes one successful Minecraft menu action without invoking menu behavior again. */
    public static void afterSuccessfulMenuAction(
            ServerPlayer player, AbstractContainerMenu menu,
            NeoForgeItemDropAuditBridge.Boundary dropBoundary, ActionToken token) {
        lookAtHeldItem(player, menu);
        if (token == null) return;
        // R2-menu: the outermost catch of this entry point covers the whole method, the token and session
        // checks before the two branches included (review-01 NIT-1).
        try {
            Session session = token.session;
            // Taking the action-bound proof clears it on every exit.
            var override = ItemClickOverrideProof.takeOutcome(token.player, menu,
                    new ItemClickOverrideProof.ActionKey(token.proofSessionId, token.actionSequence));
            var overrideProof = override.handled();
            // A swap put the marked item down. That is certain only now: its slot can change before the next click.
            if (override.unchangedUnhandled() != null && override.unchangedUnhandled().exchanged(menu)) {
                COMMAND_PICKUP_CURSORS.remove(token.playerId);
            }
            if (session == null && !token.authoritative()) {
                finishInventoryStash(player, menu, token, override);
                return;
            }
            CreativeChestDrag creativeDrag = token.creativeDrag;
            if (creativeDrag != null) {
                if (creativeDrag.finished) return;
                creativeDrag.finished = true;
                session.creativeChestDrag = null;
            }
            if (token.cannonBoatClickEnded) return;
            var boatToss = token.endCannonBoatThrow(true);
            if (token.authoritative()) {
                ActionToken active = ACTIVE_AUTHORITATIVE_ACTION.get();
                if (active != token) token.abortAuthoritative();
                ACTIVE_AUTHORITATIVE_ACTION.remove();
            }
            session.actionInProgress = false;
            ThrowClick throwClick = session.throwClick;
            session.throwClick = null;
            boolean reconciledRobitDrop = session.reconciledRobitDropAction == token.actionSequence;
            session.reconciledRobitDropAction = 0;
            // GF-WARNINGS (B46, KLL R5; GF-QUICKMOVE carry "the close inside a click"): the player, menu or session
            // changed before this action completed. It records nothing, as before, and is named and counted.
            String changed = player == null || player.getUUID() == null || player != token.player ? "player"
                    : menu == null || session.menu != menu ? "menu"
                    : SESSIONS.get(player.getUUID()) != session ? "session"
                    : player.containerMenu != menu ? "open-menu"
                    : null;
            if (changed != null) {
                token.abortAuthoritative();
                session.clearActionState();
                SESSIONS.remove(token.playerId, session);
                // r3 NIT-4: a session the tracker itself ended inside this click already has its WARN for it.
                if (!("session".equals(changed) && session.invalidatedWithWarning)) {
                    RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_CONTEXT_CHANGED, changed);
                }
                return;
            }

            if (token.authoritative()) {
                // R2-menu: this branch is guarded too (design 2.2 G); a failure while the evidence is built hands
                // nothing to storage and ends the session, and nothing reaches the mod or packet handling.
                try {
                    if (Ae2WtlibMenuAdapter.WET_MENU.equals(menu.getClass().getName())
                            && token.authoritativeCollector.pendingCount() > 0
                            && (CommandEntryCount.count() != token.commandEntriesMark || CommandPresence.inCommand())) {
                        // An overlapping command leaves the whole WET action unattributable. This is the
                        // authoritative route, so no physical cursor escrow is created for a later click or close.
                        token.abortAuthoritative();
                        session.clearUnresolvedActionEvidence();
                        reportUnattributableAction(session.adapter, "command-during-wireless-encoding-action");
                        return;
                    }
                    boolean dashboard = MekanismQioMenuAdapter.ID.equals(session.adapter.adapterId());
                    if (dashboard && token.authoritativeCollector.pendingCount() > 0 && token.commandDuringAction()) {
                        token.abortAuthoritative();
                        reportUnattributableAction(session.adapter, "command during a QIO Dashboard action");
                        return;
                    }
                    collectPour(player, session, token);
                    boolean complete = token.authoritativeCollector.open();
                    List<AuthoritativeTransactionCollector.Transfer> transfers = dashboard
                            ? token.authoritativeCollector.commitNet() : token.authoritativeCollector.commit();
                    if (complete && token.ownCells != null) {
                        var settled = token.ownCells.settle(player, menu, transfers, token.tossed,
                                session.adapter.ownCells(new MenuAdapterContext(menu, player, false)),
                                token.commandDuringAction());
                        if (settled.isEmpty()) {
                            reportUnattributableAction(session.adapter, UNMATCHED_OWN_CELLS);
                            return;
                        }
                        transfers = settled.orElseThrow();
                    }
                    // A2-44: every transfer's evidence is built first; the action is then published once, whole.
                    List<InventoryTransactionEvidence> action = new ArrayList<>(transfers.size());
                    for (AuthoritativeTransactionCollector.Transfer transfer : transfers) {
                        Optional<ContainerTarget> place = terminalPlace(player,
                                transfer.target() != null ? transfer.target() : token.authoritativeTarget);
                        if (place.isEmpty()) {
                            reportUnattributableAction(session.adapter, "terminal at an unknown place");
                            return;
                        }
                        InventoryTransactionEvidence evidence = new InventoryTransactionEvidence(
                                System.currentTimeMillis(),
                                player.getUUID(),
                                player.getName().getString(),
                                EventTrailEventHandler.isFakePlayer(player),
                                session.sessionId,
                                token.actionSequence,
                                transfer.direction(),
                                transfer.item(),
                                transfer.quantity(),
                                place.orElseThrow(),
                                OwnCellsClick.provider(token.ownCells, transfer, session.adapter.adapterId()),
                                EvidenceKind.AUTHORITATIVE_MOD_OPERATION,
                                InventorySlotRole.STORAGE);
                        action.add(evidence);
                    }
                    publishTransfers(player, besideACommand(token.commandDuringAction(), null, action));
                } catch (Throwable failure) {
                    entryFailed("exact container action completion", player, failure);
                }
                return;
            }

            long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
            InventoryItemIdentity unsureHeld = unsureHeld(session);
            try {
                if (!actionGuardCurrent(session.adapter, token.actionGuard)) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    actionGuardRefused(session);
                    return;
                }
                CapturedActionState captured = capturePhysicalAction(player, session);
                if (captured != null && TackleBoxScreen.isMenu(menu) && TackleBoxScreen.cellsOutOfDate(token.before.device(),
                        captured.device(), token.before.custody(), captured.custody())) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_CONTEXT_CHANGED, "rod-changed");
                    return;
                }
                CapturedActionState after = settleTackleBox(menu, token, captured);
                if (after == null) {
                    endActionOrSession(player, session, adapterFailures, "post-action");
                    return;
                }
                if (!actionGuardCurrent(session.adapter, token.actionGuard)) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    actionGuardRefused(session);
                    return;
                }
                // Freeze the action's current physical location after committed custody
                // capture. The opening/pre-action pose never substitutes for this fact.
                Optional<ContainerTarget> currentTarget = currentPhysicalTarget(player, session)
                        .filter(target -> sameBackingTarget(token.physicalTarget, target, session.adapter)
                                || session.sameMovedEntity(token.physicalTarget, target));
                if (currentTarget.isEmpty()) {
                    endActionOrSession(player, session, adapterFailures, "committed target");
                    return;
                }

                if (recordCommandPickup(token, after.custody(), override)) return;
                if (settleStash(player, menu, token, override, after, currentTarget.orElseThrow())) return;

                boolean scannerDrag = session.isSecurityCraftScanner() && token.clickType == ClickType.QUICK_CRAFT;
                if (session.isSecurityCraftScanner() && !(scannerDrag
                        ? scannerDragMatchesClick(token, after) : scannerCellsMatchClick(player, token, after))) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH, null);
                    return;
                }

                if (session.isDraconiumChest() && !draconiumChestCellsMatchClick(token, after)) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH, null);
                    return;
                }

                if (settledChangedItem(player, session, token, throwClick, after, currentTarget.orElseThrow(), adapterFailures)
                        || settledPour(player, session, token, after, currentTarget.orElseThrow(), adapterFailures)
                        || settledFilterPacket(player, session, token, after, adapterFailures)
                        || settledUnmovedPacket(
                                player, session, token, after, currentTarget.orElseThrow(), adapterFailures)) {
                    return;
                }
                if (session.isAe2Machine() && token.clickedRole == InventorySlotRole.GHOST_FILTER) {
                    if (!samePhysicalCustody(token.before, after)) {
                        discardUnattributableAction(session);
                        reportUnattributableAction(session.adapter, "Interface configuration changed item custody");
                    } else {
                        markHeldTakeIfCommandRan(session, token);
                    }
                    return;
                }
                if (session.isAe2Machine() && token.clickType == ClickType.THROW
                        && token.clickedRole.isRealDeviceCustody()) {
                    completeMachineThrow(player, token, dropBoundary, after, currentTarget.orElseThrow(),
                            adapterFailures);
                    return;
                }
                boolean filterClick = session.isFilterCell(token.clickedSlotIndex);
                if (filterClick && token.before.custody().cursor().equals(after.custody().cursor())
                        && token.before.custody().player().equals(after.custody().player())) {
                    // The cell shows another copy and the player still holds the same items: nothing moved, and a take
                    // held on the cursor is still held.
                    if (session.cursorEscrow.isPresent() && token.commandDuringAction()) {
                        session.heldTakeCommandTainted = true;
                    }
                    return;
                }

                // FU-139: a held backing stack that stayed in its slot is keyed by place, not by its own components
                // (HeldBackingStacks); every other action, and every session without one, compares the whole captures.
                // Only this first pass is keyed: the nested pass and the escrow rule below take the whole captures, so a
                // held stack that is itself a nested click's shell is still checked as one whole stack (FU-139 r2).
                HeldBackingStacks.Keyed keyed = HeldBackingStacks.key(
                        token.before.custody(), token.before.held(), after.custody(), after.held());
                PhysicalInventoryActionCorrelator.Result result =
                        scannerDrag
                                ? PhysicalInventoryActionCorrelator.correlateExact(
                                        keyed.before(), keyed.after(), session.cursorEscrow)
                                : PhysicalInventoryActionCorrelator.correlate(
                                        keyed.before(), keyed.after(), session.cursorEscrow);
                PhysicalInventoryActionCorrelator.Result ordinary = result;
                MenuTransactionAdapter.StackTransition acceptedTransition = null;
                // A scanner drag is credited only from its exact before/after delta: the stack-transition retry
                // rewrites the before snapshot from an adapter's witness, which a drag never has (scanner sessions
                // run on the standard physical adapter, whose witness is empty), and it must not start to.
                if (!scannerDrag && !result.accepted() && result.failureReason()
                        == PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION
                        && overrideProof.isEmpty() && token.stackTransition.isPresent()) {
                    var transition = token.stackTransition.orElseThrow().get();
                    if (transition.isPresent()) {
                        var proof = transition.orElseThrow();
                        var corrected = beforeStackTransition(keyed.before(), proof, session.cursorEscrow);
                        if (corrected.isPresent()) {
                            var retry = PhysicalInventoryActionCorrelator.correlateExact(
                                    corrected.orElseThrow(), keyed.after(), session.cursorEscrow);
                            if (retry.accepted()) {
                                result = retry;
                                acceptedTransition = proof;
                            }
                        }
                    }
                }
                FilterCellMove filterMove = null;
                if (!result.accepted() && overrideProof.isEmpty() && !token.commandDuringAction()
                        && result.failureReason()
                                == PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION) {
                    var move = FilterCellMove.of(token.filterCells, filterCells(session), keyed.before(), keyed.after());
                    if (move.isPresent()) {
                        var retry = PhysicalInventoryActionCorrelator.correlateExact(
                                withDevice(keyed.before(), move.orElseThrow().before()),
                                withDevice(keyed.after(), move.orElseThrow().after()), session.cursorEscrow);
                        if (retry.accepted()) {
                            result = retry;
                            filterMove = move.orElseThrow();
                        }
                    }
                }
                // The player threw items: from the cursor out of the window, or from a cell with the drop key. What
                // came from the device has left it for good, and the rest of a held take stays held. The player's own
                // items write nothing and stay traced.
                Optional<ItemStack> toss = throwClick == null ? Optional.empty() : throwClick.onlyToss();
                Optional<MenuTransactionAdapter.StackTransition> tossChange = result.accepted() || throwClick == null
                        || toss.isPresent() || token.stackTransition.isEmpty() ? Optional.empty()
                        : token.stackTransition.orElseThrow().get().filter(throwClick::tossedAs);
                if (tossChange.isPresent()) toss = Optional.of(throwClick.tossed);
                if (!result.accepted() && toss.isPresent() && overrideProof.isEmpty()
                        && !token.commandDuringAction()
                        && !(session.cursorEscrow.isPresent() && session.heldTakeCommandTainted)) {
                    var item = InventoryItemIdentity.of(toss.orElseThrow());
                    long count = toss.orElseThrow().getCount();
                    // An item that its container changed as it left is compared as it was thrown.
                    var beforeToss = tossChange.flatMap(change ->
                            beforeStackTransition(keyed.before(), change, Optional.empty())).orElse(keyed.before());
                    var dropped = token.clickType == ClickType.THROW
                            ? PhysicalInventoryActionCorrelator.correlateCellToss(beforeToss, keyed.after(),
                                    item, count, token.clickedRole == InventorySlotRole.PLAYER)
                            : PhysicalInventoryActionCorrelator.correlateCursorToss(
                                    keyed.before(), keyed.after(), session.cursorEscrow, item, count);
                    if (dropped.accepted()) {
                        result = dropped;
                        acceptedTransition = tossChange.orElse(null);
                    }
                }
                // GF-NESTED: only after ordinary correlation rejected a click that an item-click
                // override handled. Every row the first pass writes stays as it is.
                PhysicalInventoryRoleResolver.Result nestedRoles = null;
                if (!result.accepted() && !token.commandDuringAction()
                        && (FramingTableScreen.isMenu(menu) || DrawerScreen.isMenu(menu))) {
                    var put = FramingTableScreen.isMenu(menu)
                            ? FramingTableScreen.putFramed(
                                    token.before.device(), after.device(), token.before.custody(), after.custody())
                            : DrawerScreen.putCompacted(
                                    menu, token.before.device(), after.device(), token.before.custody(), after.custody());
                    if (put.isPresent()) {
                        var cells = put.orElseThrow();
                        var retry = PhysicalInventoryActionCorrelator.correlateExact(
                                new PhysicalInventoryActionCorrelator.Snapshot(cells.before(),
                                        token.before.custody().player(), token.before.custody().cursor()),
                                new PhysicalInventoryActionCorrelator.Snapshot(cells.after(),
                                        after.custody().player(), after.custody().cursor()), session.cursorEscrow);
                        if (retry.accepted()) {
                            result = retry;
                            nestedRoles = PhysicalInventoryRoleResolver.resolve(retry,
                                    withStorage(new PhysicalInventoryRoleResolver.RoleSnapshot(Map.of()), cells.before()),
                                    withStorage(new PhysicalInventoryRoleResolver.RoleSnapshot(Map.of()), cells.after()),
                                    session.cursorRoleEscrow);
                        }
                    }
                }
                boolean checkedCreativeRelease = creativeDrag != null
                        && (creativeDrag.nativeCommit || creativeDrag.cancelledRelease);
                if (checkedCreativeRelease) {
                    // The native writes must explain the whole release before the ordinary role and sink path; none
                    // of the readings above may speak for it.
                    result = creativeDrag.reconcile(token, after, ordinary, overrideProof.isPresent());
                    acceptedTransition = null;
                    filterMove = null;
                    nestedRoles = null;
                }
                if (!checkedCreativeRelease && !result.accepted() && overrideProof.isPresent()) {
                    NestedClickCustody.Outcome nested = NestedClickCustody.resolve(
                            overrideProof.orElseThrow(),
                            classifyClickedRole(player, session, overrideProof.orElseThrow().menuSlotIndex()),
                            token.clickType,
                            token.clickedRole,
                            token.clickedSlotIndex,
                            token.before.custody(),
                            after.custody(),
                            session.cursorEscrow,
                            roleSnapshot(token.before.device()),
                            roleSnapshot(after.device()),
                            session.cursorRoleEscrow);
                    if (nested.accepted()) {
                        result = nested.custody().orElseThrow();
                        nestedRoles = nested.roles().orElseThrow();
                    } else {
                        LOGGER.debug("Container action for {} was not attributable as a nested transfer ({})",
                                EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                                nested.reason());
                    }
                }
                OptionalLong kept = overrideProof.isPresent() ? OptionalLong.empty()
                        : craftKeptInTheTable(player, session, token, after, currentTarget.orElseThrow(), adapterFailures);
                if (kept.isPresent()) {
                    // The player and the cursor hold what they held, so a take held on the cursor stays as it is.
                    var transfer = new PhysicalInventoryRoleResolver.RoleTransfer(TransactionDirection.DEPOSIT,
                            token.resultProbe.result().result(), kept.getAsLong(), InventorySlotRole.STORAGE);
                    // A script can add to the table what the craft lost there: the count is not sure.
                    publishTransfers(player, List.of(UnverifiedMoves.marked(physicalTransferEvidence(
                            player, session, token.actionSequence, transfer, currentTarget.orElseThrow()))));
                    return;
                }
                boolean cookingPotCommand = WholeMenuPhysicalTargetResolver.isCookingPotMenu(menu)
                        && (token.commandActiveAtCapture || CommandEntryCount.count() != token.commandEntriesMark
                                || CommandPresence.inCommand());
                if (!result.accepted()) {
                    if (overrideProof.isEmpty() && !adapterFailedSince(adapterFailures)
                            && !token.chestCommandTainted() && isCreativeClone(player, session, token, after, result)) {
                        // FU-301 (Owner D5, 2:17 PM 11-29: "Where they got the item doesn't matter"): a creative
                        // middle-click clone only put a copy on the empty cursor; nothing left or entered the device
                        // or the player's inventory. It writes no row and is not a recording gap. The cursor now holds
                        // the player's own copy, not device items, so its provenance stays proven: the session is not
                        // marked, no escrow is held, and the later deposit of the copy is recorded like any other.
                        session.clearUnresolvedActionEvidence();
                        session.lastPlayerTotals = after.custody().player();
                        LOGGER.debug("A creative clone by {} put a copy on the cursor; nothing was moved",
                                EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
                        return;
                    }
                    if (throwClick != null && throwClick.cell.isEmpty() && session.cursorEscrow.isEmpty()
                            && token.before.device().slots().equals(after.device().slots())) {
                        // A throw out of the window, and something else ran in the same click, such as a pack's command.
                        // The player held nothing taken from the container, and none of its cells changed, so nothing of
                        // it moved: no row, and no recording gap. What is on the cursor now didn't come from it either,
                        // so the next put is recorded with the items that really go in.
                        session.clearUnresolvedActionEvidence();
                        session.lastPlayerTotals = after.custody().player();
                        LOGGER.debug("Something else ran while {} threw items out of the window; the container is unchanged",
                                EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
                        return;
                    }
                    if (token.resultProbe != null && overrideProof.isEmpty()
                            && !adapterFailedSince(adapterFailures)) {
                        OptionalLong delivered = committedMenuResult(player, session, token, after, result,
                                currentTarget.orElseThrow(), toss, adapterFailures);
                        if (delivered.isPresent()) {
                            // Account for the crafted increment now. A proven take already on the cursor
                            // keeps its own custody until it is stowed or returned at close.
                            var transfer = new PhysicalInventoryRoleResolver.RoleTransfer(
                                    TransactionDirection.WITHDRAWAL, token.resultProbe.result().result(),
                                    delivered.getAsLong(), InventorySlotRole.STORAGE);
                            var priorEscrow = session.cursorEscrow;
                            var priorRoleEscrow = session.cursorRoleEscrow;
                            long creditedCursorQuantity = priorEscrow.isPresent()
                                    ? Math.addExact(session.robitCraftedCursorQuantity, delivered.getAsLong()) : 0L;
                            session.clearUnresolvedActionEvidence();
                            session.cursorEscrow = priorEscrow;
                            session.cursorRoleEscrow = priorRoleEscrow;
                            session.robitCraftedCursorQuantity = creditedCursorQuantity;
                            session.lastPlayerTotals = after.custody().player();
                            publishTransfers(player, List.of(craftTakeEvidence(token,
                                    player, session, token.actionSequence, transfer, currentTarget.orElseThrow())));
                            return;
                        }
                    }
                    if (boatToss.isPresent() && overrideProof.isEmpty()
                            && result.failureReason() == PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION
                            && !adapterFailedSince(adapterFailures)
                            && settleCannonBoatThrow(token, after, currentTarget.orElseThrow(), boatToss.orElseThrow())) {
                        return;
                    }
                    // GF-NESTED (apotheosis#8): read before the escrow is cleared below.
                    Optional<PhysicalInventoryRoleResolver.RoleTransfer> escrowWithdrawal =
                            NestedClickCustody.escrowLeftTheCursor(
                                    token.clickType,
                                    token.clickedRole,
                                    token.before.custody(),
                                    after.custody(),
                                    session.cursorEscrow,
                                    session.cursorRoleEscrow);
                    boolean compatibleEscrow = escrowWithdrawal.isPresent()
                            && isTransferCompatibleWithAction(player, token, escrowWithdrawal.orElseThrow(), null);
                    if (escrowWithdrawal.isPresent() && securityCraftCommandOverlap(token)) {
                        refuseOutsideClickPath(player, token);
                        return;
                    }
                    boolean droppedByFilterClick = filterClick
                            && (session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent());
                    discardUnattributableAction(session);
                    LOGGER.debug("Container action for {} was not attributable ({})",
                            EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                            result.failureReason());
                    boolean escrowPublished = false;
                    if (!checkedCreativeRelease && escrowWithdrawal.isPresent() && !token.isCannonBoatThrow()) {
                        if (refusePoweredSawCommand(token)) return;
                        if (!cookingPotCommand && compatibleEscrow && !adapterFailedSince(adapterFailures)) {
                            var held = besideACommand(token.commandDuringAction(), unsureHeld,
                                    heldTakeEvidence(player, session, token.actionSequence,
                                            escrowWithdrawal.orElseThrow(), currentTarget.orElseThrow()));
                            publishTransfers(player, held);
                            escrowPublished = !held.isEmpty();
                        } else {
                            LOGGER.debug("The escrowed withdrawal for {} was not written: the action's role check or "
                                            + "an adapter failure refused it",
                                    EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
                        }
                    }
                    // GF-WARNINGS (B45, r2 m-2): counted only when no row was written for this click: the first pass
                    // refused, the nested pass (if it ran) refused too, and the escrow rule published nothing. The
                    // detail is the first pass's reason only; the nested reason stays in the debug line above.
                    // F-1 (b): a take held on the cursor that a filter click dropped is counted as that.
                    if (droppedByFilterClick && !escrowPublished) {
                        closeCursorUntraced(session, "ghost-filter-click");
                    } else if (!escrowPublished && !(reconciledRobitDrop
                            && result.failureReason() == PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION)) {
                        reportUnattributableAction(session.adapter, String.valueOf(result.failureReason()));
                    }
                    return;
                }

                PhysicalInventoryRoleResolver.Result roleResult = nestedRoles != null
                        ? nestedRoles
                        : filterMove != null
                        ? PhysicalInventoryRoleResolver.resolve(
                                result,
                                withStorage(roleSnapshot(token.before.device()), filterMove.before()),
                                withStorage(roleSnapshot(after.device()), filterMove.after()),
                                session.cursorRoleEscrow)
                        : PhysicalInventoryRoleResolver.resolve(
                                result,
                                roleSnapshot(token.before.device(), acceptedTransition
                                        != null && acceptedTransition.source() == MenuTransactionAdapter.PreviousCustody.DEVICE
                                        ? acceptedTransition : null),
                                roleSnapshot(after.device()),
                                session.cursorRoleEscrow);
                if (!roleResult.accepted()) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    LOGGER.debug("Container action for {} had ambiguous slot-role evidence ({})",
                            EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                            roleResult.failureReason());
                    RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_ROLE_AMBIGUOUS,
                            String.valueOf(roleResult.failureReason()));
                    return;
                }

                if (!roleResult.transfers().isEmpty() && refusePoweredSawCommand(token)) return;

                var provenTransition = acceptedTransition;
                var provenFilterMove = filterMove;
                var traded = tradedStacks(token, roleResult.transfers());
                if (traded.isPresent()) token.tradedCell = token.keySwap.slot();
                var transfers = traded.orElse(roleResult.transfers());
                // A pattern put into another Autocrafter resolves no transfer of the screen, but is two rows.
                var patternMoves = session.patternMoves == null
                        ? Optional.of(new AutocrafterPatternMoves.Settled(List.of(), false))
                        : session.patternMoves.settle(token.before.device().slots(), after.device().slots(),
                                roleResult.transfers(), session.cursorEscrow, result.nextEscrow())
                                .map(settled -> traded.isEmpty() ? settled : session.patternMoves.traded(
                                        settled, token.clickedSlotIndex, token.keySwap));
                boolean unprovedCannonBoatThrow = token.isCannonBoatThrow()
                        && (!roleResult.transfers().isEmpty()
                        || !result.nextEscrow().equals(session.cursorEscrow)
                        || !roleResult.nextEscrow().equals(session.cursorRoleEscrow));
                boolean incompatibleTransfer = unprovedCannonBoatThrow || patternMoves.isEmpty()
                        || !patternMoves.orElseThrow().moves().isEmpty() && token.commandTaintedStorageTransfer()
                        || transfers.stream().anyMatch(transfer ->
                        !(provenFilterMove != null && provenFilterMove.covers(transfer))
                        && !isTransferCompatibleWithAction(player, token, transfer, provenTransition));
                boolean commandTaintedTake = (result.nextEscrow().isPresent() || roleResult.nextEscrow().isPresent())
                        && (token.commandTaintedStorageTransfer() || token.chestCommandTainted());
                boolean commandTaintedGeneratorTake =
                        (result.nextEscrow().isPresent() || roleResult.nextEscrow().isPresent())
                                && token.generatorCommandTainted();
                // A pickup can acquire escrow with no resolved transfer. Refuse both kinds of command-tainted
                // custody now, while the action still has its command mark, before a later click or close settles it.
                boolean commandTaintedCookingPot = cookingPotCommand
                        && (!roleResult.transfers().isEmpty() || result.nextEscrow().isPresent());
                if (incompatibleTransfer || commandTaintedTake || commandTaintedGeneratorTake
                        || commandTaintedCookingPot
                        || ((!roleResult.transfers().isEmpty() || result.nextEscrow().isPresent()
                                || roleResult.nextEscrow().isPresent()) && securityCraftCommandOverlap(token))) {
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
                        SESSIONS.remove(token.playerId, session);
                    }
                    LOGGER.debug("Container action for {} changed a role outside the proven click path",
                            EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
                    if (token.generatorCommandTainted()) {
                        reportUnattributableAction(session.adapter, "command during generator action");
                    } else {
                        RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH, null);
                    }
                    return;
                }
                if (adapterFailedSince(adapterFailures)) {
                    // R2-menu (design 2.4): an adapter failed while this action was reconciled: it records nothing and
                    // leaves no escrow; the session stays.
                    session.clearUnresolvedActionEvidence();
                    session.cursorProvenanceLost = true;
                    return;
                }

                if (session.robitCraftedCursorQuantity != 0L && (!session.cursorEscrow.equals(result.nextEscrow())
                        || !token.before.custody().cursor().equals(after.custody().cursor()))) {
                    session.robitCraftedCursorQuantity = 0L;
                }
                // Pickup can acquire device custody on an empty cursor without resolving a transfer yet.
                if (result.nextEscrow().isPresent()
                        && (!result.nextEscrow().equals(session.cursorEscrow)
                                || !roleResult.nextEscrow().equals(session.cursorRoleEscrow))
                        && refusePoweredSawCommand(token)) return;

                // Only a click that settles some of the held take writes its unsure count; a take beside it is sure.
                if (result.nextEscrow().equals(session.cursorEscrow)) unsureHeld = null;
                // The mark follows the held item, also when a bundle or box gave or took something. A clean swap for
                // another item starts a clean take.
                Slot clicked = token.clickedSlotIndex >= 0 && token.clickedSlotIndex < menu.slots.size()
                        ? menu.getSlot(token.clickedSlotIndex) : null;
                session.heldTakeCommandTainted = result.nextEscrow().isPresent() && (token.commandDuringAction()
                        || session.heldTakeCommandTainted && session.cursorEscrow.isPresent()
                                && stillInHand(session.cursorEscrow.orElseThrow().item(), clicked, menu.getCarried()));
                // A take that lay in the hand before the command, and is owed as before, keeps its sure count.
                session.heldCountUnsure = session.heldTakeCommandTainted && (session.heldCountUnsure
                        || token.commandDuringAction() && !result.nextEscrow().equals(session.cursorEscrow));
                session.cursorEscrow = result.nextEscrow();
                session.cursorRoleEscrow = roleResult.nextEscrow();
                session.lastPlayerTotals = after.custody().player();
                session.lastCursorTotals = after.custody().cursor();
                session.lastClickTarget = currentTarget.orElseThrow();
                if (session.cursorEscrow.isPresent() && session.savesHeldContentsOnClose()) {
                    session.lastCloseHeldPins = after.held();
                }
                // A2-44: every transfer's evidence is built first; the action is then published once, whole.
                if (session.patternMoves != null) {
                    publishTransfers(player, besideACommand(token.commandDuringAction(), unsureHeld,
                            patternEvidence(player, session, token.actionSequence, patternMoves.orElseThrow())));
                    return;
                }
                List<InventoryTransactionEvidence> action = new ArrayList<>(transfers.size());
                for (PhysicalInventoryRoleResolver.RoleTransfer transfer : transfers) {
                    action.add(physicalTransferEvidence(
                            player, session, token.actionSequence, transfer, currentTarget.orElseThrow()));
                }
                publishTransfers(player, besideACommand(token.commandDuringAction(), unsureHeld, action));
            } catch (RuntimeException | LinkageError failure) {
                endActionOrSession(player, session, adapterFailures, "post-action");
                LOGGER.warn("Container action reconciliation failed for {}; no transaction was attributed ({})",
                        EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                        EventTrailDiagnostics.safeFailureSummary(failure));
            } catch (Throwable failure) {
                // R2-menu: nothing reaches packet handling after the click has happened.
                entryFailed("container action completion", player, failure);
            }
        } catch (Throwable failure) {
            entryFailed("container action completion", player, failure);
        }
    }

    /** The same for a click that opened no drop window. */
    public static void afterSuccessfulMenuAction(
            ServerPlayer player, AbstractContainerMenu menu, ActionToken token) {
        afterSuccessfulMenuAction(player, menu, null, token);
    }

    /** What this machine's cells hold besides items now, or null when it could not be read (counted). */
    private static Map<Object, Long> machineFluids(ServerPlayer player, Session session) {
        try {
            return session.adapter.heldFluids(new MenuAdapterContext(session.menu, player, false));
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_CAPTURE, failure);
            return null;
        }
    }

    /**
     * Fluid poured between the carried containers and the machine by the screen's own packet. No item enters a cell, but
     * the container used goes in as it was and comes back as it is now, so both are written. Only when the containers
     * changed one for one, and what they lost or gained is exactly what the cells gained or lost: anything else that
     * moved fluid is counted and writes nothing. Returns whether the packet moved fluid.
     */
    private static boolean settledPour(ServerPlayer player, Session session, ActionToken token,
            CapturedActionState after, ContainerTarget target, long adapterFailures) {
        if (session.screenPacket != token || token.fluidsBefore == null
                || !token.before.device().slots().equals(after.device().slots())) return false;
        Map<Object, Long> now = machineFluids(player, session);
        if (now == null || now.equals(token.fluidsBefore)) return false;

        Map<InventoryItemIdentity, Long> changed = playerChange(token, after, Optional.empty());
        Map<Object, Long> gained = new HashMap<>(now);
        token.fluidsBefore.forEach((fluid, amount) -> gained.merge(fluid, -amount, Long::sum));

        if (token.commandTaintedStorageTransfer() || !poured(session, gained, changed)
                || adapterFailedSince(adapterFailures)) {
            if (token.before.custody().equals(after.custody())) {
                markHeldTakeIfCommandRan(session, token);
            } else if (session.cursorEscrow.isPresent()) {
                discardUnattributableAction(session);
            }
            reportUnattributableAction(session.adapter, UNMATCHED_POUR);
            return true;
        }

        List<PhysicalInventoryRoleResolver.RoleTransfer> moves = new ArrayList<>();
        InventoryItemIdentity unsureHeld = unsureHeld(session);
        if (session.cursorEscrow.isPresent()) {
            // A container taken from this machine and used before it was put away was taken.
            var taken = session.cursorRoleEscrow.orElseThrow();
            long held = Math.min(taken.quantity(), after.custody().cursor().getOrDefault(taken.item(), 0L));
            if (held < taken.quantity()) {
                moves.add(new PhysicalInventoryRoleResolver.RoleTransfer(
                        TransactionDirection.WITHDRAWAL, taken.item(), taken.quantity() - held, taken.role()));
                keepHeldTake(session, taken.item(), held, taken.role());
            }
            session.lastPlayerTotals = after.custody().player();
            session.lastCursorTotals = after.custody().cursor();
            session.lastClickTarget = target;
        }
        moves.addAll(pourMoves(changed));
        publishTransfers(player, besideACommand(token.commandDuringAction(), unsureHeld, moves.stream()
                .map(move -> physicalTransferEvidence(player, session, token.actionSequence, move, target)).toList()));
        return true;
    }

    /** What the player gained and lost in this action, the thrown stacks included: those went through the player's hands. */
    private static Map<InventoryItemIdentity, Long> playerChange(
            ActionToken token, CapturedActionState after, Optional<ItemStack> thrown) {
        Map<InventoryItemIdentity, Long> changed = new HashMap<>();
        after.custody().player().forEach((item, count) -> changed.merge(item, count, Long::sum));
        after.custody().cursor().forEach((item, count) -> changed.merge(item, count, Long::sum));
        token.tossed.forEach(stack -> add(changed, stack));
        thrown.ifPresent(stack -> add(changed, stack));
        token.before.custody().player().forEach((item, count) -> changed.merge(item, -count, Long::sum));
        token.before.custody().cursor().forEach((item, count) -> changed.merge(item, -count, Long::sum));
        changed.values().removeIf(count -> count == 0L);
        return changed;
    }

    /** A physical screen's cells beside the block's own store, and how many of each kind of item lie in them. */
    private record BesideCells(MenuTransactionAdapter.OwnCells cells, Map<Item, Long> kinds) {}

    private static Map<Item, Long> kinds(Map<InventoryItemIdentity, Long> items) {
        Map<Item, Long> kinds = new HashMap<>();
        items.forEach((item, count) -> kinds.merge(item.stackWithCount(1).getItem(), count, Long::sum));
        return kinds;
    }

    /** Null for a screen without such cells, and when they could not be read (counted). */
    private static BesideCells besideCells(ServerPlayer player, Session session) {
        try {
            var cells = session.adapter.ownCells(new MenuAdapterContext(session.menu, player, false));
            if (cells.isEmpty()) return null;
            Map<Item, Long> kinds = new HashMap<>();
            for (var cell : cells.orElseThrow().cells()) {
                ItemStack lies = cell.read();
                if (!lies.isEmpty()) kinds.merge(lies.getItem(), (long) lies.getCount(), Long::sum);
            }
            return new BesideCells(cells.orElseThrow(), kinds);
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_CAPTURE, failure);
            return null;
        }
    }

    /**
     * An item that the screen changes as it is laid down or picked up: AE2 writes a card and kept filters into the
     * storage cell in a Cell Workbench, and links a terminal in a Wireless Access Point. The block then never holds the
     * exact item that left the hand, so the exact comparison refuses the click. Here the two sides are compared by kind
     * of item, only to find that they balance; each row carries the exact item that left or reached the player. Two
     * different items of one kind could stand for each other, so such a click writes nothing and is counted, and so is
     * one with a command in it. Returns whether the action is settled; every other click goes on to the usual rules.
     *
     * <p>A filter set at a Cell Workbench is written into the storage cell lying there too. The player and the block hold
     * as many of each item as before, so nothing moved, and what is on the cursor stays known for the next click.</p>
     */
    private static boolean settledChangedItem(ServerPlayer player, Session session, ActionToken token,
            ThrowClick throwClick, CapturedActionState after, ContainerTarget target, long adapterFailures) {
        BesideCells before = token.besideBefore;
        if (before != null && token.clickedRole == InventorySlotRole.GHOST_FILTER
                && playerChange(token, after, Optional.empty()).isEmpty()
                && kinds(token.before.custody().device()).equals(kinds(after.custody().device()))) {
            markHeldTakeIfCommandRan(session, token);
            return true;
        }
        if (before == null || session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent()) return false;
        // These clicks move only the clicked cell's item, and the player's own cell is none of the screen's.
        boolean ownCell = token.clickedRole == InventorySlotRole.PLAYER && token.clickType != ClickType.QUICK_MOVE
                && token.clickType != ClickType.PICKUP_ALL;
        Optional<ItemStack> thrown = throwClick == null ? Optional.empty() : throwClick.onlyToss();
        if (ownCell || throwClick != null && !throwClick.tossed.isEmpty() && thrown.isEmpty()) return false;

        Map<InventoryItemIdentity, Long> changed = playerChange(token, after, thrown);
        Map<InventoryItemIdentity, Long> exact = new HashMap<>(changed);
        after.custody().device().forEach((item, count) -> exact.merge(item, count, Long::sum));
        token.before.custody().device().forEach((item, count) -> exact.merge(item, -count, Long::sum));
        BesideCells now = besideCells(player, session);
        if (changed.isEmpty() || exact.values().stream().allMatch(count -> count == 0L)
                || now == null || !before.cells().sameAs(now.cells())) return false;

        Map<Item, Long> kinds = kinds(exact);
        if (!kinds.values().stream().allMatch(count -> count == 0L)) {
            // A storage cell that goes in shows its own cards with it, so the block's store is asked alone first.
            now.kinds().forEach((item, count) -> kinds.merge(item, count, Long::sum));
            before.kinds().forEach((item, count) -> kinds.merge(item, -count, Long::sum));
            if (!kinds.values().stream().allMatch(count -> count == 0L)) return false;
        }
        long items = changed.keySet().stream().map(item -> item.stackWithCount(1).getItem()).distinct().count();
        if (items != changed.size() || token.commandDuringAction() || adapterFailedSince(adapterFailures)) {
            discardUnattributableAction(session);
            reportUnattributableAction(session.adapter, "item changed by its own screen");
            return true;
        }
        session.lastPlayerTotals = after.custody().player();
        session.lastCursorTotals = after.custody().cursor();
        session.lastClickTarget = target;
        publishTransfers(player, pourMoves(changed).stream()
                .map(move -> physicalTransferEvidence(player, session, token.actionSequence, move, target)).toList());
        return true;
    }

    /** Every container used goes in as it was; then every container that came back is taken as it is now. */
    private static List<PhysicalInventoryRoleResolver.RoleTransfer> pourMoves(Map<InventoryItemIdentity, Long> changed) {
        List<PhysicalInventoryRoleResolver.RoleTransfer> moves = new ArrayList<>();
        changed.forEach((item, count) -> {
            if (count < 0L) moves.add(new PhysicalInventoryRoleResolver.RoleTransfer(
                    TransactionDirection.DEPOSIT, item, -count, InventorySlotRole.STORAGE));
        });
        changed.forEach((item, count) -> {
            if (count > 0L) moves.add(new PhysicalInventoryRoleResolver.RoleTransfer(
                    TransactionDirection.WITHDRAWAL, item, count, InventorySlotRole.STORAGE));
        });
        return moves;
    }

    /**
     * One container came back for each one used, and each fluid the machine {@code gained} (or lost, below zero) is
     * exactly what those containers lost or gained.
     */
    private static boolean poured(
            Session session, Map<Object, Long> gained, Map<InventoryItemIdentity, Long> changed) {
        long containers = 0L;
        Map<Object, Long> balance = new HashMap<>(gained);
        try {
            for (var change : changed.entrySet()) {
                long count = change.getValue();
                containers += count;
                session.adapter.containedFluids(change.getKey().stackWithCount(1))
                        .forEach((fluid, amount) -> balance.merge(fluid, amount * count, Long::sum));
            }
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_CAPTURE, failure);
            return false;
        }
        return !changed.isEmpty() && containers == 0L && balance.values().stream().allMatch(left -> left == 0L);
    }

    /** What is left on the cursor of a take from this machine. */
    private static void keepHeldTake(
            Session session, InventoryItemIdentity item, long held, InventorySlotRole role) {
        session.cursorEscrow = held == 0L ? Optional.empty()
                : Optional.of(new PhysicalInventoryActionCorrelator.CursorEscrow(item, held));
        session.cursorRoleEscrow = held == 0L ? Optional.empty()
                : Optional.of(new PhysicalInventoryRoleResolver.RoleEscrow(item, held, role));
    }

    /** Null for a screen that writes no filters into an item lying there, and when it could not be read (counted). */
    private static ItemStack withoutFilters(ServerPlayer player, Session session) {
        try {
            return session.adapter.withoutFilters(new MenuAdapterContext(session.menu, player, false)).orElse(null);
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_CAPTURE, failure);
            return null;
        }
    }

    /**
     * AE2's screen sends a click on a filter, and its buttons that fill or clear the filters, as a packet that names no
     * slot. At a Cell Workbench the filters are written into the storage cell lying there, so the block no longer holds
     * the exact item it held. Nothing moved only if the inventory and the cursor each hold exactly what they held, and
     * the cell is the same one apart from its filters, with its cards in it. Then what is on the cursor stays known, a
     * take from this machine included. A command in the packet, a failed read, or anything else that changed leaves it
     * to the usual refusals.
     */
    private static boolean settledFilterPacket(ServerPlayer player, Session session, ActionToken token,
            CapturedActionState after, long adapterFailures) {
        ItemStack before = token.withoutFiltersBefore;
        if (session.screenPacket != token || before == null || token.commandDuringAction()
                || !token.before.custody().player().equals(after.custody().player())
                || !token.before.custody().cursor().equals(after.custody().cursor())) return false;
        ItemStack now = withoutFilters(player, session);
        return now != null && ItemStack.matches(before, now) && !adapterFailedSince(adapterFailures);
    }

    /**
     * A screen's own packet that moved no item in or out: a filter edit or a setting. A take still held on the cursor
     * stays held; one the player used up there was taken.
     */
    private static boolean settledUnmovedPacket(ServerPlayer player, Session session, ActionToken token,
            CapturedActionState after, ContainerTarget target, long adapterFailures) {
        if (session.screenPacket != token || !token.before.device().slots().equals(after.device().slots())) return false;
        if (session.cursorEscrow.isEmpty()) return true;
        if (!token.before.custody().equals(after.custody())) {
            var used = NestedClickCustody.escrowLeftTheCursor(ClickType.PICKUP, InventorySlotRole.PLAYER,
                    token.before.custody(), after.custody(), session.cursorEscrow, session.cursorRoleEscrow);
            if (used.isEmpty() || token.commandTaintedStorageTransfer() || adapterFailedSince(adapterFailures)) return false;
            var taken = used.orElseThrow();
            long held = session.cursorEscrow.orElseThrow().quantity() - taken.quantity();
            keepHeldTake(session, taken.item(), held, taken.role());
            logActionTransfer(player, session, token.actionSequence, taken, target);
        } else {
            markHeldTakeIfCommandRan(session, token);
        }
        session.lastPlayerTotals = after.custody().player();
        session.lastCursorTotals = after.custody().cursor();
        session.lastClickTarget = target;
        return true;
    }

    /** A command ran in a click or packet that left the held take where it was: what it did to that item is unknown. */
    private static void markHeldTakeIfCommandRan(Session session, ActionToken token) {
        if (session.cursorEscrow.isPresent() && token.commandDuringAction()) session.heldTakeCommandTainted = true;
    }

    private static ActionToken captureInventoryStash(
            ServerPlayer player, AbstractContainerMenu menu, int slot, ClickType clickType) {
        if (!(menu instanceof InventoryMenu inventoryMenu) || menu != player.inventoryMenu || player.containerMenu != menu
                || clickType != ClickType.PICKUP && clickType != ClickType.PICKUP_ALL && clickType != ClickType.CLONE
                || ACTIVE_INVENTORY_STASH.get() != null
                || player.isSpectator() || !player.isAlive()
                || player.getServer() == null || !player.getServer().isSameThread()
                || slot < 0 || slot >= menu.slots.size() || !isMenuSlotCountWithinObservationBound(menu.slots.size())) {
            return null;
        }
        CapturedActionState before;
        if (menu.getCarried().isEmpty() || clickType != ClickType.PICKUP
                || ItemShellContents.stashShell(menu.getSlot(slot).getItem()) == null) {
            // Not a stash, but it can fill the hand, or add to it, while a command enters from a slot callback. What the
            // hand held before is enough to mark that.
            Snapshot held = snapshotCursor(menu);
            before = held.complete ? new CapturedActionState(new PhysicalInventoryActionCorrelator.Snapshot(
                    Map.of(), Map.of(), held.totals), null, List.of()) : null;
        } else {
            if (!EventTrailManager.getInstance().admitCapture()) return null;
            before = captureInventoryStashState(player, inventoryMenu);
        }
        if (before == null) return null;
        Slot clicked = menu.getSlot(slot);
        InventorySlotRole role = clicked.container == player.getInventory()
                || isPersonalCraftingInput(player, menu, slot, clicked)
                ? InventorySlotRole.PLAYER : InventorySlotRole.UNKNOWN;
        ContainerTarget inventory = stashInventoryTarget(player);
        ActionToken token = new ActionToken(player, null, 1L, menu, before, clickType, role, slot,
                Optional.empty(), inventory, Optional.empty(), Optional.empty(), Map.of(), Map.of(), List.of(), null, null, null);
        ACTIVE_INVENTORY_STASH.set(token);
        return token;
    }

    private static boolean isPersonalCraftingInput(ServerPlayer player, AbstractContainerMenu menu, int index, Slot slot) {
        // InventoryMenu slot zero is the result. Slots one through four are the ordinary, writable 2-by-2 inputs.
        return menu == player.inventoryMenu && index >= 1 && index <= 4 && slot.getClass() == Slot.class
                && slot.container == player.inventoryMenu.getCraftSlots() && slot.getContainerSlot() == index - 1;
    }

    private static CapturedActionState captureInventoryStashState(ServerPlayer player, InventoryMenu menu) {
        var inventorySlots = player.getInventory();
        var grid = menu.getCraftSlots();
        int inventorySize = inventorySlots.getContainerSize();
        Snapshot inventory = snapshotItems(inventorySize + grid.getContainerSize(),
                index -> index < inventorySize ? inventorySlots.getItem(index) : grid.getItem(index - inventorySize), null);
        Snapshot cursor = snapshotCursor(menu);
        if (!inventory.complete || !cursor.complete) return null;
        return new CapturedActionState(
                new PhysicalInventoryActionCorrelator.Snapshot(Map.of(), inventory.totals, cursor.totals),
                null, List.of());
    }

    private static void finishInventoryStash(ServerPlayer player, AbstractContainerMenu menu, ActionToken token,
            ItemClickOverrideProof.Outcome override) {
        if (ACTIVE_INVENTORY_STASH.get() != token) return;
        ACTIVE_INVENTORY_STASH.remove();
        if (player != token.player || menu != token.actionMenu || player.containerMenu != menu
                || !(menu instanceof InventoryMenu inventoryMenu) || menu != player.inventoryMenu
                || SESSIONS.containsKey(token.playerId)) {
            if (token.stashSlot != null) RecordingGaps.drop(null, RecordingGaps.Gap.ACTION_CONTEXT_CHANGED, "stash menu");
            return;
        }
        if (token.stashSlot == null && (menu.getCarried().isEmpty() || !token.commandDuringAction())) return;
        CapturedActionState after = captureInventoryStashState(player, inventoryMenu);
        if (after == null) {
            stashGap(token, "unreadable stash custody");
            return;
        }
        if (!recordCommandPickup(token, after.custody(), override)) {
            settleStash(player, menu, token, override, after, token.physicalTarget);
        }
    }

    /**
     * Marks the item in the hand when the hand got it, or got more of it, while a command ran. A later stash of it writes
     * only the put, never a take: once unproven items are in a stack, no part of that stack is proven. The mark changes
     * only a stash: an open container goes on to its own custody and command rules. A box that was only emptied into the
     * clicked one gained nothing.
     */
    private static boolean recordCommandPickup(ActionToken token, PhysicalInventoryActionCorrelator.Snapshot after,
            ItemClickOverrideProof.Outcome override) {
        var held = token.before.custody().cursor();
        var gained = after.cursor().entrySet().stream()
                .filter(now -> now.getValue() > held.getOrDefault(now.getKey(), 0L)).findFirst();
        if (gained.isEmpty() || !token.commandDuringAction()) return false;
        var slot = token.stashSlot;
        var proof = override.handled().orElse(null);
        if (slot != null && proof != null && slot.agreesWith(proof, token.actionMenu, token.clickedSlotIndex)
                && NestedClickCustody.resolveStash(slot, proof) != null) return false;
        COMMAND_PICKUP_CURSORS.put(token.playerId, token.actionMenu.getCarried().getItem());
        if (token.session != null || token.clickType != ClickType.PICKUP || !held.isEmpty()) return false;
        stashGap(token, "command during cursor pickup");
        return true;
    }

    /**
     * Read at the start of every click: the mark belongs to the item, not to the hand. It ends once the hand is empty or
     * holds another item, so a stack swapped into the hand has none, and the marked stack is a new pickup when it is
     * taken up again. A swap for the same kind of item has already ended it, at the end of its own click. A box, bundle
     * or pouch that gave or took something stays marked, and so does the rest of a stack that was put down in part. A
     * click inside another click changes nothing.
     */
    private static void endMarkOfAnotherItem(ServerPlayer player, AbstractContainerMenu menu) {
        Item mark = COMMAND_PICKUP_CURSORS.get(player.getUUID());
        if (mark == null || openPhysicalAction(player, menu).isPresent()) return;
        if (!menu.getCarried().is(mark)) COMMAND_PICKUP_CURSORS.remove(player.getUUID());
    }

    /**
     * Read at the end of a click, for a container take still in the hand: whether the hand still holds {@code item}. A
     * box, bundle or pouch that gave or took something has new components and is still that item. Another stack of the
     * same kind is not: then that item lies in the slot that was just clicked.
     */
    private static boolean stillInHand(InventoryItemIdentity item, Slot clicked, ItemStack inHand) {
        if (inHand.isEmpty()) return false;
        if (item.equals(InventoryItemIdentity.of(inHand))) return true;
        return item.stackWithCount(1).is(inHand.getItem()) && (clicked == null || !clicked.hasItem()
                || !item.equals(InventoryItemIdentity.of(clicked.getItem())));
    }

    /** True means this click belongs to the stash path, including an attempted stash with conflicting evidence. */
    private static boolean settleStash(ServerPlayer player, AbstractContainerMenu menu, ActionToken token,
            ItemClickOverrideProof.Outcome override, CapturedActionState after, ContainerTarget host) {
        var slot = token.stashSlot;
        if (slot == null) return false;
        ItemStack finalReceiver = slot.slot().getItem();
        ItemStack finalSource = menu.getCarried();
        var proof = override.handled().orElse(null);
        ItemStack committedReceiver = proof == null ? finalReceiver : proof.clickedAfter();
        if (ItemStack.matches(slot.receiver(), committedReceiver)
                && ItemStack.matches(slot.source(), proof == null ? finalSource : proof.carriedAfter())
                && ItemStack.matches(slot.receiver(), finalReceiver) && ItemStack.matches(slot.source(), finalSource)) {
            return false;
        }
        if (slot.shell() == StashShell.SHULKER_BOX && !ItemShellContents.hasShulkerReceipt(committedReceiver)
                && !ItemShellContents.hasShulkerReceipt(finalReceiver)) return false;
        if (proof == null && !ItemStack.isSameItem(slot.receiver(), finalReceiver)) return false;
        // No override handled the click, so a filter cell only shows another copy: that is for the filter rule, which
        // keeps a held take.
        if (proof == null && token.session != null && token.session.isFilterCell(token.clickedSlotIndex)) return false;

        boolean inventorySlot = slot.slot().container == player.getInventory();
        boolean playerSlot = inventorySlot || (token.session == null
                && isPersonalCraftingInput(player, menu, token.clickedSlotIndex, slot.slot()));
        boolean realSlot = playerSlot ? token.clickedRole == InventorySlotRole.PLAYER
                : token.session != null && token.clickedRole.isRealDeviceCustody();
        if (proof == null && realSlot && slot.isVanillaExchange(override, menu, token.clickedSlotIndex)) {
            return false;
        }
        if (proof == null || !realSlot || proof.playerInventorySlot() != inventorySlot
                || !slot.agreesWith(proof, menu, token.clickedSlotIndex)) {
            stashGap(token, "stash endpoints disagree with the server click");
            return true;
        }
        NestedClickCustody.StashReceipt receipt = NestedClickCustody.resolveStash(slot, proof);
        if (receipt == null || !PhysicalInventoryActionCorrelator.stashReceiverIsOnlyInventoryChange(
                token.before.custody(), after.custody(), playerSlot,
                InventoryItemIdentity.of(slot.receiver()), InventoryItemIdentity.of(finalReceiver))) {
            stashGap(token, "stash source and receipt disagree");
            return true;
        }
        if (token.commandDuringAction()) {
            stashGap(token, "command during stash");
            return true;
        }
        publishStash(player, token, after, host, playerSlot, finalSource, receipt);
        return true;
    }

    private static void publishStash(ServerPlayer player, ActionToken token, CapturedActionState after,
            ContainerTarget host, boolean playerSlot, ItemStack finalSource, NestedClickCustody.StashReceipt receipt) {
        StashSettlement settlement = resolveStashTransfers(player, token, host, playerSlot, finalSource, receipt);
        if (settlement == null) {
            stashGap(token, "stash cursor custody does not match its source");
            return;
        }

        var session = token.session;
        // What goes into a box or bundle comes out of the hand, so an unsure take there stays unsure.
        InventoryItemIdentity unsureHeld = session == null ? null : unsureHeld(session);
        if (session != null) {
            session.cursorEscrow = settlement.cursor().remaining();
            session.cursorRoleEscrow = settlement.roles().remaining();
            session.lastPlayerTotals = after.custody().player();
            session.lastCursorTotals = after.custody().cursor();
            session.lastClickTarget = host;
            if (session.cursorEscrow.isPresent() && session.savesHeldContentsOnClose()) {
                session.lastCloseHeldPins = after.held();
            }
        }
        publishTransfers(player, besideACommand(false, unsureHeld, settlement.transfers()));
        if (COMMAND_PICKUP_CURSORS.containsKey(token.playerId)) {
            // The put is written alone; its missing take is counted.
            RecordingGaps.drop(token.countedKey, RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH,
                    "stash put logged without its take: command during pickup");
        }
    }

    record StashSettlement(List<InventoryTransactionEvidence> transfers,
            PhysicalInventoryActionCorrelator.StashedCursor cursor, PhysicalInventoryRoleResolver.StashRoles roles) {
    }

    static StashSettlement resolveStashTransfers(ServerPlayer player, ActionToken token, ContainerTarget host,
            boolean playerSlot, ItemStack finalSource, NestedClickCustody.StashReceipt receipt) {
        var session = token.session;
        var source = token.stashSlot.source();
        var aggregateEscrow = session == null ? Optional.<PhysicalInventoryActionCorrelator.CursorEscrow>empty()
                : session.cursorEscrow;
        var roleEscrow = token.priorRoleEscrow;
        long moved = receipt.moved().values().stream().mapToLong(Long::longValue).sum();
        var settled = PhysicalInventoryActionCorrelator.settleStashedCursor(aggregateEscrow,
                InventoryItemIdentity.of(source), source.getCount(),
                receipt.sourceWasBox() ? InventoryItemIdentity.of(finalSource) : null, moved);
        var roles = settled == null ? null
                : PhysicalInventoryRoleResolver.settleStashRoles(aggregateEscrow, roleEscrow, settled);
        if (roles == null) return null;
        // At an Autocrafter Manager the held patterns' takes belong to the Autocrafters they came from.
        boolean heldPatterns = session != null && session.patternMoves != null && settled.settled() > 0L;
        var patterns = heldPatterns
                ? session.patternMoves.stash(InventoryItemIdentity.of(source), settled.settled()).orElse(null) : null;
        if (heldPatterns && patterns == null) return null;

        ContainerTarget inventory = stashInventoryTarget(player);
        ContainerTarget receiver = stashItemTarget(token, token.stashSlot.receiver(), playerSlot ? inventory : host,
                "slot:" + token.clickedSlotIndex);
        ContainerTarget itemSource = receipt.sourceWasBox() ? stashItemTarget(token, source, inventory, "cursor")
                : inventory;
        // A command ran while these items were picked up, so where they came from is not proven: no take is written.
        boolean sourceProven = !COMMAND_PICKUP_CURSORS.containsKey(token.playerId);
        List<InventoryTransactionEvidence> action = new ArrayList<>();
        for (var part : receipt.moved().entrySet()) {
            InventoryItemIdentity item = part.getKey();
            long quantity = part.getValue();
            if (sourceProven && patterns != null) {
                patterns.moves().forEach(take -> action.add(stashEvidence(player, token, take.direction(), item,
                        take.quantity(), take.block(), InventorySlotRole.STORAGE)));
                if (patterns.unnamed()) reportUnattributableAction(session.adapter, "autocrafter-gone-or-unloaded");
            } else if (sourceProven && settled.settled() > 0L) {
                action.add(stashEvidence(player, token, TransactionDirection.WITHDRAWAL, item, settled.settled(),
                        host, roles.settledRole().orElseThrow()));
            }
            if (sourceProven && settled.settled() < quantity) {
                action.add(stashEvidence(player, token, TransactionDirection.WITHDRAWAL, item,
                        quantity - settled.settled(), itemSource, InventorySlotRole.STORAGE));
            }
            action.add(stashEvidence(player, token, TransactionDirection.DEPOSIT, item, quantity,
                    receiver, InventorySlotRole.STORAGE));
        }

        return new StashSettlement(List.copyOf(action), settled, roles);
    }

    private static ContainerTarget stashInventoryTarget(ServerPlayer player) {
        BlockPos position = player.blockPosition();
        return new ContainerTarget(player.level().dimension().location().toString(), position.getX(), position.getY(),
                position.getZ(), "Player Inventory", AccessKind.PORTABLE_MENU, BackingContextKind.PLAYER_BOUND,
                "eventtrail:player-inventory:" + player.getUUID());
    }

    private static ContainerTarget stashItemTarget(ActionToken token, ItemStack item, ContainerTarget access,
            String endpoint) {
        return new ContainerTarget(access.dimensionId(), access.x(), access.y(), access.z(),
                DisplayNameResolver.storedTitle(item.getHoverName().getString(), () -> DisplayNameResolver.gameName(item)),
                AccessKind.PORTABLE_MENU, BackingContextKind.ITEM_BOUND,
                "eventtrail:item-stash:" + token.playerId + ":" + token.proofSessionId + ":"
                        + token.actionSequence + ":" + endpoint);
    }

    private static InventoryTransactionEvidence stashEvidence(ServerPlayer player, ActionToken token,
            TransactionDirection direction, InventoryItemIdentity item, long quantity, ContainerTarget target,
            InventorySlotRole role) {
        return new InventoryTransactionEvidence(System.currentTimeMillis(), token.playerId, player.getName().getString(),
                EventTrailEventHandler.isFakePlayer(player), token.proofSessionId, token.actionSequence, direction,
                item, quantity, target, "item-stash", EvidenceKind.ACTION_SCOPED_PHYSICAL, role);
    }

    private static void stashGap(ActionToken token, String reason) {
        if (token.session != null) {
            token.session.clearUnresolvedActionEvidence();
            token.session.cursorProvenanceLost = true;
        }
        RecordingGaps.drop(token.countedKey, RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH, reason);
    }

    private static boolean samePhysicalCustody(CapturedActionState before, CapturedActionState after) {
        return before.custody().equals(after.custody()) && before.device().slots().equals(after.device().slots());
    }

    private static void discardUnattributableAction(Session session) {
        session.clearUnresolvedActionEvidence();
        session.cursorProvenanceLost = true;
    }

    private static void completeMachineThrow(
            ServerPlayer player, ActionToken token, NeoForgeItemDropAuditBridge.Boundary boundary,
            CapturedActionState after, ContainerTarget target, long adapterFailures) {
        Session session = token.session;
        var receipt = NeoForgeItemDropAuditBridge.takeStockToss(boundary, token);
        var access = token.machineThrowCell();
        InventorySlotRole role = token.clickedRole;
        if (receipt.isPresent() && access.isPresent() && !token.commandTaintedStorageTransfer()
                && !adapterFailedSince(adapterFailures)) {
            ItemStack tossed = receipt.orElseThrow().stack();
            InventoryItemIdentity item = InventoryItemIdentity.of(tossed);
            long count = tossed.getCount();
            int cell = access.orElseThrow().backingSlotIndex();
            var beforeSlots = token.before.device().slots();
            var afterSlots = after.device().slots();
            for (int i = 0; i < beforeSlots.size(); i++) {
                var beforeSlot = beforeSlots.get(i);
                if (beforeSlot.backingSlotIndex() != cell || beforeSlot.role() != role) continue;
                var afterSlot = afterSlots.get(i);
                if (beforeSlot.count() != receipt.orElseThrow().beforeCount()
                        || !beforeSlot.item().equals(Optional.of(item))
                        || afterSlot.backingSlotIndex() != cell || afterSlot.role() != role
                        || afterSlot.item().filter(next -> !item.equals(next)).isPresent()
                        || beforeSlot.count() - afterSlot.count() < count) break;

                boolean exactLoss = beforeSlot.count() - afterSlot.count() == count
                        && beforeSlots.subList(0, i).equals(afterSlots.subList(0, i))
                        && beforeSlots.subList(i + 1, beforeSlots.size()).equals(afterSlots.subList(i + 1, afterSlots.size()))
                        && token.before.custody().player().equals(after.custody().player())
                        && token.before.custody().cursor().equals(after.custody().cursor());
                var withdrawal = new PhysicalInventoryRoleResolver.RoleTransfer(
                        TransactionDirection.WITHDRAWAL, item, count, role);
                if (exactLoss) {
                    session.lastPlayerTotals = after.custody().player();
                    session.lastCursorTotals = after.custody().cursor();
                    session.lastClickTarget = target;
                } else {
                    discardUnattributableAction(session);
                    reportUnattributableAction(session.adapter, "extra custody change during a machine cell toss");
                }
                logActionTransfer(player, session, token.actionSequence, withdrawal, target);
                return;
            }
        }
        if (receipt.isPresent() || !samePhysicalCustody(token.before, after)) {
            discardUnattributableAction(session);
            reportUnattributableAction(session.adapter, "unmatched machine cell toss");
        }
    }

    /**
     * GF-NESTED: the open action-scoped physical action of this player's session on exactly this menu, if one is open
     * (between {@link #beforeMenuAction} returning its token and the end of that token). The item-click override proof
     * is bound to it, so a proof can never be used by another action, player or menu.
     */
    static Optional<ItemClickOverrideProof.ActionKey> openPhysicalAction(
            ServerPlayer player, AbstractContainerMenu menu) {
        if (player == null || menu == null || player.getUUID() == null) return Optional.empty();
        ActionToken inventory = ACTIVE_INVENTORY_STASH.get();
        if (inventory != null && inventory.player == player && inventory.actionMenu == menu) {
            return Optional.of(new ItemClickOverrideProof.ActionKey(inventory.proofSessionId, inventory.actionSequence));
        }
        Session session = SESSIONS.get(player.getUUID());
        if (session == null
                || session.menu != menu
                || !session.actionInProgress
                || session.strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
            return Optional.empty();
        }
        return Optional.of(new ItemClickOverrideProof.ActionKey(session.sessionId, session.actionSequence));
    }

    /**
     * Clears unresolved evidence when the wrapped Minecraft action itself fails. GF-WARNINGS r3 (MINOR-3, lead ruling
     * 1): the action records nothing, so it is counted as {@link RecordingGaps.Gap#MENU_ACTION_FAILED} under the
     * session adapter's key (or the unkeyed WARN), unless an adapter failure or a recording gap was already counted on
     * this thread since the token was made (then that count is the record of this action).
     */
    public static void menuActionFailed(ActionToken token) {
        // GF-NESTED (review-01 n-4): before every exit below, the thrown click's item-click override recording (if
        // any) is dropped, so the thread keeps no player or menu reference. It never throws.
        ItemClickOverrideProof.clearThread();
        if (token == null) return;
        // R2-menu: the outermost catch; this runs while the mod's own failure is on its way out and must not
        // replace it.
        try {
            Session session = token.session;
            token.endCannonBoatThrow(false);
            boolean alreadyCounted = alreadyCounted(token);
            if (session == null && !token.authoritative()) {
                if (ACTIVE_INVENTORY_STASH.get() == token) ACTIVE_INVENTORY_STASH.remove();
                if (!alreadyCounted && token.stashSlot != null) {
                    RecordingGaps.drop(null, RecordingGaps.Gap.MENU_ACTION_FAILED, null);
                }
                return;
            }
            token.abortAuthoritative();
            if (ACTIVE_AUTHORITATIVE_ACTION.get() == token) {
                ACTIVE_AUTHORITATIVE_ACTION.remove();
            }
            session.clearActionState();
            SESSIONS.remove(token.playerId, session);
            // r4 (review-02 NIT-2): a session the tracker itself ended inside this action already has its WARN for it.
            if (!alreadyCounted && !session.invalidatedWithWarning) {
                RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.MENU_ACTION_FAILED, null);
            }
        } catch (Throwable failure) {
            entryFailed("failed menu action", token.player, failure);
        }
    }

    /**
     * GF-MENUBUTTON: a menu button's moves between the player and the open container are indirect,
     * like a shift-click with no clicked slot. The lectern take watch owns every lectern screen.
     */
    public static ActionToken beforeMenuButton(Player player, AbstractContainerMenu menu) {
        try {
            if (!(player instanceof ServerPlayer serverPlayer) || menu == null) return null;
            if (serverPlayer.containerMenu != menu) return null;
            if (serverPlayer.server == null || !serverPlayer.server.isSameThread() || serverPlayer.isSpectator()) {
                return null;
            }
            if (menu instanceof LecternMenu) return null;
            Session session = SESSIONS.get(serverPlayer.getUUID());
            if (session == null || session.menu != menu
                    || session.strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
                return null;
            }
            return captureMenuAction(serverPlayer, menu, AbstractContainerMenu.SLOT_CLICKED_OUTSIDE, -1, ClickType.QUICK_MOVE);
        } catch (Throwable failure) {
            entryFailed("menu button capture", player instanceof ServerPlayer sp ? sp : null, failure);
            return null;
        }
    }

    public static void afterMenuButton(Player player, AbstractContainerMenu menu, ActionToken token) {
        if (token == null) return;
        afterSuccessfulMenuAction(player instanceof ServerPlayer sp ? sp : null, menu, token);
    }

    /** The adapters whose own buttons may use the bracket below. Each new caller is added here by name. */
    private static final Set<AdapterKey> SCREEN_TRANSFER_CALLERS = Set.of(AdapterKey.QUARK);

    /**
     * Before a mod's button moves items between the player and the open screen without a click: the bracket of a menu
     * button, so what left and what arrived, and at which block or entity, is what a click in that screen gets. Null
     * when the caller isn't named, or the screen isn't one the tracker records click by click.
     */
    public static ActionToken beforeScreenTransfer(AdapterKey caller, Player player, AbstractContainerMenu menu) {
        if (caller == null || !SCREEN_TRANSFER_CALLERS.contains(caller)) return null;
        Session session = player == null ? null : SESSIONS.get(player.getUUID());
        ActionToken token = beforeMenuButton(player, menu);
        if (token == null) keepScreenTracked(player, session);
        return token;
    }

    /** Ends {@link #beforeScreenTransfer}. A command inside the move leaves one gap and no row. */
    public static void afterScreenTransfer(Player player, AbstractContainerMenu menu, ActionToken token) {
        if (token == null) return;
        try {
            Session session = token.session;
            if (session != null && token.commandDuringAction()) {
                session.actionInProgress = false;
                session.clearUnresolvedActionEvidence();
                session.cursorProvenanceLost = true;
                reportUnattributableAction(session.adapter, "a command ran during a button's item move");
                return;
            }
        } catch (Throwable failure) {
            entryFailed("screen transfer", token.player, failure);
            screenTransferFailed(token);
            return;
        }
        afterMenuButton(player, menu, token);
        keepScreenTracked(token.player, token.session);
    }

    /** Ends {@link #beforeScreenTransfer} when the move threw: one gap and no row, and the screen stays tracked. */
    public static void screenTransferFailed(ActionToken token) {
        menuActionFailed(token);
        if (token != null) keepScreenTracked(token.player, token.session);
    }

    /**
     * An error in a button's item move, or in the readings around it, ended the screen's session. If that same screen
     * is still open its session goes on with nothing of the failed move in it: the next click reads and proves
     * everything again, and items already on the cursor stay untraced until it is empty. Never throws.
     */
    private static void keepScreenTracked(Player player, Session session) {
        try {
            if (session == null || !(player instanceof ServerPlayer actor) || SESSIONS.containsKey(actor.getUUID())
                    || actor.containerMenu != session.menu || actor.hasDisconnected() || !preparePlayerTracking(actor)
                    || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) return;
            session.clearActionState();
            session.cursorProvenanceLost = true;
            session.invalidatedWithWarning = false;
            SESSIONS.put(actor.getUUID(), session);
        } catch (Throwable failure) {
            entryFailed("screen transfer", null, failure);
        }
    }

    /**
     * GF-WARNINGS r3: on the thread that made {@code token}, an adapter failure, skip or refusal, or a recording gap
     * was counted since then under the session adapter's own key (r4, review-02 MINOR-A: a count for another key
     * does not count this action), or that session adapter's guard counted a failure. On any other thread the marks
     * say nothing, so the answer is false (count it).
     */
    static boolean alreadyCounted(ActionToken token) {
        return token.madeOn == Thread.currentThread()
                && (AdapterFailSafe.countedOnThisThread(token.countedKey) != token.countedMark
                || GuardedMenuAdapter.failuresOnThisThread() != token.guardFailureMark);
    }

    /**
     * Discards the calling thread's open exact action, if one is open, so its
     * bracket commits no transfer (a guarded hook skipped part of it; lead
     * decision L15 G1). The action stays open, so {@link #afterSuccessfulMenuAction}
     * or {@link #menuActionFailed} still closes it. Touches only the calling
     * thread's state; with no open action it does nothing.
     */
    public static void abortCurrentAuthoritativeAction() {
        ActionToken active = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (active != null) active.abortAuthoritative();
    }

    /** Counts each item of a Tackle Box once; see {@link TackleBoxScreen#settle}. */
    private static CapturedActionState settleTackleBox(
            AbstractContainerMenu menu, ActionToken token, CapturedActionState after) {
        if (after == null || !TackleBoxScreen.isMenu(menu)) return after;
        var box = TackleBoxScreen.settle(
                token.before.device(), after.device(), token.before.custody(), after.custody());
        token.before = token.before.withDevice(box.before());
        return after.withDevice(box.after());
    }

    private static CapturedActionState capturePhysicalAction(
            ServerPlayer player, Session session) {
        if (session.physicalLocation != null && currentPhysicalTarget(player, session).isEmpty()) return null;
        if (session.deviceView == null && session.physicalBacking == null) return null;
        // R2-menu (review-01 MINOR-1): a guarded reader that failed has already counted and reported its own failure;
        // the integrity reason below is reported only when no adapter failure was counted during this capture.
        long readerFailures = GuardedMenuAdapter.failuresOnThisThread();
        BoundedMenuInventoryView.Capture device = session.physicalBacking == null
                ? session.deviceView.capture()
                : session.physicalBacking.capture().orElse(null);
        if (device == null) {
            if (session.physicalBacking != null && session.physicalBacking.readFailureObserved()
                    && !adapterFailedSince(readerFailures)) {
                adapterInvalid(session.adapter, SITE_ACTION_CAPTURE, "backing-read-failed");
            }
            return null;
        }
        if (!device.valid()) {
            if (!adapterFailedSince(readerFailures)) {
                adapterInvalid(session.adapter, SITE_ACTION_CAPTURE, "device-capture-invalid");
            }
            return null;
        }
        Snapshot playerInventory = snapshotActorInventory(player, session);
        Snapshot cursor = snapshotCursor(session.menu);
        if (!playerInventory.complete || !cursor.complete) return null;
        List<HeldBackingStacks.Pin> held = pinHeldBacking(player, session);
        if (session.physicalLocation != null && currentPhysicalTarget(player, session).isEmpty()) return null;
        return new CapturedActionState(
                new PhysicalInventoryActionCorrelator.Snapshot(
                        device.totals(), playerInventory.totals, cursor.totals),
                device,
                held);
    }

    /**
     * FU-139: the pins of this session's held backing stacks (see {@link HeldBackingStacks}) in the actor's own
     * inventory at this capture. Empty for every session without an item-bound physical backing that names a held
     * stack, and when the inventory cannot be read for it, so that action is compared whole, as before.
     */
    private static List<HeldBackingStacks.Pin> pinHeldBacking(ServerPlayer player, Session session) {
        MenuPhysicalBacking backing = session.physicalBacking;
        if (backing == null) return List.of();
        List<ItemStack> held = HeldBackingStacks.of(backing.backingContextKind(), backing.ownershipMembers());
        if (held.isEmpty()) return List.of();
        try {
            return HeldBackingStacks.pin(
                    player.getInventory().getContainerSize(), player.getInventory()::getItem, held);
        } catch (RuntimeException | LinkageError ignored) {
            return List.of();
        }
    }

    private static BoundedMenuInventoryView resolveContainerView(
            AbstractContainerMenu menu,
            ServerPlayer player,
            MenuTransactionAdapter adapter,
            Container backingContainer,
            String targetIdentity) {
        if (menu == null || player == null || adapter == null || backingContainer == null) return null;
        if (!isMenuSlotCountWithinObservationBound(menu.slots.size())) return null;
        MenuAdapterContext context = new MenuAdapterContext(menu, player, true);
        List<BoundedMenuInventoryView.SlotBinding> bindings = new ArrayList<>();
        // R2-menu: a guarded adapter answers a failed call with its "nothing" value; any failure here means no view.
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        try {
            for (int menuSlotIndex = 0; menuSlotIndex < menu.slots.size(); menuSlotIndex++) {
                Slot slot = menu.slots.get(menuSlotIndex);
                if (slot.container != backingContainer) continue;
                InventorySlotRole role = adapter.classifySlot(context, menuSlotIndex, slot);
                if (adapterFailedSince(adapterFailures)) return null;
                if (!role.isRealDeviceCustody()) {
                    adapterInvalid(adapter, SITE_SLOT_VIEW, "slot-role-not-custody");
                    return null;
                }
                bindings.add(new BoundedMenuInventoryView.SlotBinding(
                        slot,
                        role,
                        targetIdentity,
                        adapter.resolveSlotAccess(context, menuSlotIndex, slot)));
                if (adapterFailedSince(adapterFailures)) return null;
            }
        } catch (RuntimeException | LinkageError failure) {
            if (!adapterFailed(adapter, SITE_SLOT_VIEW, failure)) {
                LOGGER.error("EventTrail container adapter {} failed while resolving physical slots ({})",
                        EventTrailDiagnostics.sanitizeLogValue(adapter.adapterId(), 96),
                        EventTrailDiagnostics.safeFailureSummary(failure));
            }
            return null;
        }
        BoundedMenuInventoryView.Resolution resolution = BoundedMenuInventoryView.resolve(bindings);
        if (!resolution.valid()) adapterInvalid(adapter, SITE_SLOT_VIEW, "slot-view-invalid");
        return resolution.view().orElse(null);
    }

    /**
     * R2-menu: an exception from adapter work reached the tracker (an adapter that is not wrapped in
     * {@link GuardedMenuAdapter}, or EventTrail code around adapter work). Sorted by the fail-safe: a missing member
     * switches that adapter's key OFF until restart; any other failure skips just this open or action with a
     * de-duplicated warning, and the adapter stays on (it is no longer switched off for every failure). Returns
     * whether the adapter has a key; an adapter without one (EventTrail's own vanilla adapters) is not reported.
     */
    private static boolean adapterFailed(MenuTransactionAdapter adapter, String site, Throwable failure) {
        AdapterKey key = adapterKey(adapter);
        if (key == null) return false;
        GuardedMenuAdapter.countFailureOnThisThread();
        if (isAe2MachineAdapter(adapter.adapterId())) {
            AdapterFailSafe.invalid(key, site, "AE2 machine adapter failure: " + failure.getClass().getSimpleName());
        } else {
            AdapterFailSafe.report(key, site, failure);
        }
        return true;
    }

    /**
     * R2-menu (design 2.5): an integrity failure that is not an exception. That open or action records nothing, one
     * de-duplicated warning, and the adapter stays on. Returns whether the adapter has a key.
     */
    private static boolean adapterInvalid(MenuTransactionAdapter adapter, String site, String reason) {
        AdapterKey key = adapterKey(adapter);
        if (key == null) return false;
        GuardedMenuAdapter.countFailureOnThisThread();
        AdapterFailSafe.invalid(key, site, reason);
        return true;
    }

    /** Counts one refused action at the caller's existing attribution boundary. */
    public static void reportUnattributableAction(MenuTransactionAdapter adapter, String detail) {
        RecordingGaps.drop(adapterKey(adapter), RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, detail);
    }

    private static AdapterKey adapterKey(MenuTransactionAdapter adapter) {
        if (adapter == null) return null;
        AdapterKey key = GuardedMenuAdapter.keyOf(adapter);
        if (key != null) return key;
        try {
            String id = adapter.adapterId();
            return isAe2MachineAdapter(id) ? AdapterKey.AE2 : OptionalMenuAdapterLoader.keyForAdapter(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Catch-all: the family key of an adapter id the registry named, or null when no specification names it. */
    private static AdapterKey adapterKeyForId(String adapterId) {
        if (isAe2MachineAdapter(adapterId)) return AdapterKey.AE2;
        return adapterKeyForId(adapterId, OptionalMenuAdapterLoader::keyForAdapter);
    }

    private static boolean isAe2MachineAdapter(String adapterId) {
        return Ae2MachineMenuAdapter.ID.equals(adapterId);
    }

    /**
     * As {@link #adapterKeyForId(String)} with the lookup given (test seam). Advisor NIT N-1 (catch-all r3): short of a
     * {@link VirtualMachineError}, which propagates unchanged like the other catch-all methods, a failed lookup is null.
     */
    static AdapterKey adapterKeyForId(String adapterId, Function<String, AdapterKey> lookup) {
        try {
            return lookup.apply(adapterId.trim());
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** R2-menu: an adapter failure was counted on this thread since {@code mark} was read. */
    private static boolean adapterFailedSince(long mark) {
        return GuardedMenuAdapter.failuresOnThisThread() != mark;
    }

    /**
     * R2-menu skip-not-invalidate (design 2.4): when an exact adapter failed during this action (counted on this
     * thread by the guard or by an integrity check; the guard turns an adapter exception into a "nothing" answer, so
     * it reaches every session end of the three action methods, not only their catch blocks), only the action is
     * skipped. It records nothing; the cursor escrow and the other unresolved evidence are cleared so no later action
     * inherits them; the session stays, and the next action proves everything again. Any other cause (an incomplete
     * snapshot, a target that moved, no failure at all) still ends the session.
     *
     * <p>Items picked up from the device may still be on the cursor after the skip (held before it, or moved by the
     * skipped click), and the cleared escrow no longer says so. The session is therefore marked: until a click starts
     * with an empty cursor, a click that starts with items on the cursor records nothing (review-01 MAJOR-1).</p>
     */
    private static void endActionOrSession(
            ServerPlayer player, Session session, long adapterFailures, String phase) {
        if (adapterFailedSince(adapterFailures)) {
            clearActiveAuthoritativeForSession(session);
            session.clearActionState();
            session.cursorProvenanceLost = true;
            return;
        }
        invalidateSession(player, session, phase);
    }

    /**
     * R2-menu (review-01 MAJOR-1): one click dropped because the cursor's provenance was lost. Counted like the other
     * skipped actions of this adapter (fail-safe ledger, de-duplicated warning). A session whose adapter has no key
     * (EventTrail's own vanilla adapters) has no ledger entry; it gets a rate-limited WARN with the count suppressed
     * since the last one.
     */
    private static void cursorProvenanceDrop(Session session) {
        if (adapterInvalid(session.adapter, SITE_ACTION_CAPTURE, CURSOR_PROVENANCE_LOST_REASON)) return;
        CURSOR_PROVENANCE_LOST.acquire().ifPresent(emission -> LOGGER.warn(
                "EventTrail did not record a container action: an earlier action in the same container was not "
                        + "recorded, so the items on the cursor could not be traced to where they came from; nothing "
                        + "is recorded until the cursor is empty; suppressed {} such action(s) since the last warning",
                emission.suppressedSinceLastEmission()));
    }

    /**
     * r5g (MAJOR-A): a click that starts with items on a marked cursor records nothing. It is counted as the
     * recording gap CURSOR_PROVENANCE_LOST: under the session adapter's key (its one fail-safe skip, with the
     * same site and reason as before, and one counted guard failure, as adapterInvalid counted them) or,
     * without a key, with the recording gaps' own rate-limited warning. A close inside a click keeps
     * {@link #cursorProvenanceDrop}.
     */
    private static void markedCursorDrop(Session session) {
        AdapterKey key = adapterKey(session.adapter);
        if (key != null) GuardedMenuAdapter.countFailureOnThisThread();
        RecordingGaps.drop(key, RecordingGaps.Gap.CURSOR_PROVENANCE_LOST, null);
    }

    /**
     * GF-WARNINGS (GF-QUICKMOVE carry): a close that could not prove where the device's items held on the cursor went.
     * It records nothing, as before; the drop is counted under the session adapter's key (never OFF) or, without a
     * key, under the vanilla limiter, with {@code detail} naming the failed check. F-1 (Advisor NIT-2): the same gap
     * counts a held take dropped before any close: a resync that could not keep it (details resync-in-click,
     * escrow-incomplete, escrow-mismatch, cursor-unreadable, not-on-cursor, keep-failed) and a click on a filter cell
     * that changed the player's items without proof (ghost-filter-click). The gap's text names all three causes; its
     * site and code stay as pinned.
     */
    private static void closeCursorUntraced(Session session, String detail) {
        RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.CLOSE_CURSOR_UNTRACED, detail);
    }

    /**
     * GF-WARNINGS r2 (SCM-ENDER review, "outside the lane"): the session adapter's action guard was not current at the
     * start or end of one click (the storage behind the open menu changed, the adapter is disabled at run time, or
     * the guard threw, which {@link #actionGuardCurrent} has already reported). The click records nothing, as before,
     * and is now counted under ACTION_CONTEXT_CHANGED instead of being dropped silently.
     */
    private static void actionGuardRefused(Session session) {
        String detail = ACTION_GUARD_DETAIL;
        try {
            if (session.adapter == null
                    || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
                detail = RecordingGaps.ADAPTER_DISABLED;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The detail stays "action-guard"; a warning never reaches the action it describes.
        }
        RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_CONTEXT_CHANGED, detail);
    }

    /**
     * R2-menu (lead r3, Q2 site 2): opens an action-scoped physical session. Items already on the cursor when the
     * session opens (or a cursor that cannot be read) have no proven source, so the session starts marked: its first
     * click that starts with items on the cursor records nothing (a counted drop), and a click that starts with an
     * empty cursor clears the mark as usual.
     */
    private static void openPhysicalSession(UUID id, Session session) {
        Snapshot cursor = snapshotCursor(session.menu);
        if (!cursor.complete || !cursor.totals.isEmpty()) session.cursorProvenanceLost = true;
        SESSIONS.put(id, session);
    }

    /**
     * R2-menu: the outermost catch of a tracker entry point. Nothing is rethrown into Minecraft, NeoForge or a mod.
     * The tracked player's session ends, so nothing is attributed until the next open, and one rate-limited WARN is
     * written (stack trace at DEBUG). An untracked (synthetic) actor's state is never touched (fix-3).
     *
     * <p>review-01 MINOR-6: when a live session is discarded here and its adapter has a fail-safe key, the drop is
     * also counted in that key's skipped attempts (an integrity skip, so it never switches the adapter off). An open
     * or close that failed after the entry point had already removed the session is warned only.</p>
     */
    private static void entryFailed(String entry, ServerPlayer player, Throwable failure) {
        try {
            if (player != null && preparePlayerTracking(player)) {
                Session dropped = SESSIONS.get(player.getUUID());
                discardSessionState(player.getUUID());
                if (dropped != null) {
                    AdapterKey key = adapterKey(dropped.adapter);
                    if (key != null) AdapterFailSafe.invalid(key, SITE_ENTRY_POINT, "entry-failed");
                }
            }
        } catch (Throwable ignored) {
            // The warning below is still written.
        }
        try {
            ENTRY_FAILED.acquire().ifPresent(emission -> LOGGER.warn(
                    "EventTrail container tracking failed in {} ({}); that player's container session was ended and "
                            + "nothing was attributed; suppressed {} such failure(s) since the last warning",
                    entry, EventTrailDiagnostics.safeFailureSummary(failure),
                    emission.suppressedSinceLastEmission()));
            LOGGER.debug("Container tracking entry point {} failed", entry, failure);
        } catch (Throwable ignored) {
            // Never rethrown.
        }
    }

    private static ServerPlayer eventPlayer(PlayerEvent event) {
        try {
            return event != null && event.getEntity() instanceof ServerPlayer player ? player : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The player's inventory as this session compares it. AE2 shows a carried network tool's cells beside an Interface:
     * a card moved there rewrites the tool's own CONTAINER component, so the tool is counted without that component and
     * each stack it holds as the player's own. Every other item stays component-exact.
     */
    private static Snapshot snapshotActorInventory(ServerPlayer player, Session session) {
        if (!session.isAe2Machine()) return snapshotPlayerInventory(player);
        try {
            int shown = session.adapter.shownPlayerContainerSlot(new MenuAdapterContext(session.menu, player, false));
            if (shown < 0) return snapshotPlayerInventory(player);
            List<ItemStack> stacks = new ArrayList<>();
            for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
                ItemStack stack = player.getInventory().getItem(slot);
                var held = slot == shown && stack.getCount() == 1 ? stack.get(DataComponents.CONTAINER) : null;
                if (held != null) {
                    held.nonEmptyItemsCopy().forEach(stacks::add);
                    stack = stack.copy();
                    stack.remove(DataComponents.CONTAINER);
                }
                stacks.add(stack);
            }
            return snapshotItems(stacks.size(), stacks::get, null);
        } catch (RuntimeException | LinkageError ignored) {
            return Snapshot.invalid();
        }
    }

    private static Snapshot snapshotPlayerInventory(ServerPlayer player) {
        try {
            return snapshotItems(
                    player.getInventory().getContainerSize(),
                    player.getInventory()::getItem,
                    null);
        } catch (RuntimeException | LinkageError ignored) {
            return Snapshot.invalid();
        }
    }

    private static Snapshot snapshotCursor(AbstractContainerMenu menu) {
        if (menu == null) return Snapshot.invalid();
        try {
            return snapshotItems(0, ignored -> ItemStack.EMPTY, menu::getCarried);
        } catch (RuntimeException | LinkageError ignored) {
            return Snapshot.invalid();
        }
    }

    private static Optional<PhysicalInventoryActionCorrelator.Snapshot> beforeStackTransition(
            PhysicalInventoryActionCorrelator.Snapshot before,
            MenuTransactionAdapter.StackTransition transition,
            Optional<PhysicalInventoryActionCorrelator.CursorEscrow> escrow) {
        var previous = transition.previous();
        var received = transition.received();
        if (previous.equals(received) || !previous.registryId().equals(received.registryId())) {
            return Optional.empty();
        }
        var source = switch (transition.source()) {
            case DEVICE -> before.device();
            case PLAYER -> before.player();
            case CURSOR -> before.cursor();
        };
        long count = source.getOrDefault(previous, 0L);
        if (count <= 0L || (transition.source() == MenuTransactionAdapter.PreviousCustody.CURSOR
                && escrow.isPresent())) return Optional.empty();
        var updated = new HashMap<>(source);
        if (count == 1L) updated.remove(previous);
        else updated.put(previous, count - 1L);
        updated.merge(received, 1L, Math::addExact);
        return Optional.of(new PhysicalInventoryActionCorrelator.Snapshot(
                transition.source() == MenuTransactionAdapter.PreviousCustody.DEVICE ? updated : before.device(),
                transition.source() == MenuTransactionAdapter.PreviousCustody.PLAYER ? updated : before.player(),
                transition.source() == MenuTransactionAdapter.PreviousCustody.CURSOR ? updated : before.cursor()));
    }

    private static PhysicalInventoryRoleResolver.RoleSnapshot roleSnapshot(
            BoundedMenuInventoryView.Capture capture) {
        return roleSnapshot(capture, null);
    }

    private static PhysicalInventoryRoleResolver.RoleSnapshot roleSnapshot(
            BoundedMenuInventoryView.Capture capture, MenuTransactionAdapter.StackTransition transition) {
        Map<InventorySlotRole, Map<InventoryItemIdentity, Long>> totals =
                new java.util.EnumMap<>(InventorySlotRole.class);
        for (BoundedMenuInventoryView.CapturedSlot slot : capture.slots()) {
            if (slot.item().isEmpty()) continue;
            Map<InventoryItemIdentity, Long> roleTotals = totals.computeIfAbsent(
                    slot.role(), ignored -> new HashMap<>());
            roleTotals.merge(slot.item().orElseThrow(), (long) slot.count(), Math::addExact);
        }
        if (transition != null) {
            var storage = totals.get(InventorySlotRole.STORAGE);
            storage.compute(transition.previous(), (item, count) -> count == 1L ? null : count - 1L);
            storage.merge(transition.received(), 1L, Math::addExact);
        }
        return new PhysicalInventoryRoleResolver.RoleSnapshot(totals);
    }

    private static InventorySlotRole classifyClickedRole(
            ServerPlayer player, Session session, int clickedSlotIndex) {
        try {
            MenuAdapterContext context = new MenuAdapterContext(
                    session.menu, player, session.physicalContainer != null);
            List<MenuObservedSlot> observedSlots = observedHandlerSlots(
                    session.menu, session.adapter, context);
            if (observedSlots == null) return InventorySlotRole.UNKNOWN;
            MenuObservedSlot clickedSlot = observedSlots.stream()
                    .filter(observed -> observed.menuSlotIndex() == clickedSlotIndex)
                    .findFirst()
                    .orElse(null);
            if (clickedSlot == null) return InventorySlotRole.UNKNOWN;
            return physicalSlotRole(session, context, clickedSlot);
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_ROLE, failure);
            return InventorySlotRole.UNKNOWN;
        }
    }

    private static InventorySlotRole physicalSlotRole(
            Session session, MenuAdapterContext context, MenuObservedSlot observed) {
        InventorySlotRole ownedRole = session.ownedSlotRole(observed.menuSlotIndex());
        return ownedRole != null ? ownedRole
                : session.adapter.classifySlot(context, observed.menuSlotIndex(), observed.slot());
    }

    /**
     * Builds one bounded, duplicate-free observation list. Exact adapters may
     * add proven virtual slots, but an index collision fails this action closed
     * (R2-menu: an integrity failure, reported to the fail-safe; the adapter stays
     * on) rather than letting two different backing cells share one player action.
     */
    static List<MenuObservedSlot> observedHandlerSlots(
            AbstractContainerMenu menu,
            MenuTransactionAdapter adapter,
            MenuAdapterContext context) {
        if (menu == null || adapter == null || context == null
                || !isMenuSlotCountWithinObservationBound(menu.slots.size())) {
            return null;
        }
        List<MenuObservedSlot> observed = new ArrayList<>();
        Set<Integer> indices = new HashSet<>();
        Set<Slot> slotIdentities = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        for (int index = 0; index < menu.slots.size(); index++) {
            Slot slot = menu.slots.get(index);
            if (slot == null || !slotIdentities.add(slot)) {
                adapterInvalid(adapter, SITE_OBSERVED_SLOTS, "duplicate-slot-identity");
                return null;
            }
            observed.add(new MenuObservedSlot(index, slot));
            indices.add(index);
        }
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        List<MenuObservedSlot> additionalSlots = adapter.additionalObservedSlots(context);
        // The guard already reported its own failure (it answers null then); no second report for it.
        if (adapterFailedSince(adapterFailures)) return null;
        if (additionalSlots == null
                || additionalSlots.size() > MAX_MENU_DESCRIPTORS - observed.size()
                || (!additionalSlots.isEmpty() && !adapter.exact())) {
            adapterInvalid(adapter, SITE_OBSERVED_SLOTS, "additional-slots-invalid");
            return null;
        }
        for (MenuObservedSlot additional : additionalSlots) {
            if (additional == null
                    || additional.menuSlotIndex() >= MAX_MENU_DESCRIPTORS
                    || additional.slot().index != additional.menuSlotIndex()
                    || !indices.add(additional.menuSlotIndex())
                    || !slotIdentities.add(additional.slot())) {
                adapterInvalid(adapter, SITE_OBSERVED_SLOTS, "additional-slot-invalid");
                return null;
            }
            observed.add(additional);
        }
        if (!isMenuSlotCountWithinObservationBound(observed.size())) {
            adapterInvalid(adapter, SITE_OBSERVED_SLOTS, "observed-slots-over-bound");
            return null;
        }
        return List.copyOf(observed);
    }

    /**
     * FU-301 (Owner D5, 2:17 PM 11-29): this rejected click was a creative player's middle-click clone and nothing
     * else. Vanilla's clone ({@link ClickType#CLONE} by a player with infinite materials, on a slot, with an empty
     * cursor) puts a full-size copy of the slot's stack on the cursor and changes nothing else. Every part is checked:
     * the click type; a live creative player (not a spectator, not a fake player); no cursor escrow held; the cursor
     * empty before the click; the device and the player's inventory exactly the same before and after (whole
     * captures, components included); after the click, the cursor holds one identity that was already in the device
     * or the player's inventory; and the correlator refused the click only because the items were not conserved (the
     * caller also requires no item-click override and no adapter failure during the click). Any
     * other rejection, by any player, keeps every existing refusal and mark.
     */
    private static boolean isCreativeClone(
            ServerPlayer player,
            Session session,
            ActionToken token,
            CapturedActionState after,
            PhysicalInventoryActionCorrelator.Result result) {
        return token.clickType == ClickType.CLONE
                && token.clickedSlotIndex >= 0
                && player.hasInfiniteMaterials()
                && !player.isSpectator()
                && !EventTrailEventHandler.isFakePlayer(player)
                && session.cursorEscrow.isEmpty()
                && session.cursorRoleEscrow.isEmpty()
                && result.failureReason() == PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION
                && cloneOnlyChange(withDevice(token.before.custody(), token.filterCells),
                        withDevice(after.custody(), filterCells(session)));
    }

    /**
     * What the filter cells of an owned screen hold, or null when one can't be read. They normally show a copy that
     * nobody lost, so they are no part of the device's own totals.
     */
    private static Map<InventoryItemIdentity, Long> filterCells(Session session) {
        if (session.physicalBacking == null
                || session.adapter != STANDARD_PHYSICAL && !session.isAdapterEntityMenu()) return Map.of();
        try {
            Map<InventoryItemIdentity, Long> held = new HashMap<>();
            for (var declared : session.physicalBacking.slots()) {
                if (declared.role() != InventorySlotRole.GHOST_FILTER) continue;
                ItemStack stack = declared.slot().getItem();
                if (!stack.isEmpty()) {
                    held.merge(InventoryItemIdentity.of(stack), (long) stack.getCount(), Math::addExact);
                }
            }
            return held;
        } catch (IllegalArgumentException | ArithmeticException unidentified) {
            return null;
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_ACTION_ROLE, failure);
            return null;
        }
    }

    /**
     * The filter cells before and after a click, for the items that the player and the device alone did not account
     * for. A filter cell can take the item itself: Actually Additions keeps a real Item Filter there. The caller then
     * counts these cells as the device's storage, and the click is accepted only when they gained or lost exactly what
     * the player lost or gained. A copy leaves the player's items alone, so its item is never in these maps.
     */
    private record FilterCellMove(Map<InventoryItemIdentity, Long> before, Map<InventoryItemIdentity, Long> after) {
        private static Optional<FilterCellMove> of(
                Map<InventoryItemIdentity, Long> cellsBefore, Map<InventoryItemIdentity, Long> cellsAfter,
                PhysicalInventoryActionCorrelator.Snapshot before, PhysicalInventoryActionCorrelator.Snapshot after) {
            if (cellsBefore == null || cellsAfter == null || cellsBefore.equals(cellsAfter)) return Optional.empty();
            Map<InventoryItemIdentity, Long> from = new HashMap<>(cellsBefore);
            Map<InventoryItemIdentity, Long> to = new HashMap<>(cellsAfter);
            from.keySet().removeIf(item -> total(before, item) == total(after, item));
            to.keySet().removeIf(item -> total(before, item) == total(after, item));
            return from.equals(to) ? Optional.empty() : Optional.of(new FilterCellMove(from, to));
        }

        private static long total(PhysicalInventoryActionCorrelator.Snapshot custody, InventoryItemIdentity item) {
            return Math.addExact(custody.device().getOrDefault(item, 0L),
                    Math.addExact(custody.player().getOrDefault(item, 0L), custody.cursor().getOrDefault(item, 0L)));
        }

        /** Whether the filter cells alone account for this transfer. */
        private boolean covers(PhysicalInventoryRoleResolver.RoleTransfer transfer) {
            long gained = after.getOrDefault(transfer.item(), 0L) - before.getOrDefault(transfer.item(), 0L);
            return transfer.role() == InventorySlotRole.STORAGE
                    && (transfer.direction() == TransactionDirection.DEPOSIT ? gained : -gained) >= transfer.quantity();
        }
    }

    private static PhysicalInventoryActionCorrelator.Snapshot withDevice(
            PhysicalInventoryActionCorrelator.Snapshot custody, Map<InventoryItemIdentity, Long> cells) {
        if (cells == null || cells.isEmpty()) return custody;
        Map<InventoryItemIdentity, Long> device = new HashMap<>(custody.device());
        cells.forEach((item, count) -> device.merge(item, count, Math::addExact));
        return new PhysicalInventoryActionCorrelator.Snapshot(device, custody.player(), custody.cursor());
    }

    private static PhysicalInventoryRoleResolver.RoleSnapshot withStorage(
            PhysicalInventoryRoleResolver.RoleSnapshot roles, Map<InventoryItemIdentity, Long> cells) {
        Map<InventorySlotRole, Map<InventoryItemIdentity, Long>> totals = new HashMap<>(roles.totals());
        Map<InventoryItemIdentity, Long> storage =
                new HashMap<>(totals.getOrDefault(InventorySlotRole.STORAGE, Map.of()));
        cells.forEach((item, count) -> storage.merge(item, count, Math::addExact));
        totals.put(InventorySlotRole.STORAGE, storage);
        return new PhysicalInventoryRoleResolver.RoleSnapshot(totals);
    }

    private static boolean securityCraftCommandOverlap(ActionToken action) {
        return action.session.physicalBacking != null
                && SecurityCraftOwnedScreens.isNativeRoute(action.session.menu)
                && (CommandEntryCount.count() != action.commandEntriesMark || CommandPresence.inCommand());
    }

    private static void refuseOutsideClickPath(ServerPlayer player, ActionToken action) {
        Session session = action.session;
        session.clearUnresolvedActionEvidence();
        session.cursorProvenanceLost = true;
        if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId())) {
            SESSIONS.remove(action.playerId, session);
        }
        LOGGER.debug("Container action for {} changed a role outside the proven click path",
                EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64));
        RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_OUTSIDE_CLICK_PATH, null);
    }

    private static boolean refusePoweredSawCommand(ActionToken token) {
        Session session = token.session;
        if (session == null || !session.poweredFramingSaw || (!token.poweredSawCommandAtEntry
                && CommandEntryCount.count() == token.commandEntriesMark && !CommandPresence.inCommand())) {
            return false;
        }
        session.clearUnresolvedActionEvidence();
        session.cursorProvenanceLost = true;
        reportUnattributableAction(session.adapter, "command-during-powered-saw-action");
        return true;
    }

    /** The items that the player's shift-click on a result crafted into the block's own cells, or empty. */
    private static OptionalLong craftKeptInTheTable(
            ServerPlayer player, Session session, ActionToken token, CapturedActionState after,
            ContainerTarget currentTarget, long adapterFailures) {
        MenuResultProbe evidence = token.resultProbe;
        if (evidence == null || evidence.repairCommit().isPresent() || token.clickType != ClickType.QUICK_MOVE
                || session.adapter != STANDARD_PHYSICAL || token.commandDuringAction()
                || player.isSpectator() || EventTrailEventHandler.isFakePlayer(player)) return OptionalLong.empty();
        BackingContextKind kind = currentTarget.backingContextKind();
        if (kind != BackingContextKind.WORLD_BLOCK && kind != BackingContextKind.COMPOUND_BLOCK) {
            return OptionalLong.empty();
        }
        var craft = WorldGridCraft.classifyKept(evidence.result(), token.before.custody(), after.custody(),
                token.before.device().slots(), after.device().slots(),
                NamedMachineStores.partOfAResultUsesItAllUp(session.menu));
        return craft.craft() && !adapterFailedSince(adapterFailures)
                ? OptionalLong.of(craft.crafted()) : OptionalLong.empty();
    }

    private static OptionalLong committedMenuResult(
            ServerPlayer player, Session session, ActionToken token, CapturedActionState after,
            PhysicalInventoryActionCorrelator.Result result, ContainerTarget currentTarget, Optional<ItemStack> toss,
            long adapterFailures) {
        if (token.commandTaintedStorageTransfer()
                || CommandEntryCount.count() != token.commandEntriesMark || CommandPresence.inCommand()
                || result.failureReason() != PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION
                || player.isSpectator() || EventTrailEventHandler.isFakePlayer(player)) {
            return OptionalLong.empty();
        }
        BackingContextKind kind = currentTarget.backingContextKind();
        if (kind != BackingContextKind.WORLD_BLOCK && kind != BackingContextKind.COMPOUND_BLOCK
                && !session.isAdapterEntityMenu()) return OptionalLong.empty();
        MenuResultProbe evidence = token.resultProbe;
        if (evidence.repairCommit().isPresent() && !evidence.repairCommit().orElseThrow().getAsBoolean()) {
            return OptionalLong.empty();
        }
        WorldGridCraft.Probe probe = evidence.result();
        if ((session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent())
                && !retainsRobitCraftEscrow(session, token, after, evidence)) {
            return OptionalLong.empty();
        }
        // These tables use up what the whole shown stack costs even when only part of it fits.
        boolean partialQuickMove = session.isAdapterEntityMenu() && evidence.repairCommit().isEmpty()
                || FramingTableScreen.isMenu(session.menu)
                || session.adapter == STANDARD_PHYSICAL && NamedMachineStores.partOfAResultUsesItAllUp(session.menu);
        WorldGridCraft.Result craft;
        if (token.clickType == ClickType.THROW) {
            // The drop key throws the shown result, or one item of it at a Framing Table. ThrowClick already matched the
            // toss to the shown item.
            if (toss.isEmpty()) return OptionalLong.empty();
            craft = WorldGridCraft.classifyDiscard(probe, token.before.custody(), after.custody(),
                    roleSnapshot(token.before.device()), roleSnapshot(after.device()), toss.orElseThrow().getCount());
        } else {
            craft = WorldGridCraft.classify(probe, token.before.custody(), after.custody(),
                    roleSnapshot(token.before.device()), roleSnapshot(after.device()), partialQuickMove);
            if (!craft.craft() && token.clickType == ClickType.QUICK_MOVE && session.adapter == STANDARD_PHYSICAL
                    && NamedMachineStores.shiftClickUsesNothingUp(session.menu)) {
                craft = WorldGridCraft.classifyFreeQuickMove(probe, token.before.custody(), after.custody());
            }
        }
        if (!craft.craft() || evidence.repairCommit().isPresent() && craft.crafted() != probe.countBefore()) {
            return OptionalLong.empty();
        }
        // A named machine's craft can empty every input cell, and an empty handler cell refuses a pickup.
        if (session.adapter == STANDARD_PHYSICAL) {
            return adapterFailedSince(adapterFailures) ? OptionalLong.empty() : OptionalLong.of(craft.crafted());
        }
        var transfer = new PhysicalInventoryRoleResolver.RoleTransfer(
                TransactionDirection.WITHDRAWAL, probe.result(), craft.crafted(), InventorySlotRole.STORAGE);
        return isTransferCompatibleWithAction(player, token, transfer, null) && !adapterFailedSince(adapterFailures)
                ? OptionalLong.of(craft.crafted()) : OptionalLong.empty();
    }

    private static boolean retainsRobitCraftEscrow(
            Session session, ActionToken token, CapturedActionState after, MenuResultProbe evidence) {
        if (!session.isAdapterEntityMenu() || token.clickType != ClickType.PICKUP
                || evidence.repairCommit().isPresent()
                || session.cursorEscrow.isEmpty() || session.cursorRoleEscrow.isEmpty()) {
            return false;
        }
        var escrow = session.cursorEscrow.orElseThrow();
        var roleEscrow = session.cursorRoleEscrow.orElseThrow();
        var probe = evidence.result();
        if (!probe.result().equals(escrow.item()) || !escrow.item().equals(roleEscrow.item())
                || escrow.quantity() != roleEscrow.quantity() || roleEscrow.role() != InventorySlotRole.STORAGE) {
            return false;
        }
        var before = token.before.custody();
        var committed = after.custody();
        long priorQuantity = Math.addExact(escrow.quantity(), session.robitCraftedCursorQuantity);
        return before.player().equals(committed.player())
                && before.cursor().equals(Map.of(escrow.item(), priorQuantity))
                && committed.cursor().equals(Map.of(escrow.item(), Math.addExact(priorQuantity, probe.countBefore())));
    }

    /**
     * FU-301: the custody shape of a clone and nothing else: the cursor was empty, the device and the player's
     * inventory are unchanged, and the cursor now holds one identity, a copy of one already held by the device or
     * the player's inventory.
     */
    static boolean cloneOnlyChange(
            PhysicalInventoryActionCorrelator.Snapshot before,
            PhysicalInventoryActionCorrelator.Snapshot after) {
        if (!before.cursor().isEmpty() || after.cursor().size() != 1) return false;
        if (!before.device().equals(after.device()) || !before.player().equals(after.player())) return false;
        Map.Entry<InventoryItemIdentity, Long> copy = after.cursor().entrySet().iterator().next();
        return copy.getValue() != null && copy.getValue() > 0L
                && (before.device().containsKey(copy.getKey()) || before.player().containsKey(copy.getKey()));
    }

    private static boolean commandRanDuringOwnedFuelDeposit(
            ActionToken token, PhysicalInventoryRoleResolver.RoleTransfer transfer) {
        var session = token.session;
        return transfer.direction() == TransactionDirection.DEPOSIT
                && transfer.role() == InventorySlotRole.MACHINE_FUEL
                && session.target.backingContextKind() == BackingContextKind.WORLD_BLOCK
                && StandardPhysicalMenuAdapter.MOB_GRINDING_SPAWNER_MENU.equals(session.menu.getClass().getName())
                && session.ownedSlotRole(1) == InventorySlotRole.MACHINE_FUEL
                && (CommandEntryCount.count() != token.commandEntriesMark || CommandPresence.inCommand());
    }

    private static boolean draconiumChestCellsMatchClick(ActionToken token, CapturedActionState after) {
        // Rearrangement never crosses the custody boundary. Gather and drag use the existing multi-slot path.
        if (token.before.custody().device().equals(after.custody().device())
                || token.clickType == ClickType.PICKUP_ALL || token.clickType == ClickType.QUICK_CRAFT) {
            return true;
        }
        var beforeCells = token.before.device().slots();
        var afterCells = after.device().slots();
        if (beforeCells.size() != afterCells.size()) return false;
        if (token.clickType == ClickType.QUICK_MOVE && token.clickedRole == InventorySlotRole.PLAYER) {
            return draconiumChestShiftDepositMatches(token, beforeCells, afterCells);
        }

        int selected = DraconicOwnedMachines.chestCustodyPosition(token.clickedSlotIndex);
        if (selected < 0 || selected >= afterCells.size() || token.clickType == ClickType.CLONE) return false;
        for (int index = 0; index < beforeCells.size(); index++) {
            if (index != selected && !beforeCells.get(index).equals(afterCells.get(index))) return false;
        }
        return !beforeCells.get(selected).equals(afterCells.get(selected));
    }

    private static boolean draconiumChestShiftDepositMatches(ActionToken token,
            List<BoundedMenuInventoryView.CapturedSlot> beforeCells,
            List<BoundedMenuInventoryView.CapturedSlot> afterCells) {
        ItemStack source = token.draconiumShiftSource;
        if (source.isEmpty()) return false;
        ItemStack left = token.session.menu.getSlot(token.clickedSlotIndex).getItem();
        if (!left.isEmpty() && !ItemStack.isSameItemSameComponents(source, left)) return false;

        // A quick move can fill several cells, but their gains must account for exactly what the selected
        // player cell lost. In-device or concurrent withdrawals cannot cancel a separate in-click gain.
        var movedItem = Optional.of(InventoryItemIdentity.of(source));
        int received = 0;
        for (int index = 0; index < beforeCells.size(); index++) {
            var before = beforeCells.get(index);
            var after = afterCells.get(index);
            if (before.equals(after)) continue;
            if (!after.item().equals(movedItem) || before.item().isPresent() && !before.item().equals(movedItem)
                    || after.count() <= before.count()) return false;
            received += after.count() - before.count();
        }
        return received == source.getCount() - left.getCount();
    }

    private static boolean scannerCellsMatchClick(ServerPlayer player, ActionToken token, CapturedActionState after) {
        var declared = token.session.physicalBacking.slots();
        int index = token.clickedSlotIndex;
        var clicked = index >= 0 && index < declared.size() ? declared.get(index) : null;
        var beforeCells = token.before.device().slots();
        var afterCells = after.device().slots();
        if (beforeCells.size() != afterCells.size()) return false;
        for (int i = 0; i < beforeCells.size(); i++) {
            var before = beforeCells.get(i);
            var next = afterCells.get(i);
            if (before.equals(next)) continue;
            if (token.clickType == ClickType.PICKUP_ALL) {
                if (!scannerGatheredFromCell(player, token, declared, before, next)) return false;
                continue;
            }
            // Both pinned layouts can shift items out of a device cell. A shift from the player area
            // only tries other player cells. No direct click can commit an unrelated device cell.
            if (clicked == null || clicked.role() != before.role() || clicked.access().isEmpty()
                    || clicked.access().orElseThrow().backingSlotIndex() != before.backingSlotIndex()
                    || token.clickType == ClickType.CLONE
                    || (token.clickType == ClickType.QUICK_MOVE && !scannerOnlyRemoved(before, next))) return false;
            boolean withdrew = before.item().isPresent()
                    && (!before.item().equals(next.item()) || before.count() > next.count());
            if (withdrew && !clicked.slot().mayPickup(player)) return false;
        }
        return true;
    }

    /**
     * The rows of a click in which a key's stack and the clicked cell's stack of the same item changed places: the put
     * and the take in full, where {@code totals} have only the difference. Empty when that is not proven, or when the
     * totals show another difference, so that something else moved too.
     */
    private static Optional<List<PhysicalInventoryRoleResolver.RoleTransfer>> tradedStacks(
            ActionToken token, List<PhysicalInventoryRoleResolver.RoleTransfer> totals) {
        KeySwap swap = token.keySwap;
        // Stacks of one size leave the totals as they were. A command in the click could have done that by itself.
        if (swap == null || swap.put() == swap.took() && token.commandDuringAction()
                || !swap.traded()) return Optional.empty();
        InventoryItemIdentity item = swap.item();
        List<PhysicalInventoryRoleResolver.RoleTransfer> rows = new ArrayList<>();
        long difference = 0L;
        for (var transfer : totals) {
            if (!transfer.item().equals(item)) {
                rows.add(transfer);
                continue;
            }
            difference += transfer.direction() == TransactionDirection.DEPOSIT ? transfer.quantity() : -transfer.quantity();
        }
        if (difference != swap.put() - swap.took()) return Optional.empty();
        rows.add(new PhysicalInventoryRoleResolver.RoleTransfer(
                TransactionDirection.DEPOSIT, item, swap.put(), token.clickedRole));
        rows.add(new PhysicalInventoryRoleResolver.RoleTransfer(
                TransactionDirection.WITHDRAWAL, item, swap.took(), token.clickedRole));
        return Optional.of(rows);
    }

    /** Reconciles only the committed native toss and the matching selected-cell loss. */
    private static boolean settleCannonBoatThrow(ActionToken token, CapturedActionState after,
            ContainerTarget target, NeoForgeItemDropAuditBridge.CannonBoatToss toss) {
        var before = token.before;
        var session = token.session;
        if (!before.custody().cursor().isEmpty() || !after.custody().cursor().isEmpty()
                || session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent()
                || !before.custody().player().equals(after.custody().player())) return false;

        var oldCells = before.device().slots();
        var newCells = after.device().slots();
        int selected = token.clickedSlotIndex;
        if (oldCells.size() != 2 || newCells.size() != 2) return false;
        var previous = oldCells.get(selected);
        var current = newCells.get(selected);
        int requested = token.cannonBoatThrowButton == 0 ? 1 : previous.count();
        int loss = previous.count() - current.count();
        if (previous.backingSlotIndex() != selected || current.backingSlotIndex() != selected
                || previous.role() != token.clickedRole || current.role() != previous.role()
                || previous.item().filter(toss.item()::equals).isEmpty()
                || (current.item().isPresent() && !current.item().equals(previous.item()))
                || toss.removedCount() > requested || loss < toss.admittedCount()) return false;

        var transfer = new PhysicalInventoryRoleResolver.RoleTransfer(
                TransactionDirection.WITHDRAWAL, toss.item(), toss.admittedCount(), token.clickedRole);
        if (!isTransferCompatibleWithAction(token.player, token, transfer, null)) return false;
        session.clearUnresolvedActionEvidence();
        session.lastPlayerTotals = after.custody().player();
        publishTransfers(token.player, List.of(physicalTransferEvidence(
                token.player, session, token.actionSequence, transfer, target)));
        int other = 1 - selected;
        if (loss != toss.admittedCount() || !oldCells.get(other).equals(newCells.get(other))) {
            reportUnattributableAction(session.adapter, "unmatched cannon boat THROW movement");
        }
        return true;
    }

    private static boolean scannerDragMatchesClick(ActionToken token, CapturedActionState after) {
        Session session = token.session;
        ScannerDrag active = session.scannerDrag;
        session.scannerDrag = null;
        ScannerDragState before = token.scannerDragState;
        ScannerDragState next = ScannerDragState.read(session.menu);
        boolean unchanged = token.before.custody().equals(after.custody())
                && token.before.device().slots().equals(after.device().slots());
        if (before == null || next == null || token.commandTaintedStorageTransfer()) return unchanged;
        if (!next.collecting()) {
            // Only a completed outside click can spend a drag receipt. A reset with no movement spends nothing.
            return unchanged || (next.idle() && token.scannerDragReceipt != null
                    && token.scannerDragReceipt.matches(session.menu));
        }
        if (!unchanged) return false;
        var cursor = token.before.custody().cursor();
        if (before.idle() && next.slots().isEmpty() && !cursor.isEmpty()
                && token.clickedSlotIndex == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE) {
            session.scannerDrag = new ScannerDrag(next);
        } else if (active != null && active.matches(before)
                && before.type() == next.type() && scannerDragSelection(token, before, next)) {
            session.scannerDrag = new ScannerDrag(next);
        }
        return true;
    }

    private static boolean scannerDragSelection(ActionToken token, ScannerDragState before, ScannerDragState next) {
        if (before.slots().equals(next.slots())) return true;
        var declared = token.session.physicalBacking.slots();
        int index = token.clickedSlotIndex;
        if (index < 0 || index >= declared.size()) return false;
        var clicked = declared.get(index);
        var role = clicked.role();
        return (role == InventorySlotRole.PLAYER || role == InventorySlotRole.STORAGE
                || role == InventorySlotRole.REAL_UPGRADE)
                && token.session.menu.getSlot(index) == clicked.slot()
                && next.slots().contains(clicked.slot()) && !before.slots().contains(clicked.slot())
                && next.slots().size() == before.slots().size() + 1 && next.slots().containsAll(before.slots());
    }

    private static boolean scannerGatheredFromCell(ServerPlayer player, ActionToken token,
            List<MenuPhysicalBacking.DeclaredSlot> declared, BoundedMenuInventoryView.CapturedSlot before,
            BoundedMenuInventoryView.CapturedSlot after) {
        return scannerOnlyRemoved(before, after) && token.before.custody().cursor().size() == 1
                && token.before.custody().cursor().containsKey(before.item().orElseThrow())
                && declared.stream().anyMatch(slot -> slot.role() == before.role()
                        && slot.access().filter(access -> access.backingSlotIndex() == before.backingSlotIndex())
                                .isPresent()
                        && slot.slot().mayPickup(player));
    }

    private static boolean scannerOnlyRemoved(BoundedMenuInventoryView.CapturedSlot before,
            BoundedMenuInventoryView.CapturedSlot after) {
        return before.count() > after.count() && (after.item().isEmpty() || before.item().equals(after.item()));
    }

    /**
     * Confirms that resolved role evidence agrees with the actual clicked path.
     * This rejects synchronous processing that could otherwise make an input
     * deposit look like a deposit into a generated-output slot (or vice versa).
     */
    private static boolean isTransferCompatibleWithAction(
            ServerPlayer player,
            ActionToken token,
            PhysicalInventoryRoleResolver.RoleTransfer transfer,
            MenuTransactionAdapter.StackTransition transition) {
        if (token.chestCommandTainted() || commandRanDuringOwnedFuelDeposit(token, transfer)) return false;
        ItemStack probe = transfer.item().stackWithCount(1);
        MenuAdapterContext context = new MenuAdapterContext(
                token.session.menu, player, token.session.physicalContainer != null);
        Set<InventorySlotRole> acceptingDepositRoles = EnumSet.noneOf(InventorySlotRole.class);
        Set<InventorySlotRole> extractableWithdrawalRoles = EnumSet.noneOf(InventorySlotRole.class);
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        try {
            List<MenuObservedSlot> observedSlots = observedHandlerSlots(
                    token.session.menu, token.session.adapter, context);
            if (observedSlots == null) return false;
            for (MenuObservedSlot observed : observedSlots) {
                Slot slot = observed.slot();
                InventorySlotRole role = physicalSlotRole(token.session, context, observed);
                if (!role.isRealDeviceCustody()) continue;
                if (slot.mayPlace(probe)) acceptingDepositRoles.add(role);
                if (slot.mayPickup(player)) extractableWithdrawalRoles.add(role);
            }
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(token.session.adapter, SITE_ACTION_RECONCILE, failure);
            return false;
        }
        // R2-menu: a role the guard answered UNKNOWN after a failure must not narrow this check silently.
        if (adapterFailedSince(adapterFailures)) return false;
        // GF-QUICKMOVE: for a deposit, a role is also proven when one of its real slots accepted this exact item
        // before the click (probeDepositRolesBeforeClick). A slot that refuses the item once the click has filled the
        // device no longer hides a true deposit. Only probe answers count, never the click type; the policy's two
        // earlier rules (no deposit into an output or byproduct role, and the direct-click rule) still run first.
        if (transfer.direction() == TransactionDirection.DEPOSIT) {
            var beforeItem = transition != null
                    && transition.source() != MenuTransactionAdapter.PreviousCustody.DEVICE
                    && transfer.item().equals(transition.received()) ? transition.previous() : transfer.item();
            acceptingDepositRoles.addAll(token.beforeAcceptingDepositRoles.getOrDefault(beforeItem, Set.of()));
        } else {
            extractableWithdrawalRoles.addAll(token.beforeExtractableRoles);
        }
        return !token.commandTaintedStorageTransfer() && !token.generatorCommandTainted()
                && PhysicalInventoryActionRolePolicy.allows(
                transfer,
                token.clickedRole,
                token.clickType,
                token.priorRoleEscrow,
                acceptingDepositRoles,
                extractableWithdrawalRoles,
                putIntoGuessedOutput(token, transfer));
    }

    static boolean isMenuSlotCountWithinObservationBound(int slotCount) {
        return slotCount >= 0 && slotCount <= MAX_MENU_DESCRIPTORS;
    }

    /** The close-retention withdrawal: one transfer, published as its own action. */
    private static void logActionTransfer(ServerPlayer player, Session session, long actionSequence,
            PhysicalInventoryRoleResolver.RoleTransfer transfer, ContainerTarget target) {
        var rows = heldTakeEvidence(player, session, actionSequence, transfer, target);
        if (rows.isEmpty()) closeCursorUntraced(session, "target-lost");
        publishTransfers(player, besideACommand(false, unsureHeld(session), rows));
    }

    /**
     * What a command moved between the player and the clicked block looks like the player's own click, and is counted with
     * it. A row of a click with a command in it therefore carries the {@link UnverifiedMoves} mark, and so does the take of
     * {@code unsureHeld} when it is written later.
     */
    private static List<InventoryTransactionEvidence> besideACommand(boolean command, InventoryItemIdentity unsureHeld,
            List<InventoryTransactionEvidence> rows) {
        return rows.stream().map(row -> command || row.direction() == TransactionDirection.WITHDRAWAL
                && row.item().equals(unsureHeld) ? UnverifiedMoves.marked(row) : row).toList();
    }

    /** The take on the cursor whose count a command may have changed, else null. */
    private static InventoryItemIdentity unsureHeld(Session session) {
        return session.heldCountUnsure && session.cursorEscrow.isPresent()
                ? session.cursorEscrow.orElseThrow().item() : null;
    }

    /**
     * A take that leaves the cursor without a cell click: one row at the screen's block, or at an Autocrafter
     * Manager one for each Autocrafter it came from (none when they don't account for it).
     */
    private static List<InventoryTransactionEvidence> heldTakeEvidence(ServerPlayer player, Session session,
            long actionSequence, PhysicalInventoryRoleResolver.RoleTransfer take, ContainerTarget target) {
        if (session.patternMoves == null) {
            return List.of(physicalTransferEvidence(player, session, actionSequence, take, target));
        }
        return session.patternMoves.release(take.item(), take.quantity())
                .map(settled -> patternEvidence(player, session, actionSequence, settled)).orElse(List.of());
    }

    /** A pattern's part at an Autocrafter that is gone or unloaded is counted as a gap; the rest gets its rows. */
    private static List<InventoryTransactionEvidence> patternEvidence(ServerPlayer player, Session session,
            long actionSequence, AutocrafterPatternMoves.Settled settled) {
        if (settled.unnamed()) reportUnattributableAction(session.adapter, "autocrafter-gone-or-unloaded");
        return settled.moves().stream().map(move -> physicalTransferEvidence(player, session, actionSequence,
                new PhysicalInventoryRoleResolver.RoleTransfer(move.direction(), move.item(), move.quantity(),
                        InventorySlotRole.STORAGE), move.block())).toList();
    }

    private static InventoryTransactionEvidence physicalTransferEvidence(ServerPlayer player, Session session,
            long actionSequence, PhysicalInventoryRoleResolver.RoleTransfer transfer, ContainerTarget target) {
        return new InventoryTransactionEvidence(
                System.currentTimeMillis(),
                player.getUUID(),
                player.getName().getString(),
                EventTrailEventHandler.isFakePlayer(player),
                session.sessionId,
                actionSequence,
                transfer.direction(),
                transfer.item(),
                transfer.quantity(),
                target,
                session.adapter.adapterId(),
                EvidenceKind.ACTION_SCOPED_PHYSICAL,
                transfer.role());
    }

    /**
     * The take of a finished craft. A shift-click can craft several times, so its count is what the player gained, and a
     * script that hands over the same item in that click is counted with it: that take carries the
     * {@link UnverifiedMoves} mark. At any other click more than the shown stack is refused, and any other count than the
     * game gives at this click means that a script gave or took some, and is marked too. A repair counts exactly, and a
     * throw is seen itself.
     */
    private static InventoryTransactionEvidence craftTakeEvidence(ActionToken token, ServerPlayer player,
            Session session, long actionSequence, PhysicalInventoryRoleResolver.RoleTransfer transfer, ContainerTarget target) {
        var take = physicalTransferEvidence(player, session, actionSequence, transfer, target);
        MenuResultProbe craft = token.resultProbe;
        if (craft.repairCommit().isPresent() || token.clickType == ClickType.THROW) return take;
        return craft.result().singleTake() && take.quantity() == craft.given() ? take : UnverifiedMoves.marked(take);
    }

    public enum RobitDropRoute { THROW, CRAFT_SPILL, GRID_CLOSE }

    /** Captures the already admitted Robit and the bounded source of this native toss. */
    public static Optional<RobitDropScope> captureRobitDrop(ServerPlayer player, AbstractContainerMenu menu,
            RobitDropRoute route, int index, int button) {
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || session.menu != menu || !session.isAdapterEntityMenu()
                || route == RobitDropRoute.GRID_CLOSE && session.actionInProgress
                || currentPhysicalTarget(player, session).isEmpty()) return Optional.empty();

        MenuAdapterContext context = new MenuAdapterContext(menu, player, false);
        Entity entity = session.adapter.resolvePhysicalEntity(context).orElse(null);
        if (entity == null) return Optional.empty();
        ItemStack source = ItemStack.EMPTY;
        int expectedCount = 0;
        MenuResultProbe result = null;
        if (route == RobitDropRoute.THROW) {
            var role = session.ownedSlotRole(index);
            if (role == null || (role != InventorySlotRole.CRAFTING_OUTPUT && !role.isRealDeviceCustody())) {
                return Optional.empty();
            }
            var slot = menu.getSlot(index);
            if (!slot.mayPickup(player) || slot.getItem().isEmpty()) return Optional.empty();
            if (role == InventorySlotRole.CRAFTING_OUTPUT) {
                if (!menu.getCarried().isEmpty()) return Optional.empty();
                result = probeMenuResult(player, session, index, button, ClickType.THROW, role);
                if (result == null) return Optional.empty();
            } else {
                source = slot.getItem().copy();
                expectedCount = button == 0 ? 1 : source.getCount();
            }
        } else if (route == RobitDropRoute.CRAFT_SPILL) {
            result = probeMenuResult(player, session, index, button, ClickType.QUICK_MOVE, session.ownedSlotRole(index));
            if (result == null || result.repairCommit().isPresent()) return Optional.empty();
        }

        CapturedActionState before = capturePhysicalAction(player, session);
        if (before == null) return Optional.empty();
        ServerLevel level = player.serverLevel();
        var pose = entity.position();
        BooleanSupplier afterClose = EntityBackingGuard.capture(session.target, level, entity,
                UniversalContainerTracker::runtimeGeneration,
                () -> !OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(session.adapter.adapterId()),
                () -> player.level() == level && player.isAlive() && !player.isRemoved() && !player.isSpectator()
                        && level.getEntity(player.getUUID()) == player && NeoForgePlayerProvenance.isListedPlayer(player),
                () -> pose.equals(entity.position()),
                failure -> adapterFailed(session.adapter, SITE_SESSION_GUARD, failure));
        return Optional.of(new RobitDropScope(player, session, route, index, source, expectedCount, result, before, afterClose));
    }

    public static final class RobitDropScope {
        private final ServerPlayer player;
        private final Session session;
        private final RobitDropRoute route;
        private final int index;
        private final ItemStack source;
        private final int expectedCount;
        private final MenuResultProbe result;
        private final CapturedActionState before;
        private final BooleanSupplier afterClose;
        private final Map<InventoryItemIdentity, Long> gridBudget;
        private final long actionSequence;
        private boolean nativeClose;

        private RobitDropScope(ServerPlayer player, Session session, RobitDropRoute route, int index,
                ItemStack source, int expectedCount, MenuResultProbe result, CapturedActionState before,
                BooleanSupplier afterClose) {
            this.player = player;
            this.session = session;
            this.route = route;
            this.index = index;
            this.source = source;
            this.expectedCount = expectedCount;
            this.result = result;
            this.before = before;
            this.afterClose = afterClose;
            this.actionSequence = session.actionSequence;
            this.gridBudget = route == RobitDropRoute.GRID_CLOSE ? new HashMap<>(before.custody().device()) : Map.of();
        }

        public boolean live() {
            return SESSIONS.get(player.getUUID()) == session && currentPhysicalTarget(player, session).isPresent();
        }

        public boolean reserve(ItemStack candidate) {
            if (candidate.isEmpty() || !live()) return false;
            if (route == RobitDropRoute.THROW && result == null) {
                return ItemStack.isSameItemSameComponents(source, candidate) && candidate.getCount() == expectedCount;
            }
            var item = InventoryItemIdentity.of(candidate);
            if (result != null) {
                var shown = result.result();
                return shown.result().equals(item) && (route == RobitDropRoute.THROW
                        ? candidate.getCount() == shown.countBefore() : candidate.getCount() < shown.countBefore());
            }
            long remaining = gridBudget.getOrDefault(item, 0L) - candidate.getCount();
            if (remaining < 0L) return false;
            gridBudget.put(item, remaining);
            return true;
        }

        public void observeClose(ServerPlayer actor, AbstractContainerMenu menu) {
            if (route != RobitDropRoute.GRID_CLOSE || actor != player || menu != session.menu || !live()) return;
            var after = capturePhysicalAction(player, session);
            nativeClose = after != null && after.custody().device().isEmpty();
        }

        /** Checks the committed source even when the world admitted only part of its original toss. */
        public boolean committed(ItemStack candidate) {
            if (route == RobitDropRoute.GRID_CLOSE) {
                return nativeClose && player.containerMenu == player.inventoryMenu
                        && SESSIONS.get(player.getUUID()) == null && afterClose.getAsBoolean();
            }
            if (!live()) return false;
            if (route == RobitDropRoute.THROW && result == null) {
                ItemStack remaining = session.menu.getSlot(index).getItem();
                return source.getCount() - remaining.getCount() == expectedCount
                        && (remaining.isEmpty() || ItemStack.isSameItemSameComponents(source, remaining));
            }
            var after = capturePhysicalAction(player, session);
            if (after == null) return false;
            var shown = result.result();
            if (route == RobitDropRoute.THROW) {
                if (result.repairCommit().isPresent() && !result.repairCommit().orElseThrow().getAsBoolean()) {
                    return false;
                }
                return WorldGridCraft.classifyDiscard(shown, before.custody(), after.custody(),
                        roleSnapshot(before.device()), roleSnapshot(after.device()), candidate.getCount()).craft();
            }
            var craft = WorldGridCraft.classify(shown, before.custody(), after.custody(),
                    roleSnapshot(before.device()), roleSnapshot(after.device()), true);
            return craft.craft() && after.custody().cursor().equals(before.custody().cursor())
                    && (craft.crafted() + candidate.getCount()) % shown.countBefore() == 0;
        }

        /** The native drop boundary already settled this exact click's non-conserving leg. */
        public void accountForClickRefusal() {
            if (route != RobitDropRoute.GRID_CLOSE && session.actionInProgress
                    && session.actionSequence == actionSequence) {
                session.reconciledRobitDropAction = actionSequence;
            }
        }

        public AuditLocation location() {
            return new AuditLocation(ResourceLocation.parse(session.target.dimensionId()), session.target.accessPosition());
        }
    }

    private record RobitInputClose(CapturedActionState before, long commandEntries) {}

    /** The existing doCloseContainer wrapper runs while the native input containers still hold their contents. */
    private static void captureRobitInputClose(ServerPlayer player) {
        if (player == null || CommandPresence.inCommand()) return;
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || session.robitInputClose != null || session.actionInProgress
                || !session.isAdapterEntityMenu()
                || session.physicalBacking.slots().stream().noneMatch(slot -> slot.role() == InventorySlotRole.CRAFTING_OUTPUT)
                || currentPhysicalTarget(player, session).isEmpty()) return;
        CapturedActionState before = capturePhysicalAction(player, session);
        if (before != null && (!before.custody().device().isEmpty() || session.robitCraftedCursorQuantity != 0L)) {
            session.robitInputClose = new RobitInputClose(before, CommandEntryCount.count());
        }
    }

    private static void resolveRobitInputClose(ServerPlayer player, Session session) {
        RobitInputClose closing = session.robitInputClose;
        session.robitInputClose = null;
        if (closing == null || closing.commandEntries() != CommandEntryCount.count() || CommandPresence.inCommand()) {
            return;
        }
        Optional<ContainerTarget> target = currentPhysicalTarget(player, session);
        if (target.isEmpty()) return;
        var after = capturePhysicalAction(player, session);
        if (after == null || !after.custody().device().isEmpty() || !after.custody().cursor().isEmpty()) return;

        // Vanilla clears the real inputs on close and returns what fits. If the same item could have arrived
        // from the old cursor, count it only when both sources can be accounted for in full.
        var before = closing.before().custody();
        Set<InventoryItemIdentity> items = new HashSet<>(before.player().keySet());
        items.addAll(after.custody().player().keySet());
        Map<InventoryItemIdentity, Long> returned = new HashMap<>();
        for (InventoryItemIdentity item : items) {
            long gained = after.custody().player().getOrDefault(item, 0L) - before.player().getOrDefault(item, 0L);
            long input = before.device().getOrDefault(item, 0L);
            long cursor = before.cursor().getOrDefault(item, 0L);
            if (gained < 0 || gained > input + cursor) return;
            if (gained > 0 && input > 0 && (cursor == 0 || gained == input + cursor)) {
                returned.put(item, gained - cursor);
            }
        }
        if (returned.isEmpty() || !EventTrailManager.getInstance().admitCapture()) return;
        long sequence = session.nextActionSequence();
        List<InventoryTransactionEvidence> transfers = new ArrayList<>();
        returned.forEach((item, count) -> transfers.add(physicalTransferEvidence(player, session, sequence,
                new PhysicalInventoryRoleResolver.RoleTransfer(TransactionDirection.WITHDRAWAL, item, count,
                        InventorySlotRole.STORAGE), target.orElseThrow())));
        publishTransfers(player, transfers);
        // The generic cursor-retention proof compares whole player totals. Account for these separately proved
        // input returns so both proven sources can settle once in the same close.
        if (before.player().equals(session.lastPlayerTotals)) {
            var expected = new HashMap<>(session.lastPlayerTotals);
            returned.forEach((item, count) -> expected.merge(item, count, Long::sum));
            session.lastPlayerTotals = Map.copyOf(expected);
        }
    }

    private static void resolvePhysicalClose(ServerPlayer player, Session session, RobitInputClose robitClose) {
        // GF-RESYNC r2 (review-01 MINOR-1, root fix): a close inside a click (a mod that closes the menu, or opens
        // another, from a slot callback) runs between that click's before and after captures. The escrow and the
        // player totals are the previous click's, and the inventory already holds this click's changes, so the
        // close cannot prove that the items on the cursor came from the device. It records nothing. When an escrow
        // was held (a close-retention withdrawal was possible), it is a counted cursor-provenance drop; the click
        // itself then records nothing either, because its after capture finds the session gone.
        ActionToken packet = session.screenPacket;
        // A screen's own packet that only left the screen moved nothing, so its close settles a held take as usual.
        if (packet != null && deviceUnmoved(packet, session)) session.actionInProgress = false;
        if (session.actionInProgress) {
            if (session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent()) {
                cursorProvenanceDrop(session);
            } else if (packet != null) {
                reportUnattributableAction(session.adapter, "packet-close");
            }
            session.clearActionState();
            return;
        }
        // GF-WARNINGS (GF-QUICKMOVE carry): every refusal below while the device's items were held on the cursor is
        // named and counted, not dropped silently. With no escrow there was nothing to record; the capture gate counts
        // its own refusals.
        boolean held = session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent();
        String untraced = !held ? null
                : player.hasDisconnected() ? "disconnected"
                : session.cursorEscrow.isEmpty() || session.cursorRoleEscrow.isEmpty() ? "escrow-incomplete"
                : session.lastPlayerTotals == null ? "no-earlier-totals"
                : null;
        if (!held || untraced != null || !EventTrailManager.getInstance().admitCapture()) {
            if (untraced != null) closeCursorUntraced(session, untraced);
            session.clearActionState();
            return;
        }

        Snapshot current = snapshotActorInventory(player, session);
        if (!current.complete) {
            closeCursorUntraced(session, "inventory-unreadable");
            session.clearActionState();
            return;
        }
        PhysicalInventoryActionCorrelator.CursorEscrow escrow = session.cursorEscrow.orElseThrow();
        PhysicalInventoryRoleResolver.RoleEscrow roleEscrow =
                session.cursorRoleEscrow.orElseThrow();
        if (!roleEscrow.item().equals(escrow.item())
                || roleEscrow.quantity() != escrow.quantity()) {
            closeCursorUntraced(session, "escrow-mismatch");
            session.clearActionState();
            return;
        }
        if (session.isSecurityCraftHeldItem() && !session.physicalBacking.isCurrent()) {
            closeCursorUntraced(session, "target-lost");
            session.clearActionState();
            return;
        }
        if (!retainedOnClose(player, session, current.totals, escrow, robitClose)) {
            closeCursorUntraced(session, "not-retained");
            session.clearActionState();
            return;
        }
        long adapterFailures = GuardedMenuAdapter.failuresOnThisThread();
        Optional<ContainerTarget> target = currentPhysicalTarget(player, session)
                .or(() -> lostStoreOfTheHeldTake(player, session));
        // R2-menu (design 2.4, CLOSE_RESOLVE): an adapter failure while the target is proven records nothing.
        if (target.isEmpty() || adapterFailedSince(adapterFailures)) {
            closeCursorUntraced(session, target.isEmpty() ? "target-lost" : "adapter-failed");
            session.clearActionState();
            return;
        }

        logActionTransfer(
                player,
                session,
                session.nextActionSequence(),
                new PhysicalInventoryRoleResolver.RoleTransfer(
                        TransactionDirection.WITHDRAWAL,
                        escrow.item(),
                        escrow.quantity(),
                        roleEscrow.role()),
                target.orElseThrow());
        session.clearActionState();
    }

    private static boolean retainedOnClose(
            ServerPlayer player, Session session, Map<InventoryItemIdentity, Long> current,
            PhysicalInventoryActionCorrelator.CursorEscrow escrow, RobitInputClose robitClose) {
        Map<InventoryItemIdentity, Long> before = session.lastPlayerTotals;
        if (session.robitCraftedCursorQuantity != 0L) {
            // The live Robit close must return the entire previously proved merged cursor.
            // The withdrawal published by the caller still counts only the old escrow.
            long count = Math.addExact(escrow.quantity(), session.robitCraftedCursorQuantity);
            return robitClose != null && robitClose.commandEntries() == CommandEntryCount.count()
                    && !CommandPresence.inCommand() && session.menu.getCarried().isEmpty()
                    && robitClose.before().custody().cursor().equals(Map.of(escrow.item(), count))
                    && isExactCloseRetention(before, current, escrow.item(), count);
        }
        // The take can share the cursor with the player's own items. The close then returns the whole cursor as the
        // last click left it. The withdrawal published by the caller still counts only the take.
        long count = escrow.quantity();
        Map<InventoryItemIdentity, Long> cursor = session.lastCursorTotals;
        if (cursor != null && cursor.size() == 1 && cursor.getOrDefault(escrow.item(), 0L) > count) {
            if (session.heldTakeCommandTainted || !session.menu.getCarried().isEmpty()) return false;
            count = cursor.get(escrow.item());
        }
        if (!session.savesHeldContentsOnClose()) {
            return isExactCloseRetention(before, current, escrow.item(), count)
                    || session.heldItemUsedItselfUp() && isExactCloseRetention(
                            session.heldAccess.withoutTheUsedUpItem(before), current, escrow.item(), count);
        }

        // DisguiseModuleMenu.removed returns the cursor, then ModuleItemContainer saves its pending contents.
        // Set aside the pinned module only if the same held object and count stayed put and only CONTAINER may differ.
        List<HeldBackingStacks.Pin> afterPins = pinHeldBacking(player, session);
        if (session.lastCloseHeldPins.size() != 1 || afterPins.size() != 1) return false;
        var oldPin = session.lastCloseHeldPins.getFirst();
        var newPin = afterPins.getFirst();
        if (!oldPin.samePlace(newPin)) return false;
        try {
            ItemStack oldModule = oldPin.item().stackWithCount(1);
            ItemStack newModule = newPin.item().stackWithCount(1);
            oldModule.remove(DataComponents.CONTAINER);
            newModule.remove(DataComponents.CONTAINER);
            if (!ItemStack.isSameItemSameComponents(oldModule, newModule)) return false;

            var keyed = HeldBackingStacks.key(
                    new PhysicalInventoryActionCorrelator.Snapshot(Map.of(), before, Map.of()),
                    session.lastCloseHeldPins,
                    new PhysicalInventoryActionCorrelator.Snapshot(Map.of(), current, Map.of()), afterPins);
            return keyed.heldKeyedApart() && isExactCloseRetention(
                    keyed.before().player(), keyed.after().player(), escrow.item(), count);
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /**
     * Whether the close gave the player exactly the {@code escrowQuantity} he held on the cursor, and changed nothing else. An
     * item he has none of before and after did not come back: something took it off the cursor since the last click.
     */
    static boolean isExactCloseRetention(
            Map<InventoryItemIdentity, Long> before,
            Map<InventoryItemIdentity, Long> after,
            InventoryItemIdentity escrowItem,
            long escrowQuantity) {
        if (escrowQuantity <= 0L) return false;
        Set<InventoryItemIdentity> keys = new HashSet<>();
        keys.add(escrowItem);
        keys.addAll(before.keySet());
        keys.addAll(after.keySet());
        for (InventoryItemIdentity key : keys) {
            long delta;
            try {
                delta = Math.subtractExact(
                        after.getOrDefault(key, 0L), before.getOrDefault(key, 0L));
            } catch (ArithmeticException overflow) {
                return false;
            }
            long expected = key.equals(escrowItem) ? escrowQuantity : 0L;
            if (delta != expected) return false;
        }
        return true;
    }

    /**
     * Whether this actor's container state is tracked; it changes nothing (fix-3). An untracked actor is synthetic
     * (a fake player), and a synthetic actor can carry a real player's UUID (Create deployers use the owner's), so any
     * state found under that UUID is the real player's and must stay. Nothing is ever stored for an untracked actor:
     * every entry added to this tracker's or the access bridge's per-UUID state is added behind this check.
     * The name is historical: it no longer prepares or clears anything.
     *
     * <p>GF-FAKEPLAYER-ID (B51): this is the admission check (clicks, opens, menu actions), so it also asks the
     * PlayerList identity test: a ServerPlayer that is not a FakePlayer but is not the server's own object for its UUID
     * is untracked and counted. The close of an admitted session and a resync use {@link #trackedActorType}.</p>
     */
    private static boolean preparePlayerTracking(ServerPlayer player) {
        return trackedActorType(player) && EventTrailEventHandler.isAdmittedPlayer(player);
    }

    /**
     * The type-only check (fix-3), for the close of an admitted session and a resync (GF-FAKEPLAYER-ID); a resync also
     * skips another object than the listed one ({@link #resyncsAnotherPlayersState}, review-01 M3).
     */
    private static boolean trackedActorType(ServerPlayer player) {
        return shouldTrackContainerActor(EventTrailEventHandler.isFakePlayer(player));
    }

    static boolean shouldTrackContainerActor(boolean fakePlayer) {
        return EventTrailEventHandler.shouldTrackPlayer(fakePlayer);
    }

    static void discardSessionState(UUID playerId) {
        COMMAND_PICKUP_CURSORS.remove(playerId);
        clearActiveAuthoritativeForSession(SESSIONS.remove(playerId));
    }

    private static void clearActiveAuthoritativeForSession(Session session) {
        ActionToken active = ACTIVE_AUTHORITATIVE_ACTION.get();
        if (active != null && (session == null || active.session == session)) {
            active.abortAuthoritative();
            ACTIVE_AUTHORITATIVE_ACTION.remove();
        }
    }

    /** An entity interaction cannot also prove that a block opened an own-slot screen. */
    private static void rememberEntityTarget(ServerPlayer player, Entity entity, Level level, BlockPos pos, String label) {
        if (!preparePlayerTracking(player)) return;
        RECENT_TARGETS.put(player.getUUID(), entityTarget(entity, level, pos, label, System.currentTimeMillis()));
    }

    static RecentTarget ridingInventoryTarget(RecentTarget recent, ServerLevel level, Entity vehicle, long whenMs) {
        if (recent != null || !(vehicle instanceof HasCustomInventoryScreen)
                || vehicle.level() != level || vehicle.isRemoved() || !vehicle.isAlive()) return null;
        UUID uuid = vehicle.getUUID();
        if (uuid == null || level.getEntity(uuid) != vehicle) return null;
        String label;
        try {
            label = DisplayNameResolver.entityName(vehicle);
        } catch (Throwable ignored) {
            label = null;
        }
        return entityTarget(vehicle, level, vehicle.blockPosition(), label, whenMs);
    }

    /** The interaction an open is proven against, and whether a legacy block match may name it. */
    record OpenTarget(RecentTarget target, boolean legacyMatchAllowed) {
        static final OpenTarget NONE = new OpenTarget(null, false);
    }

    /**
     * chested-03 fix (MAJOR-1, MINOR-1, MINOR-3). A consumed click wins when its proof passes, and is kept unproven
     * when the player rides nothing with its own inventory screen (the path before this fix). Otherwise the riding
     * target of the player's current vehicle is used, for any screen: the whole-menu proof decides later, so a screen
     * that is not the vehicle's own writes no row. A riding target never allows a legacy block match. The click's proof
     * runs at most once, and only when there is also a riding target.
     */
    static OpenTarget openTarget(RecentTarget clicked, Predicate<RecentTarget> clickProof, ServerLevel level,
            Entity vehicle, long whenMs) {
        RecentTarget riding = ridingInventoryTarget(null, level, vehicle, whenMs);
        if (clicked != null && (riding == null || clickProof.test(clicked))) return new OpenTarget(clicked, true);
        return riding == null ? OpenTarget.NONE : new OpenTarget(riding, false);
    }

    /** Whether the whole-menu proof names the click's own block or entity as this screen's owner; opens nothing. */
    private static boolean ownedProofPasses(ServerPlayer player, AbstractContainerMenu menu, RecentTarget click) {
        if (OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(STANDARD_PHYSICAL.adapterId())) return false;
        if (WholeMenuPhysicalTargetResolver.isXnetControllerMenu(menu)
                && (click.entityInteraction != null || !isControllerBlockClick(player, click))) return false;
        boolean[] reported = {false};
        Consumer<Throwable> reporter = failure -> {
            if (!reported[0]) {
                reported[0] = true;
                reportOwnedBackingFailure(SITE_OPEN_BACKING, failure);
            }
        };
        try {
            return resolveOwnedTarget(menu, player, player.level(), click, reporter).isPresent();
        } catch (RuntimeException | LinkageError failure) {
            reporter.accept(failure);
            return false;
        }
    }

    /**
     * An Ender IO conduit screen that opened without a click on its block: the player switched to another conduit in the
     * screen, or came back from a filter's settings. The screen names its block; as after a click, the owned proof still
     * has to pass there.
     */
    private static RecentTarget reopenedConduit(ServerPlayer player, AbstractContainerMenu menu) {
        if (CommandPresence.inCommand()) return null;
        try {
            BlockPos pos = EnderIoConduitStore.screenPosition(menu);
            return pos == null ? null : new RecentTarget(
                    player.level().dimension(), pos.immutable(), null, System.currentTimeMillis());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            reportOwnedBackingFailure(SITE_OPEN_BACKING, failure);
            return null;
        }
    }

    private static RecentTarget entityTarget(Entity entity, Level level, BlockPos pos, String label, long whenMs) {
        var interaction = new EntityInteraction(entity, entity.getUUID(), level);
        return new RecentTarget(level.dimension(), pos.immutable(), DisplayNameResolver.storedTitle(label, entity),
                whenMs, RecentTarget.NO_TICK, null, true, false, interaction);
    }

    private static void rememberTarget(ServerPlayer player, ResourceKey<Level> dimension, BlockPos pos, String label,
            long tick, String blockId, boolean itemMayOpen, boolean armed, InputTick blockInput,
            BlockEntity boundingPart) {
        if (!preparePlayerTracking(player)) return;
        RECENT_TARGETS.put(player.getUUID(), new RecentTarget(
                dimension, pos.immutable(), label, System.currentTimeMillis(), tick, blockId, itemMayOpen, armed,
                null, blockInput, boundingPart));
    }

    /** Own-slot "opened" line: the player's remembered click, if any, no longer proves the clicked block's screen. */
    private static void markItemUseAfterClick(ServerPlayer player) {
        RECENT_TARGETS.computeIfPresent(player.getUUID(), (id, target) -> target.afterItemUse());
    }

    /**
     * Own-slot "opened" line (review-01 MAJOR-1): the HIGHEST handlers' only work, behind the fake-player check (fix-3).
     * They run before every other mod's handler of the event, so nothing here may reach the event short of a
     * {@link VirtualMachineError}. A client-side event has no ServerPlayer and is skipped. If the mark fails once the
     * player is known (re-check NIT-A, r4), the click is set aside as unreadable: the next screen then gets no "opened"
     * line and is counted CHECK_FAILED (with that reason's WARN once per server start); an adapter keeps the target.
     */
    private static void markClickBeforeOtherHandlers(PlayerInteractEvent event) {
        markClickBefore(event::getEntity, true,
                event instanceof PlayerInteractEvent.RightClickBlock click ? click : null);
    }

    /**
     * F7 (KL-168): {@code countsAsInput} also counts the event as one of the player's inputs in this server tick (a
     * block click, either hand, an item use or an entity click); a failed count, like a failed mark, sets the click
     * aside and leaves the count unread.
     */
    private static void markClickBefore(Supplier<?> clicker, boolean countsAsInput,
            PlayerInteractEvent.RightClickBlock blockClick) {
        ServerPlayer actor = null;
        try {
            if (!(clicker.get() instanceof ServerPlayer player)) return;
            actor = player;
            if (player.level().isClientSide() || !preparePlayerTracking(player)) return;
            markItemUseAfterClick(player);
            if (countsAsInput) countInput(player, blockClick);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            setAsideClick(actor);
            if (countsAsInput) inputCountUnread(actor);
        }
    }

    /**
     * Own-slot "opened" line, F7 (KL-168): counts one input of this player in the current server tick (a click in a
     * screen is counted in {@code captureMenuAction}, after its own admission check). A hook for an input that posts no event (a mod's own
     * network packet, a key) can call it before that input runs. Any input counted in a click's tick besides that
     * click refuses the screen that opens in the tick (OTHER_INPUT). It never throws short of a
     * {@link VirtualMachineError}; a failed count sets the player's click aside as unreadable (CHECK_FAILED at the next
     * open).
     */
    public static void noteScreenOpeningInput(ServerPlayer player) {
        countInputBefore(() -> player);
    }

    /**
     * F7: the HIGHEST input handlers' only work, behind the same checks as {@link #markClickBefore} (a server-side
     * player that is tracked); nothing reaches the event short of a {@link VirtualMachineError}. m1 (ct-01 check-1,
     * D-674): the admission is read without counting a refusal ({@link #countsInputsOf}); an input count admits
     * nothing, so a refused player here is not one of the unlisted player refusals (a close is never refused).
     */
    private static void countInputBefore(Supplier<?> source) {
        ServerPlayer actor = null;
        try {
            if (!(source.get() instanceof ServerPlayer player)) return;
            actor = player;
            if (player.level().isClientSide() || !countsInputsOf(player)) return;
            countInput(player);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            setAsideClick(actor);
            inputCountUnread(actor);
        }
    }

    /**
     * m1 (ct-01 check-1, D-674): the same players as {@link #preparePlayerTracking} (a tracked type, not a FakePlayer,
     * the server's own listed object), read without adding to {@link NeoForgePlayerProvenance#unlistedPlayerRefusals}.
     */
    private static boolean countsInputsOf(ServerPlayer player) {
        return trackedActorType(player) && !NeoForgePlayerProvenance.isSynthetic(player)
                && NeoForgePlayerProvenance.isListedPlayer(player);
    }

    /** F7: as {@link #countInputBefore}, for a player the caller has already admitted (a click in a screen). */
    private static void countAdmittedInput(ServerPlayer player) {
        try {
            countInput(player);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            setAsideClick(player);
            inputCountUnread(player);
        }
    }

    /** F7: one more input of this player in the current server tick (a new tick starts the count at one). */
    private static void countInput(ServerPlayer player) {
        countInput(player, null);
    }

    private static void countInput(ServerPlayer player, PlayerInteractEvent.RightClickBlock blockClick) {
        long tick = currentTick(player);
        var click = blockClick == null ? null : new WeakReference<>(blockClick);
        INPUT_TICKS.compute(player.getUUID(), (id, last) ->
                last == null ? new InputTick(tick, 1, true, click) : last.next(tick, click));
    }

    /**
     * F7: a count that failed. Its tick is unknown, so the player's next counted input starts at two in its tick (a
     * click then is refused OTHER_INPUT), and a click whose own count failed finds no count for its tick
     * (CHECK_FAILED).
     */
    private static void inputCountUnread(ServerPlayer actor) {
        if (actor == null) return;
        try {
            INPUT_TICKS.put(actor.getUUID(), InputTick.UNREAD);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            // Nothing more can be done for this count; it never reaches the event.
        }
    }

    /**
     * F7 (KL-168): the server tick of a player's latest counted input and how many inputs it had, capped at two (only
     * "one" or "more than one" is ever asked). {@link #UNREAD} is a failed count.
     */
    private record InputTick(long tick, int count, boolean readable,
            WeakReference<PlayerInteractEvent.RightClickBlock> rightClick) {
        static final InputTick UNREAD = new InputTick(RecentTarget.NO_TICK, 2, false, null);

        InputTick next(long now, WeakReference<PlayerInteractEvent.RightClickBlock> click) {
            if (tick == RecentTarget.NO_TICK) return new InputTick(now, 2, false, click);
            return now == tick ? new InputTick(tick, 2, readable, click) : new InputTick(now, 1, true, click);
        }

        boolean isRightClick(PlayerInteractEvent.RightClickBlock event) {
            return readable && rightClick != null && rightClick.refersTo(event);
        }
    }

    /** E2 (re-check NIT-A): the click stays only as unreadable (CHECK_FAILED at the next open); else it is dropped. */
    private static void setAsideClick(ServerPlayer actor) {
        if (actor == null) return;
        try {
            RECENT_TARGETS.computeIfPresent(actor.getUUID(), (id, target) -> target.unreadable());
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            try {
                RECENT_TARGETS.remove(actor.getUUID());
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable ignored) {
                // Nothing more can be done for this click; it never reaches the event.
            }
        }
    }

    /** The server's tick counter, or {@link RecentTarget#NO_TICK} when there is no server. */
    private static long currentTick(ServerPlayer player) {
        MinecraftServer server = player.getServer();
        return server == null ? RecentTarget.NO_TICK : server.getTickCount();
    }

    static boolean shouldRememberInteraction(boolean canceled, boolean targetUseDenied) {
        return !canceled && !targetUseDenied;
    }

    /**
     * Called around the default block-use invocation in Mekanism's bounding block, with the
     * original helper coordinate and the forwarded hit's coordinate. The native call always runs.
     */
    public static InteractionResult withDigitalMinerBoundingForward(ServerPlayer player, ServerLevel level,
            BlockPos helperPos, BlockPos ownerPos, BlockState forwardedState, Supplier<InteractionResult> invoke) {
        DigitalMinerForward previous = DIGITAL_MINER_FORWARD.get();
        RecentTarget click = previous == null
                && MEKANISM_DIGITAL_MINER.equals(BuiltInRegistries.BLOCK.getKey(forwardedState.getBlock()))
                ? RECENT_TARGETS.get(player.getUUID()) : null;
        if (click != null && (click.boundingPart == null || !click.pos.equals(helperPos)
                || player.level() != level || !click.dimension.equals(level.dimension()))) click = null;
        DigitalMinerForward forward = click == null ? null
                : captureDigitalMinerForward(player, level, helperPos, ownerPos, forwardedState, click);
        DIGITAL_MINER_FORWARD.set(forward == null ? DigitalMinerForward.NONE : forward);
        InteractionResult result;
        try {
            result = invoke.get();
            if (forward != null && forward.observedOpen && result.consumesAction()) {
                DIGITAL_MINER_FORWARD.set(DigitalMinerForward.NONE);
                trackContainerOpen(forward.nativeOpen, forward);
            }
        } finally {
            if (previous == null) DIGITAL_MINER_FORWARD.remove();
            else DIGITAL_MINER_FORWARD.set(previous);
            if (click != null) {
                RecentTarget attempted = click;
                RECENT_TARGETS.computeIfPresent(player.getUUID(), (id, current) -> current == attempted ? null : current);
            }
        }
        return result;
    }

    private static DigitalMinerForward captureDigitalMinerForward(ServerPlayer player, ServerLevel level,
            BlockPos helperPos, BlockPos ownerPos, BlockState forwardedState, RecentTarget click) {
        try {
            if (!click.armed || click.itemMayOpen || click.tick == RecentTarget.NO_TICK
                    || click.tick != currentTick(player) || player.isSpectator()
                    || level.getBlockState(ownerPos) != forwardedState) return null;
            BlockEntity owner = level.getBlockEntity(ownerPos);
            return MekanismMenuAdapter.isLiveDigitalMinerForward(level, helperPos, click.boundingPart, ownerPos, owner)
                    ? new DigitalMinerForward(player, level, click, ownerPos.immutable(), owner) : null;
        } catch (RuntimeException | LinkageError failure) {
            entryFailed("Digital Miner bounding use", player, failure);
            return null;
        }
    }

    /**
     * Called around the one {@code Player.openMenu} call of a Mekanism machine's own screen. The call answers with the
     * id of the screen it opened, so an open event seen in it counts only for a screen with that id: another screen
     * opened by a listener in the same call has another id: it is never taken for this one and is tracked as usual.
     */
    public static OptionalInt withDigitalMinerNativeOpen(BlockEntity owner, Player player, Supplier<OptionalInt> open) {
        DigitalMinerForward forward = DIGITAL_MINER_FORWARD.get();
        if (forward == null || forward.owner != owner || forward.player != player || forward.opening
                || forward.nativeOpen != null) return open.get();
        forward.opening = true;
        OptionalInt opened = OptionalInt.empty();
        try {
            opened = open.get();
            return opened;
        } finally {
            forward.opening = false;
            if (forward.nativeOpen != null && (opened == null || opened.isEmpty()
                    || forward.nativeOpen.getContainer().containerId != opened.getAsInt())) {
                boolean held = forward.observedOpen;
                forward.observedOpen = false;
                if (held && forward.player.containerMenu == forward.nativeOpen.getContainer()) {
                    trackContainerOpen(forward.nativeOpen, null);
                }
            }
        }
    }

    /** The open event posted by that call, before the ordinary open tracking would read it. */
    public static void markDigitalMinerNativeOpen(BlockEntity owner, PlayerContainerEvent.Open event) {
        DigitalMinerForward forward = DIGITAL_MINER_FORWARD.get();
        if (forward != null && forward.nativeOpen == null && forward.owner == owner
                && forward.player == event.getEntity() && forward.player.level() == forward.level
                && forward.player.containerMenu == event.getContainer()) {
            forward.nativeOpen = event;
        }
    }

    private static final class DigitalMinerForward {
        private static final DigitalMinerForward NONE = new DigitalMinerForward(null, null, null, null, null);

        private final ServerPlayer player;
        private final ServerLevel level;
        private final RecentTarget click;
        private final BlockPos ownerPos;
        private final BlockEntity owner;
        private PlayerContainerEvent.Open nativeOpen;
        private boolean observedOpen;
        private boolean opening;

        private DigitalMinerForward(ServerPlayer player, ServerLevel level, RecentTarget click,
                BlockPos ownerPos, BlockEntity owner) {
            this.player = player;
            this.level = level;
            this.click = click;
            this.ownerPos = ownerPos;
            this.owner = owner;
        }

        private boolean matchesOpen(ServerPlayer actor, AbstractContainerMenu menu, RecentTarget consumed,
                Optional<MenuPhysicalBlockTarget> target) {
            return player == actor && click == consumed && player.level() == level && player.containerMenu == menu
                    && target.filter(t -> t.dimension().equals(click.dimension) && t.position().equals(ownerPos)).isPresent()
                    && click.tick == currentTick(player) && !player.isSpectator()
                    && MekanismMenuAdapter.isLiveDigitalMinerForward(level, click.pos, click.boundingPart, ownerPos, owner);
        }
    }

    /**
     * Mekanism's bounding block forwards use to its recorded main position. Accept that route
     * only for an already selected generator or machine menu and the exact live bounding block entity.
     */
    private static RecentTarget generatorOwnerClick(ServerPlayer player, AbstractContainerMenu menu, AdapterKey key,
            RecentTarget clicked, Optional<MenuPhysicalBlockTarget> resolved) {
        if (key != AdapterKey.MEKANISM || clicked == null || clicked.entityInteraction != null
                || resolved.isEmpty() || matchesResolvedPhysicalTarget(clicked, resolved)) return clicked;
        var target = resolved.orElseThrow();
        if (!clicked.dimension.equals(target.dimension())) return clicked;
        BlockEntity owner = player.level().getBlockEntity(target.position());
        if (owner == null) return clicked;
        String ownerType = owner.getClass().getSimpleName();
        boolean tallGenerator = MEKANISM_BUILDER_MAIN_MENU.equals(menu.getClass().getName())
                && MEKANISM_GENERATOR_TILES.equals(owner.getClass().getPackageName())
                && ("TileEntityAdvancedSolarGenerator".equals(ownerType) || "TileEntityWindGenerator".equals(ownerType));
        if (!tallGenerator && !MekanismMenuAdapter.isMachineByItsCells(menu.getClass(), owner.getClass())) return clicked;
        BlockEntity part = player.level().getBlockEntity(clicked.pos);
        if (part == null || part.isRemoved() || part.getLevel() != player.level()
                || !part.getBlockPos().equals(clicked.pos)
                || !"mekanism.common.tile.TileEntityBoundingBlock".equals(part.getClass().getName())) return clicked;
        try {
            // Keep the shared tracker linkable on servers without Mekanism.
            if (target.position().equals(part.getClass().getMethod("getMainPos").invoke(part))) {
                return new RecentTarget(clicked.dimension, target.position(),
                        physicalContainerLabel(player, target.position(), null), clicked.whenMs);
            }
        } catch (ReflectiveOperationException | LinkageError failure) {
            LOGGER.debug("Could not resolve the Mekanism generator's bounding block");
        }
        return clicked;
    }

    /**
     * Whether {@code clicked} is this player's use of the structural glass of the very Induction Matrix or Dynamic Tank that
     * {@code menu} shows. In Mekanism that glass opens the screen of the casing that controls the structure. As for a
     * framed chest, the click must be the block's own use on this tick, with no other input of the player since.
     */
    private static boolean structuralGlassUse(ServerPlayer player, AbstractContainerMenu menu, RecentTarget clicked,
            Optional<MenuPhysicalBlockTarget> machine) {
        try {
            return machine.isPresent() && framedChestOpenContext(player, menu, clicked).openingBlockUse().isPresent()
                    && MekanismMenuAdapter.isStructuralGlassOf(
                            player.level(), clicked.pos, machine.orElseThrow().position());
        } catch (RuntimeException | LinkageError failure) {
            LOGGER.debug("Could not resolve the Mekanism structure of the clicked glass");
            return false;
        }
    }

    /** A click on the half of a Framing Table that keeps no items counts at the half beside it, whose screen opens. */
    private static RecentTarget framingTableClick(
            ServerPlayer player, AbstractContainerMenu menu, RecentTarget clicked) {
        if (clicked == null || !FramingTableScreen.isMenu(menu)) return clicked;
        return FramingTableScreen.besideClickedHalf(player.level().getBlockState(clicked.pos), clicked.pos)
                .map(owner -> new RecentTarget(clicked.dimension, owner, clicked.label, clicked.whenMs))
                .filter(owner -> ownedProofPasses(player, menu, owner)).orElse(clicked);
    }

    /**
     * A click on Quark's Glass Item Frame that holds an item is a use of the block behind it. While that very use opens a
     * double chest, the click counts at the half behind the frame, as one on the chest itself does. Any other click stays
     * as it is.
     */
    private static RecentTarget glassFrameClick(ServerPlayer player, RecentTarget clicked) {
        if (clicked == null || clicked.entityInteraction == null
                || !(clicked.entityInteraction.entity() instanceof ItemFrame frame)
                || !GLASS_ITEM_FRAME.equals(frame.getClass().getName())) return clicked;
        try {
            Level level = player.level();
            if (frame.level() != level || CommandPresence.inCommand()) return clicked;
            BlockPos behind = frame.getPos().relative(frame.getDirection().getOpposite());
            ChestType half = level.getBlockState(behind)
                    .getOptionalValue(BlockStateProperties.CHEST_TYPE).orElse(ChestType.SINGLE);
            if (half == ChestType.SINGLE) return clicked;
            if (!openedByGlassFrame(true)) {
                // A listener's own screen inside the frame's click: the click stays for the screen the frame opens next.
                if (openedByGlassFrame(false)) RECENT_TARGETS.putIfAbsent(player.getUUID(), clicked);
                return clicked;
            }
            String blockId = canonicalBlockId(player, behind);
            if (blockId == null) return clicked;
            long tick = currentTick(player);
            InputTick input = INPUT_TICKS.get(player.getUUID());
            return new RecentTarget(clicked.dimension, behind, physicalContainerLabel(player, behind, null),
                    clicked.whenMs, tick, blockId, false, true, null,
                    input != null && input.tick() == tick ? input : null);
        } catch (RuntimeException | LinkageError unreadable) {
            LOGGER.debug("Could not resolve the block behind a Glass Item Frame");
            return clicked;
        }
    }

    /**
     * Whether a screen is opening inside a Glass Item Frame's own click; {@code itself}: with no event listener or script
     * in between, so that the frame is what opens it.
     */
    private static boolean openedByGlassFrame(boolean itself) {
        return OPENER.walk(stack -> stack
                .dropWhile(frame -> !frame.getMethodName().equals("openMenu")
                        || !Player.class.isAssignableFrom(frame.getDeclaringClass()))
                .takeWhile(frame -> !itself || !DirectStoreActions.isListener(frame.getClassName()))
                .anyMatch(frame -> frame.getMethodName().equals("interact")
                        && GLASS_ITEM_FRAME.equals(frame.getClassName())));
    }

    private static MenuAdapterContext framedChestOpenContext(
            ServerPlayer player, AbstractContainerMenu menu, RecentTarget click) {
        if (click == null || click.entityInteraction != null || !click.armed || click.itemMayOpen
                || click.tick == RecentTarget.NO_TICK || currentTick(player) != click.tick
                || player.isSpectator() || player.containerMenu != menu
                || !player.level().dimension().equals(click.dimension)
                || click.blockId == null || RecentTarget.CLICK_UNREAD.equals(click.blockId)
                || !click.blockId.equals(canonicalBlockId(player, click.pos))) {
            return new MenuAdapterContext(menu, player, false);
        }
        // Each input creates a new record even after the own-slot count reaches its cap.
        // An earlier input may precede this click, but a later one invalidates its opening evidence.
        if (click.blockInput == null || INPUT_TICKS.get(player.getUUID()) != click.blockInput) {
            return new MenuAdapterContext(menu, player, false);
        }
        return new MenuAdapterContext(menu, player, false,
                Optional.of(new MenuPhysicalBlockTarget(click.dimension, click.pos)));
    }

    static boolean matchesResolvedPhysicalTarget(
            RecentTarget recent, Optional<MenuPhysicalBlockTarget> adapterTarget) {
        return recent != null
                && adapterTarget != null
                && adapterTarget.isPresent()
                && recent.dimension.equals(adapterTarget.orElseThrow().dimension())
                && recent.pos.equals(adapterTarget.orElseThrow().position());
    }

    static RecentTarget consumeRecentTarget(
            Map<UUID, RecentTarget> targets,
            UUID playerId,
            ResourceKey<Level> currentDimension,
            long nowMs) {
        RecentTarget target = targets.remove(playerId);
        if (target == null) return null;
        if (!target.dimension.equals(currentDimension)) return null;
        if (nowMs < target.whenMs || nowMs - target.whenMs > TARGET_TTL_MS) return null;
        return target;
    }

    private static String physicalContextKey(ResourceKey<Level> dimension, BlockPos pos) {
        return dimension.location() + "@" + pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private static void resync(ServerPlayer player) {
        // GF-FAKEPLAYER-ID: no admission test. A resync only drops evidence, so it never writes a row; skipping one for
        // an admitted session could let the fallback call an inventory change a deposit or withdrawal. review-01 M3:
        // skipped only for an object the PlayerList does not hold while it holds another one, with its own inventory.
        if (!trackedActorType(player) || resyncsAnotherPlayersState(player)) return;
        Session session = SESSIONS.get(player.getUUID());
        if (session == null) return;
        if (session.strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL) {
            // GF-RESYNC (Part 1): a mutation reported while this session's own click is in progress, on the menu
            // that click runs on, is not independent of the click. It happens between the click's before and
            // after captures (actionInProgress is set just before the token is returned, and every end of that
            // token clears it), so the after capture already counts it, and afterSuccessfulMenuAction correlates
            // it with the escrow as it stood when the click began. Clearing that escrow here dropped a correct
            // withdrawal: a furnace or Iron Furnaces output slot fires the smelt event from onTake inside the
            // click, so taking more output onto a held stack lost the stack's provenance. All five callers come
            // here (onCrafted, onSmelted, onItemToss, onItemPickup, onCommittedPlayerInventoryMutation); for
            // each, an event inside the click is inside that click's before/after pair. A click that does not
            // conserve (a THROW, a result that consumes ingredients, a listener that adds or removes items) is
            // still rejected by the correlator, which then clears the escrow. Outside this session's click, or with
            // another menu open, the F-1 block below decides: between two clicks a take still held on the cursor
            // is kept with fresh totals; any other held take is counted, then cleared and the session marked.
            // r2 (review-01 MINOR-1): the previous click's player totals are still dropped. The click does not
            // need them (its after capture rewrites them, and every refusal clears them), but a close inside this
            // click must not use them; resolvePhysicalClose also refuses any close inside a click.
            if (session.actionInProgress && player.containerMenu == session.menu) {
                session.lastPlayerTotals = null; // a close inside this click must not use the previous click's totals
                session.lastCloseHeldPins = List.of();
                return;
            }
            // F-1: a mutation between two clicks (an item pickup, a toss, a mod's craft) changes the inventory, not
            // the cursor. While the take is still held on the cursor the escrow stays and the close-retention
            // totals are taken again after the change, so the placing click, the put-back or Esc writes the true row
            // (or none). A refused keep marks the session and discards the unresolved fact (the session is kept); the
            // refusal is counted last (Advisor C1: after the mark and the clear, so a throw in the count cannot skip
            // them).
            // R2-menu (review-01 MAJOR-1, pre-existing): device items held on the cursor are then no longer known as
            // such, so the next click that starts with items on the cursor records nothing.
            String refused = null;
            if (session.cursorEscrow.isPresent() || session.cursorRoleEscrow.isPresent()) {
                refused = keepHeldTakeAcrossResync(player, session);
                if (refused == null) return;
                session.cursorProvenanceLost = true;
            }
            session.cursorEscrow = Optional.empty();
            session.cursorRoleEscrow = Optional.empty();
            session.robitCraftedCursorQuantity = 0L;
            session.lastPlayerTotals = null;
            session.lastCloseHeldPins = List.of();
            if (refused != null) closeCursorUntraced(session, refused);
        }
    }

    /**
     * F-1: null when a resync between two clicks keeps the held take: the escrow is complete and consistent and the
     * take is still held on the cursor (the checks of the forced-close take). The close-retention totals are then
     * taken again after the change (null when the inventory cannot be read, so a close counts "no-earlier-totals").
     * Otherwise the refusal detail, which the caller counts. Nothing here throws short of a
     * {@link VirtualMachineError}, which propagates unchanged (Advisor C1): the snapshots catch their own failures, and
     * any other throw (a mod's item component comparison reached through the item identity) is the refusal
     * "keep-failed". Like the placing click with no resync, the keep cannot tell the device's items from identical
     * items a mod swapped onto the cursor (Advisor N5; inherent to the escrow, no vanilla reach).
     */
    private static String keepHeldTakeAcrossResync(ServerPlayer player, Session session) {
        // Another menu is open mid-click; a mutation inside this session's own click returned in resync.
        if (session.actionInProgress) return "resync-in-click";
        if (session.cursorEscrow.isEmpty() || session.cursorRoleEscrow.isEmpty()) return "escrow-incomplete";
        try {
            PhysicalInventoryActionCorrelator.CursorEscrow escrow = session.cursorEscrow.orElseThrow();
            PhysicalInventoryRoleResolver.RoleEscrow roleEscrow = session.cursorRoleEscrow.orElseThrow();
            if (!roleEscrow.item().equals(escrow.item()) || roleEscrow.quantity() != escrow.quantity()) {
                return "escrow-mismatch";
            }
            Snapshot cursor = snapshotCursor(session.menu);
            if (!cursor.complete) return "cursor-unreadable";
            if (!isHeldOnCursor(cursor.totals, escrow.item(), escrow.quantity())) return "not-on-cursor";
            Snapshot inventory = snapshotActorInventory(player, session);
            session.lastPlayerTotals = inventory.complete ? inventory.totals : null;
            if (session.savesHeldContentsOnClose()) {
                session.lastCloseHeldPins = inventory.complete ? pinHeldBacking(player, session) : List.of();
            }
            return null;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            return "keep-failed";
        }
    }

    /**
     * GF-FAKEPLAYER-ID (review-01 M3): true when the server's PlayerList holds a different object under this player's
     * UUID (a mod's ServerPlayer carrying a real player's UUID) and that object does not share this one's inventory.
     * Such a toss or pickup changed only its own inventory, so it never touches the session kept under that UUID: a
     * session is opened only by the listed object (preparePlayerTracking). False, so the resync runs as before, when
     * the list holds this object or nothing (a real player before or after list removal), when the two share an
     * inventory (the change is the listed player's own) and when either is unreadable.
     */
    private static boolean resyncsAnotherPlayersState(ServerPlayer player) {
        try {
            ServerPlayer listed = EventTrailEventHandler.otherListedPlayer(player);
            return listed != null && !sharesInventory(player, listed);
        } catch (RuntimeException | LinkageError unreadable) {
            return false;
        }
    }

    private static boolean sharesInventory(ServerPlayer player, ServerPlayer other) {
        Inventory own = player.getInventory();
        Inventory theirs = other.getInventory();
        return own == null || theirs == null || own == theirs
                || own.items == theirs.items || own.armor == theirs.armor || own.offhand == theirs.offhand;
    }

    private static boolean stationaryIndependentAccess(ServerPlayer player, ContainerTarget target) {
        return target.accessKind() != io.github.betapetey.eventtrail.inventory.core.AccessKind.PHYSICAL
                || (target.hasAccessPosition() && target.dimensionId().equals(player.level().dimension().location().toString())
                    && stationaryNativeAccess(player.level(), target.accessPosition()));
    }

    private static boolean independentAccess(ServerPlayer player, MenuTransactionAdapter adapter, ContainerTarget target) {
        if (player == null || adapter == null || target == null) return false;
        if (target.backingContextKind() == BackingContextKind.SHARED_CHANNEL
                && !MenuPhysicalBacking.isExactSharedChannelProducer(adapter)) return false;
        if (adapter.usesMovingBackingTarget()) {
            // Exact moving adapters already supply a physical action-time anchor and
            // prove their native frame. Applying a block-frame transform here is wrong.
            return isMovingBackingTarget(adapter, target, player.level().dimension().location().toString());
        }
        if (target.backingContextKind() == BackingContextKind.MOVING_STORE
                || target.backingContextKind() == BackingContextKind.ENTITY_BOUND) return false;
        return stationaryIndependentAccess(player, target);
    }

    private static Optional<BooleanSupplier> captureExactAccessGuard(ServerPlayer player, AbstractContainerMenu menu,
            MenuTransactionAdapter adapter) {
        try {
            Optional<BooleanSupplier> nativeGuard = Objects.requireNonNull(adapter.captureAccessGuard(
                    new MenuAdapterContext(menu, player, false)), "native access guard");
            if (nativeGuard.isEmpty() || !adapter.exact()) return Optional.empty();
            Level originalLevel = player.level();
            BooleanSupplier result = capturedAccessGuard(adapter, nativeGuard.orElseThrow(),
                    () -> player.level() == originalLevel && player.containerMenu == menu
                            && !EventTrailEventHandler.isFakePlayer(player) && player.isAlive()
                            && player.serverLevel().getEntity(player.getUUID()) == player);
            return result.getAsBoolean() ? Optional.of(result) : Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_OPEN_ACCESS_GUARD, failure);
            return Optional.empty();
        }
    }

    static BooleanSupplier capturedAccessGuard(MenuTransactionAdapter adapter,
            BooleanSupplier nativeAuthority, BooleanSupplier exactSession) {
        long generation = runtimeGeneration;
        boolean[] current = {adapter != null && adapter.exact() && adapter.usesCapturedAccessAuthority()
                && nativeAuthority != null && exactSession != null};
        return () -> {
            if (!current[0]) return false;
            try {
                current[0] = generation == runtimeGeneration
                        && !OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId())
                        && exactSession.getAsBoolean() && nativeAuthority.getAsBoolean();
            } catch (RuntimeException | LinkageError failure) {
                current[0] = false;
                adapterFailed(adapter, SITE_SESSION_GUARD, failure);
            }
            return current[0];
        };
    }

    private static void lookAtHeldItem(ServerPlayer player, AbstractContainerMenu menu) {
        Session session = player == null || player.getUUID() == null ? null : SESSIONS.get(player.getUUID());
        if (session != null && session.menu == menu && session.heldAccess != null) session.heldAccess.look();
    }

    private static void observeHeldItemAccess(ServerPlayer player, Session session) {
        if (CommandPresence.inCommand()) return;
        AbstractContainerMenu menu = session.menu;
        var access = session.heldAccess;
        if (access == null) {
            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            return;
        }
        if (!sameBackingTarget(session.target, access.target().target())) {
            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            return;
        }

        Level openingLevel = player.level();
        AccessPointGuard guard = accessPointGuard(HELD_ITEM,
                () -> session.physicalBacking.isCurrent() && access.nativeGuard().getAsBoolean()
                        || access.usedItselfUp(),
                null, () -> player.level() == openingLevel && player.containerMenu == menu
                        && player.isAlive() && !player.hasDisconnected()
                        && player.serverLevel().getEntity(player.getUUID()) == player
                        && !CommandPresence.inCommand(), AccessPointTargets.CELL_GONE);
        if (!guard.getAsBoolean()) {
            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            return;
        }

        session.heldAccessOpener = player;
        MenuAccessTarget point = access.target();
        NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                ContainerAccessTargetSnapshot.from(point.target(), point.technicalTargetId(), HELD_ITEM.adapterId()),
                guard, guard::reportLost);
    }

    /**
     * Access rows B65/B66 (design 4.3): the OPEN of an access-point target. It asks the adapter for the access-point
     * close guard, composes it into an {@link AccessPointGuard}, checks it once, and hands the OPEN with that guard and
     * its close-time callback to the access bridge. An empty guard, or one false at open, writes no row: it is counted
     * as an unresolved target and refused with {@code access-guard-missing} (the OPEN text, once per server start).
     * Returns the adapter failures counted on this thread meanwhile, which the caller adds to its baseline so that a
     * failure here never stops item tracking for this open (m8); each failure is still reported.
     */
    private static long observeAccessPointOpen(ServerPlayer player, AbstractContainerMenu menu,
            MenuTransactionAdapter adapter, ContainerAccessTargetSnapshot snapshot, MenuAccessTarget access) {
        long failuresBefore = GuardedMenuAdapter.failuresOnThisThread();
        AccessPointGuard guard = null;
        try {
            guard = captureAccessPointGuard(player, menu, adapter, access);
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_OPEN_ACCESS_GUARD, failure);
        }
        if (guard != null) {
            NeoForgeContainerAccessAuditBridge.observeOpen(player, menu, snapshot, guard, guard::reportLost);
        } else {
            NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            AdapterFailSafe.accessRefusedOnce(adapterKey(adapter),
                    AccessPointTargets.site(GuardedMenuAdapter.implementationClassName(adapter), "accessPoint"),
                    AdapterFailSafe.AccessPhase.OPEN, AccessPointTargets.ACCESS_GUARD_MISSING);
        }
        long failuresAfter = GuardedMenuAdapter.failuresOnThisThread();
        return failuresBefore < 0L || failuresAfter < 0L ? 0L : failuresAfter - failuresBefore;
    }

    /**
     * The composed guard of an access-point OPEN, or null when the adapter gave none, it is false at open, or a
     * terminal's target names a world other than the player's (its frame half reads the player's world, so it could
     * not tell whether that terminal moves).
     */
    private static AccessPointGuard captureAccessPointGuard(ServerPlayer player, AbstractContainerMenu menu,
            MenuTransactionAdapter adapter, MenuAccessTarget access) {
        Optional<BooleanSupplier> nativeGuard = Objects.requireNonNull(adapter.captureAccessPointGuard(
                new MenuAdapterContext(menu, player, false)), "native access point guard");
        if (nativeGuard.isEmpty()) return null;
        ContainerTarget target = access.target();
        boolean portable = target.accessKind() == AccessKind.PORTABLE_MENU;
        Level originalLevel = player.level();
        BooleanSupplier frameCheck = null;
        if (!portable) {
            if (!originalLevel.dimension().location().toString().equals(target.dimensionId())) return null;
            BlockPos nativePosition = target.accessPosition();
            frameCheck = () -> AccessPointTargets.stationary(originalLevel, nativePosition);
        }
        AccessPointGuard guard = accessPointGuard(adapter, nativeGuard.orElseThrow(), frameCheck,
                () -> player.level() == originalLevel && player.containerMenu == menu
                        && !EventTrailEventHandler.isFakePlayer(player) && player.isAlive()
                        && player.serverLevel().getEntity(player.getUUID()) == player,
                portable ? AccessPointTargets.CELL_GONE : AccessPointTargets.TERMINAL_GONE);
        return guard.getAsBoolean() ? guard : null;
    }

    /**
     * Access rows B65/B66 (design 4.3, m3): the sibling of {@link #capturedAccessGuard} for access points. Its start
     * latch needs no {@link MenuTransactionAdapter#usesCapturedAccessAuthority()}.
     */
    static AccessPointGuard accessPointGuard(MenuTransactionAdapter adapter, BooleanSupplier nativeGuard,
            BooleanSupplier frameCheck, BooleanSupplier exactSession, String nativeReason) {
        AdapterKey key = adapterKey(adapter);
        String closeSite = AccessPointTargets.site(
                adapter == null ? null : GuardedMenuAdapter.implementationClassName(adapter), "accessClose");
        return new AccessPointGuard(adapter, runtimeGeneration, nativeGuard, frameCheck, exactSession,
                nativeReason, key, closeSite);
    }

    /**
     * One access-point OPEN's close guard. Each check tests, in order, and stops at the first false half, recording
     * it: (a) the run generation and the adapter's run-time switch ({@code adapter-off}); (b) the exact session, the
     * same live player in the same world with this menu ({@code session-lost}); (c) the adapter's native guard, that
     * the terminal or cell is still the object opened ({@code terminal-gone} or {@code cell-gone}); (d) for a
     * terminal, the stationary, current frame ({@code not-stationary}). A throw anywhere is reported, latches false
     * and records the native reason. Once false it stays false for the rest of the session. Server thread only.
     */
    static final class AccessPointGuard implements BooleanSupplier {
        private final MenuTransactionAdapter adapter;
        private final long generation;
        private final BooleanSupplier nativeGuard;
        private final BooleanSupplier frameCheck;
        private final BooleanSupplier exactSession;
        private final String nativeReason;
        private final AdapterKey key;
        private final String closeSite;
        private volatile boolean current;
        private volatile String lostReason;

        private AccessPointGuard(MenuTransactionAdapter adapter, long generation, BooleanSupplier nativeGuard,
                BooleanSupplier frameCheck, BooleanSupplier exactSession, String nativeReason, AdapterKey key,
                String closeSite) {
            this.adapter = adapter;
            this.generation = generation;
            this.nativeGuard = nativeGuard;
            this.frameCheck = frameCheck;
            this.exactSession = exactSession;
            this.nativeReason = nativeReason == null ? AccessPointTargets.TERMINAL_GONE : nativeReason;
            this.key = key;
            this.closeSite = closeSite;
            this.current = adapter != null && adapter.exact() && nativeGuard != null && exactSession != null;
            if (!current) lostReason = this.nativeReason;
        }

        @Override
        public boolean getAsBoolean() {
            if (!current) return false;
            try {
                if (generation != runtimeGeneration
                        || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId())) {
                    return lose(AccessPointTargets.ADAPTER_OFF);
                }
                if (!exactSession.getAsBoolean()) return lose(AccessPointTargets.SESSION_LOST);
                if (!nativeGuard.getAsBoolean()) return lose(nativeReason);
                if (frameCheck != null && !frameCheck.getAsBoolean()) return lose(AccessPointTargets.NOT_STATIONARY);
                return true;
            } catch (RuntimeException | LinkageError failure) {
                lose(nativeReason);
                adapterFailed(adapter, SITE_SESSION_GUARD, failure);
                return false;
            }
        }

        private boolean lose(String reason) {
            lostReason = reason;
            current = false;
            return false;
        }

        /** Why the guard went false, or null while it holds. */
        String lostReason() {
            return lostReason;
        }

        /**
         * Run once by the session tracker when this session's close found the guard false (design 4.6): the close
         * text for {@code terminal-gone}, {@code cell-gone} and {@code not-stationary}; nothing for
         * {@code session-lost} and {@code adapter-off}, which the tracker's {@code abandoned} count already holds.
         */
        void reportLost() {
            String reason = lostReason;
            if (AccessPointTargets.TERMINAL_GONE.equals(reason) || AccessPointTargets.CELL_GONE.equals(reason)
                    || AccessPointTargets.NOT_STATIONARY.equals(reason)) {
                AdapterFailSafe.accessRefusedOnce(key, closeSite, AdapterFailSafe.AccessPhase.CLOSE, reason);
            }
        }
    }

    private static Optional<BooleanSupplier> captureActionGuard(MenuTransactionAdapter adapter, MenuAdapterContext context) {
        try {
            return Objects.requireNonNull(adapter.captureActionGuard(context), "native action guard");
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_ACTION_GUARD, failure);
            return Optional.empty();
        }
    }

    static boolean actionGuardCurrent(MenuTransactionAdapter adapter, Optional<BooleanSupplier> guard) {
        if (adapter == null || guard == null || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId())) return false;
        if (guard.isEmpty()) return !adapter.usesSharedChannelBacking();
        try {
            return guard.orElseThrow().getAsBoolean();
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_ACTION_GUARD, failure);
            return false;
        }
    }

    static boolean isMovingBackingTarget(MenuTransactionAdapter adapter, ContainerTarget target, String dimension) {
        return isExactMovingBackingAdapter(adapter) && target != null
                && target.accessKind() == AccessKind.PHYSICAL && target.hasAccessPosition()
                && target.dimensionId().equals(dimension)
                && (target.backingContextKind() == BackingContextKind.MOVING_STORE
                    || target.backingContextKind() == BackingContextKind.ENTITY_BOUND);
    }

    private static boolean isExactMovingBackingAdapter(MenuTransactionAdapter adapter) {
        return adapter != null && adapter.exact() && adapter.usesHandlerBackedView()
                && adapter.usesIndependentBackingTarget() && adapter.usesMovingBackingTarget()
                && adapter.observationStrategy() == ObservationStrategy.ACTION_SCOPED_PHYSICAL;
    }

    private static Optional<BooleanSupplier> captureMovingAccessGuard(ServerPlayer player, AbstractContainerMenu menu,
            MenuTransactionAdapter adapter, Optional<MenuPhysicalBacking> backing, Optional<ContainerTarget> opening) {
        if (backing.isEmpty() || opening.isEmpty()
                || !isMovingBackingTarget(adapter, opening.orElseThrow(), player.level().dimension().location().toString())) {
            return Optional.empty();
        }
        try {
            MenuAdapterContext context = new MenuAdapterContext(menu, player, false);
            var nativeGuard = adapter.captureMovingAccessGuard(context);
            if (nativeGuard == null || nativeGuard.isEmpty()) return Optional.empty();
            Level originalLevel = player.level();
            MenuPhysicalBacking exactBacking = backing.orElseThrow();
            BooleanSupplier guard = movingAccessGuard(adapter, opening.orElseThrow(), nativeGuard.orElseThrow(),
                    () -> player.level() == originalLevel && player.containerMenu == menu
                            && player.serverLevel().getEntity(player.getUUID()) == player
                            && !EventTrailEventHandler.isFakePlayer(player) && exactBacking.isCurrent(),
                    () -> adapter.resolveMenuBackingTarget(context));
            return guard.getAsBoolean() ? Optional.of(guard) : Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_OPEN_ACCESS_GUARD, failure);
            return Optional.empty();
        }
    }

    /** One OPEN's constant-size monotonic authority; it never relocates or recreates access facts. */
    static BooleanSupplier movingAccessGuard(MenuTransactionAdapter adapter, ContainerTarget opening,
            BooleanSupplier nativeMotionUnchanged, BooleanSupplier exactAuthority,
            Supplier<Optional<ContainerTarget>> currentTarget) {
        long generation = MovingStorageEpoch.runtimeGeneration();
        boolean[] valid = {isExactMovingBackingAdapter(adapter) && opening != null
                && isMovingBackingTarget(adapter, opening, opening.dimensionId())
                && nativeMotionUnchanged != null && exactAuthority != null && currentTarget != null};
        return () -> {
            if (!valid[0]) return false;
            try {
                valid[0] = generation == MovingStorageEpoch.runtimeGeneration()
                        && !OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId())
                        && nativeMotionUnchanged.getAsBoolean() && exactAuthority.getAsBoolean();
                if (valid[0]) {
                    var current = currentTarget.get();
                    valid[0] = current != null && current.filter(target ->
                            sameBackingTarget(opening, target, adapter)
                                    && opening.accessPosition().equals(target.accessPosition())).isPresent();
                }
            } catch (RuntimeException | LinkageError failure) {
                valid[0] = false;
                adapterFailed(adapter, SITE_SESSION_GUARD, failure);
            }
            return valid[0];
        };
    }

    private static boolean stationaryNativeAccess(Level level, BlockPos nativePosition) {
        return AuditBlockLocations.capture(level, nativePosition)
                .filter(frame -> !frame.moving() && frame.isCurrent())
                .flatMap(AuditBlockLocations.Frame::currentLocation).isPresent();
    }

    /**
     * The exact registry has already declined. Admit the new standard route only with a complete proof. Returns true
     * only when the owned session is open; a refused or failed proof returns false, so the caller takes the base's
     * path (the marked "items not tracked" rows, or an unresolved-target count). A failure is reported once.
     */
    private static boolean openOwnedPhysical(ServerPlayer player, AbstractContainerMenu menu,
            RecentTarget recent, boolean accessTracking) {
        return openOwnedPhysical(player, menu, recent, accessTracking,
                (level, reporter) -> resolveOwnedTarget(menu, player, level, recent, reporter));
    }

    static boolean openOwnedPhysical(ServerPlayer player, AbstractContainerMenu menu, RecentTarget recent,
            boolean accessTracking,
            BiFunction<Level, Consumer<Throwable>, Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget>> resolve) {
        if (recent == null || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(STANDARD_PHYSICAL.adapterId())) {
            return false;
        }
        if (WholeMenuPhysicalTargetResolver.isXnetControllerMenu(menu)
                && (recent.entityInteraction != null || !isControllerBlockClick(player, recent))) return false;
        Level level = player.level();
        boolean[] proofFailed = {false};
        Consumer<Throwable> reporter = failure -> {
            if (!proofFailed[0]) {
                proofFailed[0] = true;
                reportOwnedBackingFailure(SITE_OPEN_BACKING, failure);
            }
        };
        var resolved = resolve.apply(level, reporter);
        if (resolved.isEmpty()) return false;
        var opening = resolved.orElseThrow();
        var owned = opening.ownedMenu();
        boolean entityBound = opening.backingContextKind() == BackingContextKind.ENTITY_BOUND;
        Supplier<Optional<MenuPhysicalBacking.Description>> describe = () ->
                resolve.apply(level, reporter)
                        .filter(next -> next.backingContextKind() == opening.backingContextKind()
                                && next.stableContextKey().equals(opening.stableContextKey())
                                && (entityBound || next.accessPosition().equals(opening.accessPosition())))
                        .map(WholeMenuPhysicalTargetResolver.ResolvedTarget::ownedMenu)
                        .filter(owned::sameNativeCells)
                        .map(WholeMenuPhysicalTargetResolver.OwnedMenu::description);
        var kind = opening.backingContextKind();
        // The proven Fridge pair has two physical members and only direct opening-player slots.
        var backing = kind == BackingContextKind.COMPOUND_BLOCK
                && WholeMenuPhysicalTargetResolver.isCookingForBlockheadsMenu(menu)
                ? MenuPhysicalBacking.resolve(menu, player.getInventory(), opening.stableContextKey(), kind, describe)
                : MenuPhysicalBacking.resolveOwnedStandard(menu, player.getInventory(), opening.stableContextKey(),
                        kind, describe);
        if (backing.isEmpty()) return false;
        MenuPhysicalBacking currentBacking = backing.orElseThrow();
        BlockPos pos = opening.accessPosition();
        String label = entityBound ? interactionLabel(recent.label) : physicalContainerLabel(player, pos, recent.label);
        ContainerTarget nativeTarget = ContainerTarget.block(level.dimension().location().toString(), pos,
                label, opening.backingContextKind(), opening.stableContextKey());
        BooleanSupplier samePlayer = () -> player.level() == level && player.containerMenu == menu
                && player.serverLevel().getEntity(player.getUUID()) == player;
        Optional<PhysicalContainerLocationBinding> location;
        if (entityBound) {
            Entity entity = recent.entityInteraction.entity();
            BooleanSupplier guard = EntityBackingGuard.captureMoving(nativeTarget, (ServerLevel) level,
                    entity, UniversalContainerTracker::runtimeGeneration,
                    () -> !OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(STANDARD_PHYSICAL.adapterId()),
                    () -> samePlayer.getAsBoolean() && !EventTrailEventHandler.isFakePlayer(player)
                            && !player.isRemoved() && player.isAlive(),
                    currentBacking::isCurrent, failure -> reportOwnedBackingFailure(SITE_SESSION_GUARD, failure));
            location = PhysicalContainerLocationBinding.captureMovingEntity(
                    level, nativeTarget, guard, entity::blockPosition);
        } else {
            location = PhysicalContainerLocationBinding.capture(level, nativeTarget, opening.ownershipMembers(),
                    () -> samePlayer.getAsBoolean() && currentBacking.isCurrent());
        }
        if (location.isEmpty()) return false;
        PhysicalContainerLocationBinding binding = location.orElseThrow();
        var target = binding.currentTarget().filter(current ->
                current.backingContextKind() == opening.backingContextKind());
        if (target.isEmpty()) return false;
        ContainerTarget bound = target.orElseThrow();
        if (accessTracking) {
            String technicalId;
            if (entityBound) {
                var id = BuiltInRegistries.ENTITY_TYPE.getKey(recent.entityInteraction.entity().getType());
                technicalId = id == null ? null : id.toString();
            } else {
                technicalId = canonicalBlockId(player, pos);
            }
            // The Controller's physical screen still proves access if its item handler later stops proving custody.
            var accessBinding = WholeMenuPhysicalTargetResolver.isXnetControllerMenu(menu)
                    ? PhysicalContainerLocationBinding.capture(level, nativeTarget, opening.ownershipMembers(), samePlayer)
                    : Optional.of(binding);
            if (technicalId != null && accessBinding.isPresent()) {
                String accessLabel = entityBound || usesWhiteOvenBlockLabel(player, pos, technicalId, bound)
                        ? bound.label() : containerAccessDisplayLabel(player, pos, recent.label);
                var access = ContainerTarget.block(bound.dimensionId(), bound.accessPosition(),
                        accessLabel, bound.backingContextKind(), bound.stableContextKey());
                NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                        ContainerAccessTargetSnapshot.from(access, technicalId, STANDARD_PHYSICAL.adapterId()),
                        accessBinding.orElseThrow().accessGuard(), () -> { },
                        opened -> !binding.followsEntity() ? opened : binding.currentTarget()
                                .map(now -> opened.at(now.accessPosition())).orElse(null));
            } else {
                NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            }
        }
        Session session = new Session(menu, bound, null, null,
                ObservationStrategy.ACTION_SCOPED_PHYSICAL, STANDARD_PHYSICAL, currentBacking, binding,
                owned.poweredFramingSaw(), owned.crateCart());
        if (RefinedStorageAutocrafterManager.isMenu(menu)) {
            session.patternMoves = new AutocrafterPatternMoves(RefinedStorageAutocrafterManager.cellOwners(owned));
        }
        openPhysicalSession(player.getUUID(), session);
        return true;
    }

    private static boolean openAdapterEntity(ServerPlayer player, AbstractContainerMenu menu,
            MenuTransactionAdapter adapter, Entity entity, RecentTarget clicked, boolean accessTracking) {
        MenuAdapterContext context = new MenuAdapterContext(menu, player, false);
        ServerLevel level = player.serverLevel();
        UUID uuid = entity.getUUID();
        if (uuid == null || entity.level() != level) return false;
        boolean authenticated = switch (adapter.physicalEntityOpening(context)) {
            case INTERACTION -> clicked != null && clicked.entityInteraction != null
                    && clicked.entityInteraction.entity() == entity && clicked.entityInteraction.level() == level
                    && uuid.equals(clicked.entityInteraction.uuid()) && clicked.pos.equals(entity.blockPosition())
                    && !player.isShiftKeyDown();
            case SWITCH -> {
                PayloadMenuSwitch window = PAYLOAD_MENU_SWITCH.get();
                yield window != null && window.accept(player, menu, adapter, entity);
            }
            case NONE -> false;
        };
        if (!authenticated) return false;

        BlockPos position = entity.blockPosition();
        var pose = entity.position();
        String label = interactionLabel(DisplayNameResolver.storedTitle(entity.getName().getString(), entity));
        String identity = ContainerTarget.entityKey(uuid);
        ContainerTarget target = ContainerTarget.block(level.dimension().location().toString(),
                position, label, BackingContextKind.ENTITY_BOUND, identity);
        var backing = MenuPhysicalBacking.resolve(menu, player.getInventory(), identity, BackingContextKind.ENTITY_BOUND,
                () -> adapter.resolvePhysicalEntity(context).filter(current -> current == entity)
                        .flatMap(ignored -> adapter.describePhysicalBacking(context))
                        .filter(description -> description.ownerIdentity() == entity));
        if (backing.isEmpty()) return false;
        MenuPhysicalBacking cells = backing.orElseThrow();
        BooleanSupplier authority = EntityBackingGuard.capture(target, level, entity,
                UniversalContainerTracker::runtimeGeneration,
                () -> !OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId()),
                () -> player.level() == level && player.containerMenu == menu && player.isAlive() && !player.isRemoved()
                        && !player.isSpectator() && !EventTrailEventHandler.isFakePlayer(player)
                        && level.getEntity(player.getUUID()) == player && player.server != null
                        && player.server.getPlayerList().getPlayer(player.getUUID()) == player,
                () -> pose.equals(entity.position()) && cells.isCurrent(),
                failure -> adapterFailed(adapter, SITE_SESSION_GUARD, failure));
        var location = PhysicalContainerLocationBinding.captureEntity(level, target, authority);
        if (location.isEmpty()) return false;

        PhysicalContainerLocationBinding binding = location.orElseThrow();
        if (accessTracking) {
            var type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            if (type == null) {
                NeoForgeContainerAccessAuditBridge.unresolvedTarget();
            } else {
                NeoForgeContainerAccessAuditBridge.observeOpen(player, menu,
                        ContainerAccessTargetSnapshot.from(target, type.toString(), adapter.adapterId()),
                        binding.accessGuard());
            }
        }
        openPhysicalSession(player.getUUID(), new Session(menu, target, null, null,
                ObservationStrategy.ACTION_SCOPED_PHYSICAL, adapter, cells, binding));
        return true;
    }

    private static Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget> resolveOwnedTarget(
            AbstractContainerMenu menu, ServerPlayer player, Level level, RecentTarget recent,
            Consumer<Throwable> reporter) {
        EntityInteraction interaction = recent.entityInteraction;
        if (interaction == null) {
            return WholeMenuPhysicalTargetResolver.resolveOwnedBlock(menu, player.getInventory(), level,
                    recent.pos, MAX_MENU_DESCRIPTORS, reporter);
        }
        Entity entity = interaction.entity();
        if (interaction.level() != level || interaction.uuid() == null
                || !interaction.uuid().equals(entity.getUUID())) return Optional.empty();
        return WholeMenuPhysicalTargetResolver.resolveOwnedEntity(menu, player.getInventory(), level,
                entity, MAX_MENU_DESCRIPTORS, reporter);
    }

    private static boolean isControllerBlockClick(ServerPlayer player, RecentTarget recent) {
        InputTick input = INPUT_TICKS.get(player.getUUID());
        return recent.armed && !recent.itemMayOpen && recent.tick != RecentTarget.NO_TICK
                && recent.tick == currentTick(player) && input != null && input.tick() == recent.tick
                && input.count() == 1 && recent.blockId != null && !RecentTarget.CLICK_UNREAD.equals(recent.blockId);
    }

    private static String interactionLabel(String label) {
        return ContainerTarget.entityLabel(label);
    }

    /** Vanilla adapters have no optional fail-safe key to disable. Count and report the failed observation once. */
    private static void reportOwnedBackingFailure(String site, Throwable failure) {
        GuardedMenuAdapter.countFailureOnThisThread();
        ENTRY_FAILED.acquire().ifPresent(emission -> LOGGER.warn(
                "Standard physical menu skipped at {} ({}, {} warnings suppressed)", site,
                EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
    }

    private static boolean currentPhysicalMenu(ServerPlayer player, AbstractContainerMenu menu, Level level,
            WholeMenuPhysicalTargetResolver.ResolvedTarget expected, List<Slot> originalSlots) {
        if (player.level() != level || player.serverLevel().getEntity(player.getUUID()) != player
                || player.containerMenu != menu || menu.slots.size() != originalSlots.size()) return false;
        for (int i = 0; i < originalSlots.size(); i++) if (menu.slots.get(i) != originalSlots.get(i)) return false;
        var current = WholeMenuPhysicalTargetResolver.resolveLegacy(menu, player.getInventory(), level,
                expected.accessPosition(), MAX_MENU_DESCRIPTORS);
        if (current.isEmpty()) return false;
        var target = current.orElseThrow();
        return target.backingContainer() == expected.backingContainer()
                && target.canonicalBackingPositions().equals(expected.canonicalBackingPositions())
                && target.ownershipMembers().size() == expected.ownershipMembers().size()
                && target.ownershipMembers().stream().allMatch(member ->
                    expected.ownershipMembers().stream().anyMatch(original -> original == member));
    }

    private static Optional<ContainerTarget> currentForcedCloseTarget(ServerPlayer player, Session session) {
        if (adapterKey(session.adapter) != AdapterKey.WAYSTONES_MODIFIERS || player.isAlive()) {
            return currentPhysicalTarget(player, session).or(() -> {
                Snapshot cursor = snapshotCursor(session.menu);
                return cursor.complete && cursor.totals.equals(session.lastCursorTotals)
                        ? lostStoreOfTheHeldTake(player, session) : Optional.empty();
            });
        }
        try {
            return WaystoneModifierMenuAdapter.retainedTakeTargetOnDeath(
                            new MenuAdapterContext(session.menu, player, false))
                    .filter(target -> sameBackingTarget(session.target, target, session.adapter)
                            && independentAccess(player, session.adapter, target));
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(session.adapter, SITE_BACKING_REFRESH, failure);
            return Optional.empty();
        }
    }

    /**
     * The store of the last proven click, for a take still held when that store can no longer be asked: its block,
     * vehicle or pet is gone, a held item used itself up, a Ministrosity walked out of the player's reach, or the player
     * is dead or already out of the world. The items left the store in that click,
     * so only what the player still holds has to be proven, which the caller does by count. A take from a click in which
     * a command ran stays unproven. The Robit keeps its stricter rule.
     */
    private static Optional<ContainerTarget> lostStoreOfTheHeldTake(ServerPlayer player, Session session) {
        if (session.lastClickTarget == null || session.heldTakeCommandTainted
                || session.isAdapterEntityMenu() || player.containerMenu != session.menu) return Optional.empty();
        boolean gone = session.physicalLocation == null ? session.heldItemUsedItselfUp()
                : !player.isAlive() || session.storeGone() || session.petOutOfReach(player);
        return gone ? Optional.of(session.lastClickTarget) : Optional.empty();
    }

    private static Optional<ContainerTarget> currentPhysicalTarget(ServerPlayer player, Session session) {
        if (player == null || player.containerMenu != session.menu) return Optional.empty();
        if (session.physicalLocation != null) {
            if (!session.physicalLocation.belongsTo(player.level())) return Optional.empty();
            return session.physicalLocation.currentTarget().filter(target ->
                    sameBackingTarget(session.target, target) || session.sameMovedEntity(session.target, target));
        }
        if (session.adapter.usesIndependentBackingTarget()) {
            return refreshIndependentTarget(session.adapter, new MenuAdapterContext(session.menu, player, false))
                    .filter(target -> sameBackingTarget(session.target, target, session.adapter)
                            && independentAccess(player, session.adapter, target))
                    .map(target -> currentPortableAccess(target, player.level().dimension().location().toString(), player.blockPosition()));
        }
        if (!session.target.dimensionId().equals(player.level().dimension().location().toString())
                || !stationaryNativeAccess(player.level(), session.target.accessPosition())) return Optional.empty();
        return Optional.of(session.target);
    }

    /**
     * R2-menu: a missing member switches this exact adapter OFF (fail-safe; no cascade); any other failure skips
     * just this refresh, and the next refresh asks the adapter again.
     */
    static Optional<ContainerTarget> refreshIndependentTarget(MenuTransactionAdapter adapter, MenuAdapterContext context) {
        if (adapter == null || OptionalMenuAdapterLoader.isRuntimeAdapterDisabled(adapter.adapterId())) return Optional.empty();
        try {
            return Objects.requireNonNull(adapter.resolveMenuBackingTarget(context), "independent target result");
        } catch (RuntimeException | LinkageError failure) {
            adapterFailed(adapter, SITE_BACKING_REFRESH, failure);
            return Optional.empty();
        }
    }

    private static Optional<ContainerAccessTargetSnapshot> resolveAccessTarget(
            ServerPlayer player,
            AbstractContainerMenu menu,
            RecentTarget recent,
            Optional<WholeMenuPhysicalTargetResolver.ResolvedTarget> physical,
            boolean openedByBacking,
            MenuTransactionAdapterRegistry.Selection selection,
            ObservationStrategy strategy,
            Optional<MenuPhysicalBlockTarget> adapterPhysicalTarget,
            Optional<MenuAccessTarget> authoritativeAccessTarget,
            Optional<MenuPhysicalBacking> handlerBacking,
            Optional<PhysicalContainerLocationBinding> physicalLocation,
            Optional<String> adapterLabel) {
        try {
            if (strategy == ObservationStrategy.ACTION_SCOPED_PHYSICAL
                    && selection.adapter().usesIndependentBackingTarget()) {
                if (handlerBacking.isEmpty() || !handlerBacking.orElseThrow().durableAccessIdentity()
                        || !handlerBacking.orElseThrow().isCurrent() || authoritativeAccessTarget.isEmpty()) return Optional.empty();
                MenuAccessTarget access = authoritativeAccessTarget.orElseThrow();
                if (!access.target().stableContextKey().equals(handlerBacking.orElseThrow().targetIdentity())
                        || access.target().backingContextKind() != handlerBacking.orElseThrow().backingContextKind()
                        || !independentAccess(player, selection.adapter(), access.target())) return Optional.empty();
                return Optional.of(ContainerAccessTargetSnapshot.from(access.target(), access.technicalTargetId(), selection.adapterId()));
            }
            if (strategy == ObservationStrategy.AUTHORITATIVE_OPERATION) {
                if (authoritativeAccessTarget == null
                        || authoritativeAccessTarget.isEmpty()) {
                    return Optional.empty();
                }
                MenuAccessTarget resolved = authoritativeAccessTarget.orElseThrow();
                // An access point has asked for its place itself.
                Optional<ContainerTarget> place = resolved.accessPoint() ? Optional.of(resolved.target())
                        : terminalPlace(player, resolved.target());
                if (place.isEmpty()) return Optional.empty();
                return Optional.of(ContainerAccessTargetSnapshot.from(
                        place.orElseThrow(),
                        resolved.technicalTargetId(),
                        selection.adapterId()));
            }
            if (strategy != ObservationStrategy.ACTION_SCOPED_PHYSICAL || (!openedByBacking && recent == null)) {
                return Optional.empty();
            }
            if (openedByBacking && (physical == null || physical.isEmpty())) return Optional.empty();

            BlockPos accessPos = openedByBacking
                    ? physical.orElseThrow().accessPosition().immutable() : recent.pos.immutable();
            BackingContextKind backing;
            String stableContextKey;
            if (selection.adapter() instanceof VanillaEnderChestMenuAdapter) {
                if (openedByBacking || !VanillaEnderChestMenuAdapter.isActiveChestAt(player, player.level(), accessPos)) {
                    return Optional.empty();
                }
                backing = BackingContextKind.PLAYER_BOUND;
                stableContextKey = "minecraft:ender_chest:" + player.getUUID();
            } else if (selection.adapter().usesHandlerBackedView()) {
                if (openedByBacking
                        || !matchesResolvedPhysicalTarget(recent, adapterPhysicalTarget)
                        || player.level().getBlockEntity(accessPos) == null
                        || handlerBacking.isEmpty()
                        || !handlerBacking.orElseThrow().durableAccessIdentity()
                        || !handlerBacking.orElseThrow().isCurrent()) {
                    return Optional.empty();
                }
                backing = handlerBacking.orElseThrow().backingContextKind();
                stableContextKey = handlerBacking.orElseThrow().targetIdentity();
            } else {
                if (physical == null || physical.isEmpty()) {
                    return Optional.empty();
                }
                WholeMenuPhysicalTargetResolver.ResolvedTarget resolved = physical.orElseThrow();
                if (!resolved.accessPosition().equals(accessPos)
                        || !resolved.canonicalBackingPositions().contains(accessPos)) {
                    return Optional.empty();
                }
                backing = resolved.backingContextKind();
                stableContextKey = resolved.stableContextKey();
            }

            String technicalId = canonicalBlockId(player, accessPos);
            if (technicalId == null) return Optional.empty();
            ContainerTarget target = ContainerTarget.block(
                    openedByBacking ? player.level().dimension().location().toString()
                            : recent.dimension.location().toString(),
                    accessPos,
                    chosenLabel(adapterLabel, () -> containerAccessDisplayLabel(
                            player, accessPos, openedByBacking ? null : recent.label)),
                    backing,
                    stableContextKey);
            if (physicalLocation.isPresent()) {
                var current = physicalLocation.orElseThrow().currentTarget();
                if (current.isEmpty()) return Optional.empty();
                ContainerTarget projected = current.orElseThrow();
                String label = !openedByBacking && selection.adapter() == STANDARD_PHYSICAL && adapterLabel.isEmpty()
                        && usesWhiteOvenBlockLabel(player, accessPos, technicalId, projected)
                        ? projected.label() : target.label();
                target = new ContainerTarget(projected.dimensionId(), projected.x(), projected.y(), projected.z(),
                        label, projected.accessKind(), projected.backingContextKind(), projected.stableContextKey());
            }
            return Optional.of(ContainerAccessTargetSnapshot.from(
                    target, technicalId, selection.adapterId()));
        } catch (RuntimeException | LinkageError failure) {
            if (strategy == ObservationStrategy.AUTHORITATIVE_OPERATION) {
                adapterFailed(selection.adapter(), SITE_OPEN_ACCESS_TARGET, failure);
            }
            return Optional.empty();
        }
    }

    /**
     * SOPH-LABELS (review-01 MAJOR-1): the selected adapter's own name for the block the open admitted, or empty for
     * today's label. Never an adapter failure (a name never skips an open): a throw, or a blank answer, gives empty; a
     * throw is counted as a name recorded with the block's own name (the guard already counts its own adapters').
     */
    private static Optional<String> adapterLabel(MenuTransactionAdapter adapter, MenuAdapterContext context) {
        try {
            Optional<String> label = adapter.physicalContainerLabel(context);
            return label == null || label.isEmpty() || label.orElseThrow().isBlank()
                    ? Optional.empty() : Optional.of(label.orElseThrow());
        } catch (Throwable failure) {
            // Fully qualified, with its site inline, to keep this lane's tracker hunks to the label sites.
            io.github.betapetey.eventtrail.adapters.ContainerLabelFallbacks.fellBack("container tracker",
                    "menu open label", failure);
            return Optional.empty();
        }
    }

    /** SOPH-LABELS: the adapter's name when it gave one, else today's label exactly ({@code todays}). */
    static String chosenLabel(Optional<String> adapterLabel, Supplier<String> todays) {
        return adapterLabel != null && adapterLabel.isPresent() ? adapterLabel.orElseThrow() : todays.get();
    }

    private static String canonicalBlockId(ServerPlayer player, BlockPos pos) {
        if (player == null || pos == null) return null;
        return BuiltInRegistries.BLOCK
                .getResourceKey(player.level().getBlockState(pos).getBlock())
                .map(key -> key.location().toString())
                .orElse(null);
    }

    /** Use the transfer label for the same clicked white oven when it has its default name. */
    private static boolean usesWhiteOvenBlockLabel(ServerPlayer player, BlockPos accessPos,
            String technicalId, ContainerTarget proven) {
        if (!"cookingforblockheads:white_oven".equals(technicalId)
                || proven.backingContextKind() != BackingContextKind.WORLD_BLOCK
                || !proven.accessPosition().equals(accessPos)) return false;
        try {
            return !(player.level().getBlockEntity(accessPos) instanceof Nameable nameable && nameable.hasCustomName());
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private static String containerAccessDisplayLabel(
            ServerPlayer player, BlockPos pos, String recentLabel) {
        try {
            BlockEntity blockEntity = player.level().getBlockEntity(pos);
            if (blockEntity != null && blockEntity.getClass().getName().equals(VISUAL_WORKBENCH_TABLE)) {
                return physicalContainerLabel(player, pos, recentLabel);
            }
            if (blockEntity instanceof MenuProvider provider) {
                var title = provider.getDisplayName();
                String customOrMenuName = title.getString();
                // A title whose key has no translation is no name: the block's own name is used.
                if (customOrMenuName != null && !customOrMenuName.isBlank() && DisplayNameResolver.hasText(title)) {
                    return DisplayNameResolver.storedTitle(customOrMenuName, () -> physicalContainerLabel(player, pos, null));
                }
            }
        } catch (RuntimeException ignored) {}
        if (recentLabel != null && !recentLabel.isBlank()) return recentLabel;
        return physicalContainerLabel(player, pos, null);
    }

    private static String physicalContainerLabel(ServerPlayer player, BlockPos pos, String recentLabel) {
        try {
            if (pos != null) {
                // Prefer the precise block-item name. MenuProvider titles are often
                // intentionally generic (for example simply "Chest").
                Block block = player.level().getBlockState(pos).getBlock();
                String blockName = blockDisplayName(block);
                if (blockName != null && !blockName.isBlank()) return blockName;

                BlockEntity blockEntity = player.level().getBlockEntity(pos);
                if (blockEntity instanceof MenuProvider provider) {
                    String name = provider.getDisplayName().getString();
                    if (name != null && !name.isBlank()) return name;
                }
            }
        } catch (Throwable ignored) {}

        if (recentLabel != null && !recentLabel.isBlank()) return recentLabel;
        return "Container";
    }

    private static String blockDisplayName(Block block) {
        return DisplayNameResolver.blockDisplayName(block);
    }

    static Snapshot snapshotItems(
            int size, IntFunction<ItemStack> itemReader, Supplier<ItemStack> carriedReader) {
        Map<InventoryItemIdentity, Long> totals = new HashMap<>();
        try {
            for (int i = 0; i < size; i++) {
                add(totals, itemReader.apply(i));
            }
            // Cursor/carried item remains in the player's possession while dragging.
            if (carriedReader != null) add(totals, carriedReader.get());
            return Snapshot.complete(totals);
        } catch (Throwable ignored) {
            return Snapshot.invalid();
        }
    }

    private static void invalidateSession(ServerPlayer player, Session session, String phase) {
        if (session.isSecurityCraftScanner()) {
            RecordingGaps.drop(adapterKey(session.adapter), RecordingGaps.Gap.ACTION_CONTEXT_CHANGED, "scanner-backing");
        }
        clearActiveAuthoritativeForSession(session);
        session.clearActionState();
        SESSIONS.remove(player.getUUID(), session);
        session.invalidatedWithWarning = true;
        logInvalidSession(player, phase);
    }

    private static void logInvalidSession(ServerPlayer player, String phase) {
        LOGGER.warn("Container tracking for {} stopped because a complete {} snapshot "
                        + "could not be obtained; no transaction was attributed",
                EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64),
                EventTrailDiagnostics.sanitizeLogValue(phase, 48));
    }

    private static void add(Map<InventoryItemIdentity, Long> totals, ItemStack stack) {
        if (stack == null || stack.isEmpty() || stack.getCount() <= 0) return;

        int count = stack.getCount();
        totals.merge(InventoryItemIdentity.of(stack), (long) count, Long::sum);
    }

    /**
     * A2-44 (n6-2): publishes one container action (every transfer of one menu action, or the one close-retention
     * withdrawal) as one group through the storage's all-or-none admission, so it is stored whole or not at all.
     * Every adapter call (provider id, target) already happened while the evidence was built. A failure while the
     * rows are prepared discards the whole action with a WARN here (rate-limited: at most one a minute, with the
     * count suppressed since; stack trace at DEBUG). An action above
     * {@link ActionRecordBatch#MAX_ROWS_PER_ACTION} rows and a failing sink are refused whole and warned
     * (rate-limited) by {@link ActionRecordBatch}; a storage refusal is warned by the storage.
     */
    private static void publishTransfers(ServerPlayer player, List<InventoryTransactionEvidence> transfers) {
        if (transfers.isEmpty()) return;
        try {
            publishAction(
                    transfers,
                    shouldTrackContainerActor(EventTrailEventHandler.isFakePlayer(player)),
                    io.github.betapetey.eventtrail.inventory.core.ContainerTransactionRecordingPolicy::enabled,
                    EventTrailManager.getInstance().canAcceptAuditWrite(),
                    EventTrailManager.getInstance()::tryLogAll);
        } catch (Throwable t) {
            String actor = EventTrailDiagnostics.sanitizeLogValue(player.getName().getString(), 64);
            ACTION_NOT_RECORDED.acquire().ifPresent(emission -> LOGGER.warn(
                    "EventTrail did not record a container action of {} transfer(s) for {}: preparing its rows "
                            + "failed ({}); the whole action was discarded and none of its rows was written "
                            + "(stack trace at DEBUG); suppressed {} such failure(s) since the last warning",
                    transfers.size(), actor, EventTrailDiagnostics.safeFailureSummary(t),
                    emission.suppressedSinceLastEmission()));
            LOGGER.debug("Container action rows for {} could not be prepared", actor, t);
        }
    }

    /**
     * A2-44 (n6-2): builds every row of one container action, then hands them to {@code sink} once, as one group,
     * through {@link ActionRecordBatch}. The tracking policy applies per transfer before any row is built: an
     * untracked actor (a fake player) records nothing, and a transfer whose direction is not recorded is skipped
     * while the action's other transfers are still published. Rows keep the transfers' order, each transfer's
     * chunk rows in place. If a kept transfer cannot be built (for example a target without an access position),
     * the exception propagates and nothing is handed to {@code sink}. An action above
     * {@link ActionRecordBatch#MAX_ROWS_PER_ACTION} rows is refused whole before {@code sink} is called. Public only
     * for the writer's group tests.
     *
     * @return whether storage took the whole action; true, without calling {@code sink}, when the policy skipped
     *         every transfer
     */
    public static boolean publishAction(
            List<InventoryTransactionEvidence> transfers,
            boolean trackActor,
            Predicate<TransactionDirection> directionRecorded,
            boolean captureFullMetadata,
            Predicate<List<AuditRecord>> sink) {
        Objects.requireNonNull(transfers, "transfers");
        Objects.requireNonNull(directionRecorded, "directionRecorded");
        Objects.requireNonNull(sink, "sink");
        if (!trackActor) return true;
        return ActionRecordBatch.collect(sink, action -> {
            for (InventoryTransactionEvidence transfer : transfers) {
                if (!directionRecorded.test(transfer.direction())) continue;
                action.addAll(InventoryTransactionNormalizer.toAuditRecords(transfer, captureFullMetadata));
            }
        });
    }

    /**
     * The player's last interaction target. The own-slot "opened" line (Owner decision A, 11-14) adds the click's server
     * {@code tick}, the clicked {@code blockId} ({@code null} for an entity interaction, {@link #CLICK_UNREAD} when it
     * could not be read), {@code itemMayOpen} (an item use or a later click could open the next screen instead of
     * the block) and, r5 (Advisor M-1), {@code armed} (the block's own use started for this click, or the clicker is
     * a spectator; a click that is not armed never proves a screen). The four-value form is a target that never
     * proves an own-slot screen.
     */
    record RecentTarget(ResourceKey<Level> dimension, BlockPos pos, String label, long whenMs,
            long tick, String blockId, boolean itemMayOpen, boolean armed, EntityInteraction entityInteraction,
            InputTick blockInput, BlockEntity boundingPart) {
        static final long NO_TICK = Long.MIN_VALUE;
        static final String CLICK_UNREAD = "?";

        RecentTarget(ResourceKey<Level> dimension, BlockPos pos, String label, long whenMs) {
            this(dimension, pos, label, whenMs, NO_TICK, null, true, false);
        }

        RecentTarget(ResourceKey<Level> dimension, BlockPos pos, String label, long whenMs,
                long tick, String blockId, boolean itemMayOpen, boolean armed) {
            this(dimension, pos, label, whenMs, tick, blockId, itemMayOpen, armed, null);
        }

        RecentTarget(ResourceKey<Level> dimension, BlockPos pos, String label, long whenMs,
                long tick, String blockId, boolean itemMayOpen, boolean armed, EntityInteraction entityInteraction) {
            this(dimension, pos, label, whenMs, tick, blockId, itemMayOpen, armed, entityInteraction, null);
        }

        RecentTarget(ResourceKey<Level> dimension, BlockPos pos, String label, long whenMs,
                long tick, String blockId, boolean itemMayOpen, boolean armed, EntityInteraction entityInteraction,
                InputTick blockInput) {
            this(dimension, pos, label, whenMs, tick, blockId, itemMayOpen, armed, entityInteraction, blockInput, null);
        }

        RecentTarget afterItemUse() {
            return itemMayOpen ? this : new RecentTarget(
                    dimension, pos, label, whenMs, tick, blockId, true, armed, entityInteraction, blockInput);
        }

        /** r4 (re-check NIT-A): a click whose mark failed; it never proves a screen (CHECK_FAILED), the target stays. */
        RecentTarget unreadable() {
            return new RecentTarget(dimension, pos, label, whenMs, NO_TICK, blockId, true, armed, entityInteraction);
        }

        /**
         * r5 (Advisor M-1): this click armed by the start of the block's own use at {@code usePos} in {@code useDimension}
         * on server tick {@code useTick}; unchanged unless that is this block click's position, dimension and own tick.
         * A mark already set stays set.
         */
        RecentTarget armedBy(ResourceKey<Level> useDimension, BlockPos usePos, long useTick) {
            if (armed || blockId == null || tick == NO_TICK || useTick != tick
                    || !dimension.equals(useDimension) || !pos.equals(usePos)) {
                return this;
            }
            return new RecentTarget(dimension, pos, label, whenMs, tick, blockId, itemMayOpen, true,
                    entityInteraction, blockInput, boundingPart);
        }

        /** The block's own use is over: this click proves no later screen. Everything else about it stays. */
        RecentTarget disarmed() {
            return !armed ? this : new RecentTarget(dimension, pos, label, whenMs, tick, blockId, itemMayOpen, false,
                    entityInteraction, blockInput, boundingPart);
        }
    }

    record EntityInteraction(Entity entity, UUID uuid, Level level) {}

    static final class Snapshot {
        private final Map<InventoryItemIdentity, Long> totals;
        private final boolean complete;

        private Snapshot(Map<InventoryItemIdentity, Long> totals, boolean complete) {
            this.totals = totals;
            this.complete = complete;
        }

        private static Snapshot complete(Map<InventoryItemIdentity, Long> totals) {
            return new Snapshot(Map.copyOf(totals), true);
        }

        private static Snapshot invalid() {
            return new Snapshot(Map.of(), false);
        }

        boolean isComplete() {
            return complete;
        }

        int distinctItemCount() {
            return totals.size();
        }
    }

    private record CapturedActionState(
            PhysicalInventoryActionCorrelator.Snapshot custody,
            BoundedMenuInventoryView.Capture device,
            List<HeldBackingStacks.Pin> held) {
        private CapturedActionState withDevice(BoundedMenuInventoryView.Capture counted) {
            return new CapturedActionState(new PhysicalInventoryActionCorrelator.Snapshot(
                    counted.totals(), custody.player(), custody.cursor()), counted, held);
        }
    }

    // A command that ran and finished between two drag packets is not part of the drag, even when it changed the held
    // item (Owner 8:30 AM 12-20: "an insert is an insert, even mid-drag"): the receipt is built from the slots and
    // cursor as they are when the end packet arrives, and only the end click's own before/after change is credited.
    // A command inside any one packet is refused by commandTaintedStorageTransfer.
    private record ScannerDrag(ScannerDragState state) {
        private boolean matches(ScannerDragState current) {
            return state.equals(current);
        }
    }

    // The server hook has the clicked index and ClickType. Read the pinned vanilla state to distinguish start,
    // selection and completion without calling any menu mutation or treating the outside index as a device cell.
    private record ScannerDragState(int status, int type, Set<Slot> slots) {
        private static final String UNAVAILABLE = "scanner drags cannot be attributed";
        private static final Field STATUS = dragField("quickcraftStatus");
        private static final Field TYPE = dragField("quickcraftType");
        private static final Field SLOTS = dragField("quickcraftSlots");

        private static Field dragField(String name) {
            return openWrapperField(AbstractContainerMenu.class, name, UNAVAILABLE, LOGGER::warn);
        }

        private static ScannerDragState read(AbstractContainerMenu menu) {
            if (STATUS == null || TYPE == null || SLOTS == null) return null;
            try {
                if (!(SLOTS.get(menu) instanceof Set<?> selected) || selected.size() > menu.slots.size()) return null;
                Set<Slot> slots = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Object cell : selected) {
                    if (!(cell instanceof Slot slot)) return null;
                    slots.add(slot);
                }
                return new ScannerDragState(STATUS.getInt(menu), TYPE.getInt(menu), slots);
            } catch (IllegalAccessException unavailable) {
                return null;
            }
        }

        private boolean collecting() {
            return status == AbstractContainerMenu.QUICKCRAFT_HEADER_CONTINUE;
        }

        private boolean idle() {
            return status == AbstractContainerMenu.QUICKCRAFT_HEADER_START && slots.isEmpty();
        }
    }

    private record ScannerDragReceipt(ItemStack carried, List<ItemStack> stacks) {
        private static ScannerDragReceipt expected(AbstractContainerMenu menu, ScannerDragState drag, Player player) {
            ItemStack carried = menu.getCarried();
            int selected = drag.slots().size();
            if (carried.isEmpty() || selected == 0
                    || (drag.type() != AbstractContainerMenu.QUICKCRAFT_TYPE_CLONE && carried.getCount() < selected)) {
                return null;
            }
            // Vanilla delegates a one-cell finish to PICKUP. Clone has no pickup button in that branch.
            if (selected == 1 && drag.type() == AbstractContainerMenu.QUICKCRAFT_TYPE_CLONE) return null;
            int perSlot = AbstractContainerMenu.getQuickCraftPlaceCount(drag.slots(), drag.type(), carried);
            int remaining = carried.getCount();
            ItemStack swappedOut = null;
            List<ItemStack> expected = new ArrayList<>(menu.slots.size());
            for (Slot slot : menu.slots) {
                ItemStack original = slot.getItem();
                if (!drag.slots().contains(slot)) {
                    expected.add(original.copy());
                    continue;
                }
                if (!AbstractContainerMenu.canItemQuickReplace(slot, carried, true)
                        || !slot.mayPlace(carried) || !menu.canDragTo(slot)) {
                    // A selected cell that another player or a command filled or changed before the end packet is
                    // read as it is now. Vanilla skips it, so it is expected to keep exactly what is in it. A
                    // one-cell finish is a plain click instead, which swaps a different item onto the cursor.
                    if (selected == 1 && !original.isEmpty() && !ItemStack.isSameItemSameComponents(original, carried)
                            && slot.mayPickup(player) && slot.mayPlace(carried)
                            && carried.getCount() <= slot.getMaxStackSize(carried)) {
                        swappedOut = original.copy();
                        expected.add(carried.copy());
                    } else {
                        expected.add(original.copy());
                    }
                    continue;
                }
                int limit = Math.min(carried.getMaxStackSize(), slot.getMaxStackSize(carried));
                int added = Math.min(perSlot, limit - original.getCount());
                if (added < 0) return null;
                expected.add(carried.copyWithCount(original.getCount() + added));
                remaining -= added;
            }
            if (swappedOut != null) return new ScannerDragReceipt(swappedOut, expected);
            return remaining < 0 ? null : new ScannerDragReceipt(carried.copyWithCount(remaining), expected);
        }

        private boolean matches(AbstractContainerMenu menu) {
            if (!ItemStack.matches(carried, menu.getCarried()) || stacks.size() != menu.slots.size()) return false;
            for (int i = 0; i < stacks.size(); i++) {
                if (!ItemStack.matches(stacks.get(i), menu.getSlot(i).getItem())) return false;
            }
            return true;
        }
    }

    static boolean sameBackingTarget(ContainerTarget expected, ContainerTarget current) {
        if (expected == null || current == null || !expected.stableContextKey().equals(current.stableContextKey())
                || expected.backingContextKind() != current.backingContextKind()
                || expected.accessKind() != current.accessKind()) return false;
        // Portable access follows the actor; a placed backing cannot silently relocate.
        return expected.accessKind() == io.github.betapetey.eventtrail.inventory.core.AccessKind.PORTABLE_MENU
                || (expected.backingContextKind() == BackingContextKind.MOVING_STORE
                    && expected.dimensionId().equals(current.dimensionId()))
                || (expected.dimensionId().equals(current.dimensionId())
                && Objects.equals(expected.x(), current.x()) && Objects.equals(expected.y(), current.y())
                && Objects.equals(expected.z(), current.z()));
    }

    static boolean sameBackingTarget(ContainerTarget expected, ContainerTarget current, MenuTransactionAdapter adapter) {
        if (adapter != null && adapter.usesMovingBackingTarget()) {
            return expected != null && current != null
                    && isMovingBackingTarget(adapter, expected, expected.dimensionId())
                    && isMovingBackingTarget(adapter, current, expected.dimensionId())
                    && expected.backingContextKind() == current.backingContextKind()
                    && expected.stableContextKey().equals(current.stableContextKey());
        }
        return sameBackingTarget(expected, current);
    }

    static ContainerTarget currentPortableAccess(ContainerTarget target, String dimension, BlockPos position) {
        if (target.accessKind() != io.github.betapetey.eventtrail.inventory.core.AccessKind.PORTABLE_MENU) return target;
        return new ContainerTarget(dimension, position.getX(), position.getY(), position.getZ(), target.label(),
                target.accessKind(), target.backingContextKind(), target.stableContextKey());
    }

    private record ChestCommandContext(long entryCount, boolean activeAtCapture) {
        boolean tainted() {
            return activeAtCapture || CommandEntryCount.count() != entryCount || CommandPresence.inCommand();
        }
    }

    /**
     * One creative release on the native chest menu. The actual setter calls identify selected, accepted slots.
     * Matching every chest cell to those calls excludes incidental changes even when the item identities are equal.
     */
    private static final class CreativeChestDrag {
        private final ServerPlayer player;
        private final Session session;
        private final int button;
        private final InventoryItemIdentity item;
        private final long carriedCount;
        private final boolean creativeAtCapture;
        private final Map<Integer, DragWrite> chestWrites = new HashMap<>();
        private final Map<Integer, DragWrite> playerWrites = new HashMap<>();
        private boolean nativeCommit;
        private boolean cancelledRelease;
        private boolean writing;
        private boolean invalid;
        private boolean finished;

        private CreativeChestDrag(ServerPlayer player, Session session, int button,
                Map.Entry<InventoryItemIdentity, Long> carried) {
            this.player = player;
            this.session = session;
            this.button = button;
            this.item = carried.getKey();
            this.carriedCount = carried.getValue();
            this.creativeAtCapture = player.hasInfiniteMaterials();
        }

        private Runnable beforeWrite(Slot slot, ItemStack proposed) {
            if (invalid) return null;
            Container container = slot.container;
            boolean chest = container == session.physicalContainer;
            int index = slot.getSlotIndex();
            if (writing || (!chest && container != player.getInventory())
                    || slot.index < 0 || slot.index >= session.menu.slots.size()
                    || session.menu.getSlot(slot.index) != slot
                    || index < 0 || index >= container.getContainerSize()) {
                invalid = true;
                return null;
            }
            DragStack before = DragStack.capture(container.getItem(index));
            DragStack expected = DragStack.capture(proposed);
            if ((before.count() != 0 && !item.equals(before.item())) || !item.equals(expected.item())
                    || expected.count() < before.count()) {
                invalid = true;
                return null;
            }
            Map<Integer, DragWrite> writes = chest ? chestWrites : playerWrites;
            if (writes.putIfAbsent(index, new DragWrite(before, expected)) != null) {
                invalid = true;
                return null;
            }
            writing = true;
            return () -> {
                try {
                    if (!expected.equals(DragStack.capture(container.getItem(index)))) invalid = true;
                } catch (Throwable failure) {
                    invalid = true;
                } finally {
                    writing = false;
                }
            };
        }

        private PhysicalInventoryActionCorrelator.Result reconcile(
                ActionToken token, CapturedActionState after, PhysicalInventoryActionCorrelator.Result ordinary,
                boolean handledOverride) {
            var rejected = new PhysicalInventoryActionCorrelator.Result(false, List.of(), Optional.empty(),
                    PhysicalInventoryActionCorrelator.FailureReason.AMBIGUOUS_CUSTODY_FLOW);
            if (cancelledRelease) {
                // A release that vanilla discarded can be a no-op. Its bracket cannot prove unrelated movement.
                return !invalid && !handledOverride && token.before.custody().equals(after.custody())
                        && token.before.device().slots().equals(after.device().slots()) ? ordinary : rejected;
            }
            if (invalid || writing || handledOverride || token.chestCommandTainted()
                    || !creativeAtCapture || !player.hasInfiniteMaterials()
                    || player.isSpectator() || EventTrailEventHandler.isFakePlayer(player)
                    || (!ordinary.accepted() && ordinary.failureReason()
                            != PhysicalInventoryActionCorrelator.FailureReason.NON_CONSERVING_ACTION)) {
                return ordinary.accepted() ? rejected : ordinary;
            }
            List<BoundedMenuInventoryView.CapturedSlot> beforeSlots = token.before.device().slots();
            List<BoundedMenuInventoryView.CapturedSlot> afterSlots = after.device().slots();
            if (beforeSlots.size() != afterSlots.size()
                    || beforeSlots.size() != session.physicalContainer.getContainerSize()) return rejected;

            long chestIncrease = 0L;
            int matchedWrites = 0;
            for (int i = 0; i < beforeSlots.size(); i++) {
                var before = beforeSlots.get(i);
                var committed = afterSlots.get(i);
                DragWrite write = chestWrites.get(before.backingSlotIndex());
                if (write == null) {
                    if (!before.equals(committed)) return rejected;
                    continue;
                }
                if (before.backingSlotIndex() != committed.backingSlotIndex() || before.role() != InventorySlotRole.STORAGE
                        || committed.role() != InventorySlotRole.STORAGE || !write.before().matches(before)
                        || !write.committed().matches(committed)) return rejected;
                matchedWrites++;
                chestIncrease += write.increase();
            }
            if (matchedWrites != chestWrites.size()) return rejected;

            long playerIncrease = playerWrites.values().stream().mapToLong(DragWrite::increase).sum();
            Map<InventoryItemIdentity, Long> expectedPlayer = new HashMap<>(token.before.custody().player());
            if (playerIncrease > 0L) expectedPlayer.merge(item, playerIncrease, Long::sum);
            long remaining = carriedCount - chestIncrease - playerIncrease;
            Map<InventoryItemIdentity, Long> expectedCursor = remaining > 0L ? Map.of(item, remaining) : Map.of();
            if (!expectedPlayer.equals(after.custody().player()) || !expectedCursor.equals(after.custody().cursor())) {
                return rejected;
            }

            // A conserving release may return a live take to the chest or settle it into personal slots.
            // Keep the correlator's actual transfer and remaining escrow for ordinary role reconciliation.
            if (ordinary.accepted()) return ordinary;
            if (session.cursorEscrow.isPresent() || token.priorRoleEscrow.isPresent()) return ordinary;

            List<PhysicalInventoryActionCorrelator.Transfer> transfers = chestIncrease == 0L ? List.of()
                    : List.of(new PhysicalInventoryActionCorrelator.Transfer(
                            TransactionDirection.DEPOSIT, item, chestIncrease));
            return new PhysicalInventoryActionCorrelator.Result(true, transfers, Optional.empty(),
                    PhysicalInventoryActionCorrelator.FailureReason.NONE);
        }
    }

    private record DragStack(InventoryItemIdentity item, int count) {
        private static DragStack capture(ItemStack stack) {
            return stack.isEmpty() ? new DragStack(null, 0)
                    : new DragStack(InventoryItemIdentity.of(stack), stack.getCount());
        }

        private boolean matches(BoundedMenuInventoryView.CapturedSlot slot) {
            return count == slot.count() && Objects.equals(item, slot.item().orElse(null));
        }
    }

    private record DragWrite(DragStack before, DragStack committed) {
        private long increase() { return (long) committed.count() - before.count(); }
    }

    /** Opaque pre-action token carried only across the single wrapped menu call. */
    public static final class ActionToken {
        private final UUID playerId;
        private final ServerPlayer player;
        private final Session session;
        private final AbstractContainerMenu actionMenu;
        private final long proofSessionId;
        private final long actionSequence;
        private CapturedActionState before;
        private final ItemClickOverrideProof.StashSlot stashSlot;
        private final ClickType clickType;
        private final InventorySlotRole clickedRole;
        /** GF-NESTED: the clicked menu slot index (-1 for an authoritative action), matched against the proof's slot. */
        private final int clickedSlotIndex;
        private final Optional<PhysicalInventoryRoleResolver.RoleEscrow> priorRoleEscrow;
        private final AuthoritativeTransactionCollector authoritativeCollector;
        private final ContainerTarget authoritativeTarget;
        private final ContainerTarget physicalTarget;
        private final Optional<BooleanSupplier> actionGuard;
        private final Optional<Supplier<Optional<MenuTransactionAdapter.StackTransition>>> stackTransition;
        /** GF-QUICKMOVE: per exact item, the device roles with a slot that accepted it before the click. */
        private final Map<InventoryItemIdentity, Set<InventorySlotRole>> beforeAcceptingDepositRoles;
        /** AE2's cells answer mayPickup by what they still hold: the device roles that could be taken from before. */
        private final Set<InventorySlotRole> beforeExtractableRoles;
        /** For a screen's own packet: what the machine held besides items, and what the packet threw out. */
        private Map<Object, Long> fluidsBefore;
        /** For a screen that changes items as they are laid down: its cells beside the block's own before the action. */
        private BesideCells besideBefore;
        /** The storage cell in a Cell Workbench before the action, as it would be without its filters. */
        private ItemStack withoutFiltersBefore;
        /** For an exact action: set by the first fluid its storage was asked about. */
        private Pour pour;
        /** For an exact action: the screen's own cells and the player's items before it. */
        private OwnCellsClick ownCells;
        private final boolean handWasEmpty;
        private final List<ItemStack> tossed = new ArrayList<>();
        /** What the filter cells held before the click; null when they could not be read. */
        private final Map<InventoryItemIdentity, Long> filterCells;
        private final List<GuessedOutput> guessedOutputs;
        /** Null unless the click could take from a declared Crafting or Repair result. */
        private final MenuResultProbe resultProbe;
        private final ItemStack draconiumShiftSource;
        private final ScannerDragState scannerDragState;
        private final ScannerDragReceipt scannerDragReceipt;
        /** Set while a key is pressed over a real cell that holds the same item as the key's own cell. */
        private KeySwap keySwap;
        /** The clicked cell, once that press is proven to have traded the two stacks. */
        private Slot tradedCell;
        private NeoForgeItemDropAuditBridge.CannonBoatThrow cannonBoatThrow;
        private int cannonBoatThrowButton;
        private boolean cannonBoatClickEnded;
        private final ChestCommandContext chestCommand;
        private final CreativeChestDrag creativeDrag;
        private boolean authoritativeOverflowReported;
        /**
         * GF-WARNINGS r3 (MINOR-3): the thread that made this token and what it had counted then, read again by
         * {@link #menuActionFailed} so an action already counted by an adapter failure or a recording gap is not
         * counted a second time. r4 (review-02 MINOR-A): the mark is the one of the session adapter's key only (the
         * unkeyed slot for EventTrail's own vanilla adapters), so a count for another key or fact never hides it.
         */
        private final Thread madeOn = Thread.currentThread();
        private final AdapterKey countedKey;
        private final long countedMark;
        private final long guardFailureMark = GuardedMenuAdapter.failuresOnThisThread();
        private final long commandEntriesMark = CommandEntryCount.count();
        private final boolean commandSensitiveStorage;
        private final boolean storageCommandAtCapture;
        private final boolean commandAtCapture;
        private final boolean commandActiveAtCapture;
        private final boolean poweredSawCommandAtEntry;

        private ActionToken(
                ServerPlayer player,
                Session session,
                long actionSequence,
                AbstractContainerMenu menu,
                CapturedActionState before,
                ClickType clickType,
                InventorySlotRole clickedRole,
                int clickedSlotIndex,
                Optional<PhysicalInventoryRoleResolver.RoleEscrow> priorRoleEscrow,
                ContainerTarget physicalTarget,
                Optional<BooleanSupplier> actionGuard,
                Optional<Supplier<Optional<MenuTransactionAdapter.StackTransition>>> stackTransition,
                Map<InventoryItemIdentity, Set<InventorySlotRole>> beforeAcceptingDepositRoles,
                Map<InventoryItemIdentity, Long> filterCells,
                List<GuessedOutput> guessedOutputs,
                MenuResultProbe resultProbe,
                ChestCommandContext chestCommand,
                CreativeChestDrag creativeDrag) {
            this.playerId = player.getUUID();
            this.player = player;
            this.session = session;
            this.actionMenu = menu;
            this.proofSessionId = session == null ? NEXT_SESSION_ID.incrementAndGet() : session.sessionId;
            this.actionSequence = actionSequence;
            this.before = before;
            this.poweredSawCommandAtEntry = session != null && session.poweredFramingSaw && CommandPresence.inCommand();
            this.stashSlot = clickType == ClickType.PICKUP
                    ? ItemClickOverrideProof.StashSlot.capture(player, menu, clickedSlotIndex) : null;
            this.clickType = Objects.requireNonNull(clickType, "clickType");
            this.clickedRole = Objects.requireNonNull(clickedRole, "clickedRole");
            this.clickedSlotIndex = clickedSlotIndex;
            this.priorRoleEscrow = Objects.requireNonNull(priorRoleEscrow, "priorRoleEscrow");
            this.authoritativeCollector = null;
            this.authoritativeTarget = null;
            this.physicalTarget = Objects.requireNonNull(physicalTarget, "physicalTarget");
            this.actionGuard = Objects.requireNonNull(actionGuard, "actionGuard");
            this.stackTransition = Objects.requireNonNull(stackTransition, "stackTransition");
            this.beforeAcceptingDepositRoles = Objects.requireNonNull(
                    beforeAcceptingDepositRoles, "beforeAcceptingDepositRoles");
            this.beforeExtractableRoles = session != null && session.isAe2Machine()
                    ? session.extractableRoles(player) : Set.of();
            this.filterCells = filterCells;
            this.guessedOutputs = guessedOutputs;
            this.resultProbe = resultProbe;
            this.handWasEmpty = false;
            // A stash click in the player's own inventory has no session.
            this.draconiumShiftSource = session != null && session.isDraconiumChest()
                    && clickType == ClickType.QUICK_MOVE && clickedRole == InventorySlotRole.PLAYER
                    ? session.menu.getSlot(clickedSlotIndex).getItem().copy() : ItemStack.EMPTY;
            this.scannerDragState = session != null && clickType == ClickType.QUICK_CRAFT && session.isSecurityCraftScanner()
                    ? ScannerDragState.read(session.menu) : null;
            this.scannerDragReceipt = clickedSlotIndex == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE
                    && scannerDragState != null && scannerDragState.collecting() && session.scannerDrag != null
                    && session.scannerDrag.matches(scannerDragState)
                    && !CommandPresence.inCommand()
                    ? ScannerDragReceipt.expected(session.menu, scannerDragState, player) : null;
            // Physical stores with command custody gates, plus SecurityCraft held items.
            this.commandSensitiveStorage = session != null
                    && (session.guardsPhysicalMenuCommandCredit() || session.isSecurityCraftHeldItem());
            this.storageCommandAtCapture = commandSensitiveStorage && CommandPresence.inCommand();
            this.commandAtCapture = CommandPresence.inCommand();
            this.commandActiveAtCapture = session != null && WholeMenuPhysicalTargetResolver.isCookingPotMenu(session.menu)
                    && CommandPresence.inCommand();
            this.chestCommand = chestCommand;
            this.creativeDrag = creativeDrag;
            this.countedKey = sessionKey(session);
            this.countedMark = AdapterFailSafe.countedOnThisThread(countedKey);
        }

        private ActionToken(
                ServerPlayer player,
                Session session,
                long actionSequence,
                ContainerTarget authoritativeTarget) {
            this.player = Objects.requireNonNull(player, "player");
            this.playerId = player.getUUID();
            this.session = Objects.requireNonNull(session, "session");
            this.actionMenu = session.menu;
            this.proofSessionId = session.sessionId;
            this.actionSequence = actionSequence;
            this.before = null;
            this.poweredSawCommandAtEntry = false;
            this.stashSlot = null;
            this.clickType = null;
            this.clickedRole = null;
            this.clickedSlotIndex = -1;
            this.priorRoleEscrow = Optional.empty();
            this.authoritativeCollector = new AuthoritativeTransactionCollector();
            this.authoritativeTarget = Objects.requireNonNull(
                    authoritativeTarget, "authoritativeTarget");
            this.physicalTarget = null;
            this.actionGuard = Optional.empty();
            this.stackTransition = Optional.empty();
            this.beforeAcceptingDepositRoles = Map.of();
            this.beforeExtractableRoles = Set.of();
            this.filterCells = Map.of();
            this.guessedOutputs = List.of();
            this.resultProbe = null;
            ItemStack carried = session.menu.getCarried();
            this.handWasEmpty = carried != null && carried.isEmpty();
            this.draconiumShiftSource = ItemStack.EMPTY;
            this.scannerDragState = null;
            this.scannerDragReceipt = null;
            this.commandSensitiveStorage = false;
            this.storageCommandAtCapture = false;
            this.commandAtCapture = false;
            this.commandActiveAtCapture = false;
            this.chestCommand = null;
            this.creativeDrag = null;
            this.countedKey = sessionKey(session);
            this.countedMark = AdapterFailSafe.countedOnThisThread(countedKey);
        }

        private Optional<NeoForgeItemDropAuditBridge.CannonBoatToss> endCannonBoatThrow(boolean succeeded) {
            var proof = cannonBoatThrow;
            cannonBoatThrow = null;
            if (isCannonBoatThrow() || keySwap != null) cannonBoatClickEnded = true;
            return NeoForgeItemDropAuditBridge.finishCannonBoatThrow(proof, succeeded);
        }

        private boolean isCannonBoatThrow() {
            return clickType == ClickType.THROW && clickedSlotIndex >= 0 && clickedSlotIndex < 2
                    && clickedRole.isRealDeviceCustody() && session.isCannonBoat();
        }

        /** Only a middle-drag's own release: its stacks come from nowhere, so a command inside it could have made them. */
        private boolean chestCommandTainted() {
            return creativeDrag != null && creativeDrag.nativeCommit && chestCommand.tainted();
        }

        private boolean commandTaintedStorageTransfer() {
            return commandSensitiveStorage && (storageCommandAtCapture
                    || CommandEntryCount.count() != commandEntriesMark || CommandPresence.inCommand());
        }

        /** The exact owned cell of this still-open AE2 machine THROW, for the native discard bracket. */
        public Optional<MenuSlotAccess> machineThrowCell(
                ServerPlayer actor, AbstractContainerMenu menu, int menuSlot) {
            if (player != actor || session.menu != menu || player.containerMenu != menu || menuSlot != clickedSlotIndex
                    || !session.actionInProgress || session.actionSequence != actionSequence
                    || SESSIONS.get(playerId) != session) return Optional.empty();
            return machineThrowCell();
        }

        private Optional<MenuSlotAccess> machineThrowCell() {
            if (!session.isAe2Machine() || !clickedRole.isRealDeviceCustody()
                    || clickType != ClickType.THROW || clickedSlotIndex < 0) return Optional.empty();
            var declared = session.physicalBacking.slots().get(clickedSlotIndex);
            return declared.slot() == session.menu.getSlot(clickedSlotIndex) ? declared.access() : Optional.empty();
        }

        /**
         * A command inside a click in the screen of a generator, an Induction Matrix, a Dynamic Tank or one of the
         * machines known by their cells, in a Digital Miner's opened through a side block, or in that of a Personal Chest
         * or Barrel in the hand.
         */
        private boolean generatorCommandTainted() {
            return commandDuringAction()
                    && (session.digitalMinerBoundingUse || session.isMekanismGeneratorOrStructureMenu()
                            || session.adapter == HELD_ITEM && HeldItemHandlerMenuAdapter.isMekanismChestMenu(session.menu));
        }

        private boolean commandDuringAction() {
            return commandAtCapture || CommandEntryCount.count() != commandEntriesMark || CommandPresence.inCommand();
        }

        /** r4: the fail-safe key of {@code session}'s adapter, or null (vanilla adapters, or no session). */
        private static AdapterKey sessionKey(Session session) {
            return session == null ? null : adapterKey(session.adapter);
        }

        private static ActionToken authoritative(
                ServerPlayer player,
                Session session,
                long actionSequence,
                ContainerTarget target) {
            return new ActionToken(player, session, actionSequence, target);
        }

        private boolean authoritative() {
            return authoritativeCollector != null;
        }

        private void abortAuthoritative() {
            if (authoritativeCollector != null) authoritativeCollector.abort();
        }
    }

    private static final class Session {
        private final long sessionId;
        private final AbstractContainerMenu menu;
        private final ContainerTarget target;
        private final Container physicalContainer;
        private final BoundedMenuInventoryView deviceView;
        private final MenuPhysicalBacking physicalBacking;
        private final PhysicalContainerLocationBinding physicalLocation;
        private final boolean poweredFramingSaw;
        private final ObservationStrategy strategy;
        private final MenuTransactionAdapter adapter;
        private ServerPlayer heldAccessOpener;
        private boolean digitalMinerBoundingUse;
        private HeldItemHandlerMenuAdapter.HeldAccess heldAccess;
        private boolean actionInProgress;
        /** The open action, while it is one of this screen's own packets rather than a click. */
        private ActionToken screenPacket;
        private ScannerDrag scannerDrag;
        private CreativeChestDrag creativeChestDrag;
        private Optional<PhysicalInventoryActionCorrelator.CursorEscrow> cursorEscrow =
                Optional.empty();
        private Optional<PhysicalInventoryRoleResolver.RoleEscrow> cursorRoleEscrow =
                Optional.empty();
        private Map<InventoryItemIdentity, Long> lastPlayerTotals;
        /** The whole cursor after the last proven click, the player's own items included. Read only with a held take. */
        private Map<InventoryItemIdentity, Long> lastCursorTotals;
        /** The store as the last proven click found it. Read only with a held take. */
        private ContainerTarget lastClickTarget;
        private long robitCraftedCursorQuantity;
        private List<HeldBackingStacks.Pin> lastCloseHeldPins = List.of();
        private RobitInputClose robitInputClose;
        /** Set only for an Autocrafter Manager: each cell belongs to its own block. */
        private AutocrafterPatternMoves patternMoves;
        private long reconciledRobitDropAction;
        /**
         * R2-menu (review-01 MAJOR-1): an action of this session was not recorded and its cursor evidence was cleared
         * while device items may be on the cursor. Set at every exit that keeps the session after such a skip, at the
         * counted not-ready skip, and at open when the cursor already holds items (r3); cleared by a click that starts
         * with an empty cursor. Never cleared by {@link #clearActionState()}.
         */
        private boolean cursorProvenanceLost;
        /** A command ran inside a click that built up the held take. Dropping it outside the window writes no row. */
        private boolean heldTakeCommandTainted;
        /** A command ran in a click that changed how much of the held take is owed to the store. */
        private boolean heldCountUnsure;
        /** What this screen's own cells still held is written as taken; a death and a disconnect close it twice. */
        private boolean handedBack;
        /** Set only while a click that throws items runs. */
        private ThrowClick throwClick;
        /**
         * GF-WARNINGS r3 (review-01 NIT-4): {@link #invalidateSession} ended this session and wrote its "tracking
         * stopped" WARN. A click still open on it is then not counted again as ACTION_CONTEXT_CHANGED "session".
         */
        private boolean invalidatedWithWarning;
        private final boolean crateCart;
        private long actionSequence;

        private Session(
                AbstractContainerMenu menu,
                ContainerTarget target,
                Container physicalContainer,
                BoundedMenuInventoryView deviceView,
                ObservationStrategy strategy,
                MenuTransactionAdapter adapter) {
            this(menu, target, physicalContainer, deviceView, strategy, adapter, null);
        }

        private Session(
                AbstractContainerMenu menu, ContainerTarget target, Container physicalContainer,
                BoundedMenuInventoryView deviceView, ObservationStrategy strategy,
                MenuTransactionAdapter adapter, MenuPhysicalBacking physicalBacking) {
            this(menu, target, physicalContainer, deviceView, strategy, adapter, physicalBacking, null);
        }

        private Session(
                AbstractContainerMenu menu, ContainerTarget target, Container physicalContainer,
                BoundedMenuInventoryView deviceView, ObservationStrategy strategy,
                MenuTransactionAdapter adapter, MenuPhysicalBacking physicalBacking,
                PhysicalContainerLocationBinding physicalLocation) {
            this(menu, target, physicalContainer, deviceView, strategy, adapter, physicalBacking, physicalLocation,
                    false, false);
        }

        private Session(
                AbstractContainerMenu menu, ContainerTarget target, Container physicalContainer,
                BoundedMenuInventoryView deviceView, ObservationStrategy strategy,
                MenuTransactionAdapter adapter, MenuPhysicalBacking physicalBacking,
                PhysicalContainerLocationBinding physicalLocation, boolean poweredFramingSaw, boolean crateCart) {
            this.crateCart = crateCart;
            this.sessionId = NEXT_SESSION_ID.updateAndGet(previousId ->
                    previousId == Long.MAX_VALUE ? 1L : previousId + 1L);
            this.menu = menu;
            this.target = target;
            this.physicalContainer = physicalContainer;
            this.deviceView = deviceView;
            this.physicalBacking = physicalBacking;
            this.physicalLocation = physicalLocation;
            this.poweredFramingSaw = poweredFramingSaw;
            this.strategy = strategy;
            this.adapter = Objects.requireNonNull(adapter, "adapter");
        }

        private boolean guardsPhysicalMenuCommandCredit() {
            return isAe2Machine() || crateCart || isAdapterEntityMenu() || isCreatePackagePort() || isCannonBoat()
                    || isCreateSchematic() || isCataclysmMinistrosity() || isSecurityCraftScanner()
                    || isCookingForBlockheadsOwnedMenu()
                    || isRefinedStorageInterfaceOrManager()
                    || adapterKey(adapter) == AdapterKey.WAYSTONES_MODIFIERS
                    || (adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                            && DraconicOwnedMachines.isListedMenu(menu))
                    || (adapter == STANDARD_PHYSICAL && WholeMenuPhysicalTargetResolver.isXnetControllerMenu(menu))
                    || (adapter == STANDARD_PHYSICAL && physicalBacking != null
                            && (NamedMachineStores.isListedScreen(menu) || OwnedBackingProof.readsOwnList(physicalBacking)))
                    || adapterKey(adapter) == AdapterKey.FRAMED_BLOCKS
                    || (adapter == HELD_ITEM && HeldItemHandlerMenuAdapter.isReliquaryBeltMenu(menu))
                    || isMcJtyInfuser();
        }

        /** A block of the store was broken, or the vehicle or pet it belongs to is dead or out of the world. */
        private boolean storeGone() {
            return physicalLocation != null && physicalLocation.blockGone()
                    || physicalBacking != null && physicalBacking.ownershipMembers().stream().anyMatch(owner ->
                            owner instanceof Entity entity && (entity.isRemoved() || !entity.isAlive()));
        }

        private boolean heldItemUsedItselfUp() { return heldAccess != null && heldAccess.usedItselfUp(); }

        /** A Ministrosity's screen asks how near the player is, and the game closes it once the pet has walked off. */
        private boolean petOutOfReach(ServerPlayer player) {
            return physicalBacking != null && physicalBacking.ownershipMembers().stream().anyMatch(owner ->
                    WholeMenuPhysicalTargetResolver.isMinistrosityOutOfReach(menu, player, owner));
        }

        /** The same followed entity in the same dimension. Only its block may differ. */
        private boolean sameMovedEntity(ContainerTarget expected, ContainerTarget current) {
            return physicalLocation != null && physicalLocation.followsEntity()
                    && expected.backingContextKind() == BackingContextKind.ENTITY_BOUND
                    && current.backingContextKind() == BackingContextKind.ENTITY_BOUND
                    && expected.accessKind() == current.accessKind()
                    && expected.dimensionId().equals(current.dimensionId())
                    && expected.stableContextKey().equals(current.stableContextKey());
        }

        private boolean isCreateSchematic() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && target.backingContextKind() == BackingContextKind.WORLD_BLOCK
                    && StandardPhysicalMenuAdapter.isCreateSchematicMenu(menu);
        }

        private boolean isDraconiumChest() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && DraconicOwnedMachines.isChestMenu(menu);
        }

        private boolean isAdapterEntityMenu() {
            return physicalBacking != null && physicalLocation != null
                    && target.backingContextKind() == BackingContextKind.ENTITY_BOUND
                    && adapterKey(adapter) == AdapterKey.MEKANISM;
        }

        private boolean isCookingForBlockheadsOwnedMenu() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && WholeMenuPhysicalTargetResolver.isCookingForBlockheadsMenu(menu);
        }

        private boolean isAe2Machine() {
            return physicalBacking != null && isAe2MachineAdapter(adapter.adapterId());
        }

        private Set<InventorySlotRole> extractableRoles(ServerPlayer player) {
            Set<InventorySlotRole> roles = EnumSet.noneOf(InventorySlotRole.class);
            for (var declared : physicalBacking.slots()) {
                if (declared.role().isRealDeviceCustody() && declared.slot().mayPickup(player)) roles.add(declared.role());
            }
            return roles;
        }

        private boolean isCannonBoat() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && target.backingContextKind() == BackingContextKind.ENTITY_BOUND
                    && WholeMenuPhysicalTargetResolver.isSupplementariesCannonMenu(menu);
        }

        private boolean isCreatePackagePort() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && WholeMenuPhysicalTargetResolver.isCreatePackagePortMenu(menu);
        }

        private boolean isRefinedStorageInterfaceOrManager() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && (WholeMenuPhysicalTargetResolver.isRefinedStorageInterfaceMenu(menu)
                            || RefinedStorageAutocrafterManager.isMenu(menu));
        }

        private boolean isCataclysmMinistrosity() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && target.backingContextKind() == BackingContextKind.ENTITY_BOUND
                    && WholeMenuPhysicalTargetResolver.isCataclysmMinistrosityMenu(menu);
        }

        private boolean isMcJtyInfuser() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && target.backingContextKind() == BackingContextKind.WORLD_BLOCK
                    && physicalBacking.ownershipMembers().size() == 1
                    && WholeMenuPhysicalTargetResolver.isMcJtyInfuserMenu(menu, physicalBacking.ownershipMembers().getFirst());
        }

        private boolean isSecurityCraftHeldItem() {
            return adapter == HELD_ITEM && physicalBacking != null
                    && HeldItemHandlerMenuAdapter.isSecurityCraftHeldMenu(menu);
        }

        private boolean savesHeldContentsOnClose() {
            return adapter == HELD_ITEM && physicalBacking != null
                    && HeldItemHandlerMenuAdapter.savesHeldContentsOnClose(menu);
        }

        private boolean isMekanismGeneratorOrStructureMenu() {
            // The selected adapter already proved the exact tile/menu pair and membership of every backing cell.
            if (physicalBacking == null || adapterKey(adapter) != AdapterKey.MEKANISM) return false;
            List<Object> owners = physicalBacking.ownershipMembers();
            if (owners.size() != 1 || !(owners.getFirst() instanceof BlockEntity owner)) return false;
            return MekanismMenuAdapter.isMachineByItsCells(menu.getClass(), owner.getClass())
                    || MEKANISM_BUILDER_MAIN_MENU.equals(menu.getClass().getName())
                            && (owner.getClass().getPackageName().startsWith(MEKANISM_GENERATOR_TILES)
                                    || MekanismMenuAdapter.isMatrixOrTank(owner));
        }

        private boolean isSecurityCraftScanner() {
            return adapter == STANDARD_PHYSICAL && physicalBacking != null && physicalLocation != null
                    && WholeMenuPhysicalTargetResolver.isSecurityCraftScannerMenu(menu);
        }

        private InventorySlotRole ownedSlotRole(int index) {
            if (physicalBacking == null
                    || adapter != STANDARD_PHYSICAL && !isAdapterEntityMenu() && !isAe2Machine()) return null;
            var declared = physicalBacking.slots();
            return index >= 0 && index < declared.size() ? declared.get(index).role() : InventorySlotRole.UNKNOWN;
        }

        /** A cell that shows a filter, normally as a copy, and so is no part of what the device holds. */
        private boolean isFilterCell(int index) {
            return ownedSlotRole(index) == InventorySlotRole.GHOST_FILTER;
        }

        private long nextActionSequence() {
            if (actionSequence == Long.MAX_VALUE) actionSequence = 0L;
            return ++actionSequence;
        }

        private void clearActionState() {
            actionInProgress = false;
            throwClick = null;
            reconciledRobitDropAction = 0;
            creativeChestDrag = null;
            clearUnresolvedActionEvidence();
        }

        private void clearUnresolvedActionEvidence() {
            scannerDrag = null;
            cursorEscrow = Optional.empty();
            cursorRoleEscrow = Optional.empty();
            robitCraftedCursorQuantity = 0L;
            lastPlayerTotals = null;
            lastCursorTotals = null;
            lastClickTarget = null;
            lastCloseHeldPins = List.of();
        }
    }
}
