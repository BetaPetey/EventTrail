package io.github.betapetey.eventtrail.commands;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.EventTrailIds;
import io.github.betapetey.eventtrail.audit.AuditLocation;
import io.github.betapetey.eventtrail.commands.investigation.PageState;
import io.github.betapetey.eventtrail.commands.presentation.AuditActionPresentationCatalog;
import io.github.betapetey.eventtrail.commands.presentation.AuditEntryPresenter;
import io.github.betapetey.eventtrail.commands.presentation.AuditResultsComponentRenderer;
import io.github.betapetey.eventtrail.commands.presentation.ExplosionVerdicts;
import io.github.betapetey.eventtrail.commands.presentation.InspectResultsView;
import io.github.betapetey.eventtrail.commands.presentation.EntryAge;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.permissions.EventTrailPermissions;
import io.github.betapetey.eventtrail.storage.EventTrailQueryException;
import io.github.betapetey.eventtrail.storage.EntryStore;
import io.github.betapetey.eventtrail.storage.AdvancedLogStorage;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** NeoForge adapter and use-case boundary for block-history inspection. */
@EventBusSubscriber(modid = EventTrailIds.MOD_ID, value = Dist.DEDICATED_SERVER)
public final class BlockInspector {
    private static final Logger LOGGER = LogManager.getLogger(EventTrailIds.MOD_ID);
    private static final String INSPECT_PERMISSION = "command.eventtrail.inspect";
    private static final String PAGE_PERMISSION = "command.eventtrail.page";
    /** Players see it as {@code <number>} while they type. */
    static final String PAGE_NUMBER = "number";
    private static final AuditEntryPresenter PRESENTER = new AuditEntryPresenter(
            new EntryAge(Clock.systemUTC()),
            new AuditActionPresentationCatalog());
    private static final AuditResultsComponentRenderer RENDERER =
            new AuditResultsComponentRenderer();
    private static final InspectUseCase USE_CASE =
            new InspectUseCase(InvestigationSessions.REGISTRY, PRESENTER);

    private BlockInspector() {
    }

    /**
     * A right click on a block by somebody who's inspecting. {@link InspectAirHandler} calls it as well, for the empty
     * place beside a block.
     */
    @SubscribeEvent
    public static void onBlockClick(PlayerInteractEvent.RightClickBlock event) {
        if (!isInspectClick(
                !event.getLevel().isClientSide(),
                event.getHand() == InteractionHand.MAIN_HAND,
                () -> isInspecting(event.getEntity().getUUID()))) {
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer player)) return;

        boolean usedUp = true;
        try {
            usedUp = inspect(player, event.getPos());
        } finally {
            // Also after a failure: a click while inspecting never opens or places anything. Cancelling can't be taken
            // back completely, because it changes the event's other answers too, so it comes last.
            if (usedUp) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
            }
        }
    }

    /** Answers the click or asks the storage; false when the game may have the click after all. */
    private static boolean inspect(ServerPlayer player, BlockPos clicked) {
        CommandSourceStack source = player.createCommandSourceStack();
        Click click = plan(
                player.getUUID(),
                mayInspect(source),
                () -> storedPlace(player.serverLevel(), clicked),
                () -> RecordingGate.get().isReady(),
                () -> EventTrailAvailabilityMessages.unavailable(source),
                player::sendSystemMessage);
        if (click.question() != null) ask(player, click.question());
        return click.usedUp();
    }

    /** What becomes of a click: whether the game may still have it, and the question to ask, or null for none. */
    record Click(boolean usedUp, InspectUseCase.QueryRequest question) {
        private static final Click ANSWERED = new Click(true, null);
        private static final Click LEFT_TO_THE_GAME = new Click(false, null);
    }

    /**
     * Checks the click and tells the player why there's no answer, if so. The permission comes first: somebody who has
     * lost it must not keep the mode by clicking on places that can't be told.
     */
    static Click plan(
            UUID playerId,
            boolean permitted,
            Supplier<Optional<AuditLocation>> place,
            BooleanSupplier ready,
            Supplier<String> notReadyText,
            Consumer<Component> tell) {
        if (!permitted) {
            revalidateInspectState(playerId, false);
            tell.accept(noPermission());
            return Click.ANSWERED;
        }

        Optional<AuditLocation> stored = place.get();
        if (stored.isEmpty()) {
            // Never the clicked coordinates instead: in a moved block they belong to another block's history.
            tell.accept(red("EventTrail can't tell where this block is right now. Try again in a moment."));
            return Click.ANSWERED;
        }

        InspectUseCase.StartResult start = USE_CASE.plan(
                playerId, stored.get().dimensionId(), stored.get().position(), true, ready.getAsBoolean());
        return switch (start.status()) {
            case READY -> new Click(true, start.request());
            case NOT_INSPECTING -> Click.LEFT_TO_THE_GAME;
            case NOT_READY -> {
                tell.accept(red(notReadyText.get()));
                yield Click.ANSWERED;
            }
            case PERMISSION_DENIED -> {
                tell.accept(noPermission());
                yield Click.ANSWERED;
            }
        };
    }

    /** The place under which entries of this block are stored; some mods move blocks around. */
    private static Optional<AuditLocation> storedPlace(ServerLevel level, BlockPos clicked) {
        try {
            return AuditBlockLocations.capture(level, clicked).flatMap(AuditBlockLocations.Frame::currentLocation);
        } catch (RuntimeException | LinkageError failure) {
            LOGGER.warn("EventTrail couldn't find out where an inspected block is", failure);
            return Optional.empty();
        }
    }

    /** Only the storage and the question, which holds copies, go to the other thread. */
    static void ask(ServerPlayer player, InspectUseCase.QueryRequest question) {
        UUID playerId = player.getUUID();
        // After a respawn that's another object. Logging out ends the request, so a new login hears nothing of it.
        Supplier<ServerPlayer> online = () -> player.server.getPlayerList().getPlayer(playerId);
        EntryStore storage = RecordingGate.get().storage();
        var handedOver = EventTrailQueryDispatcher.submitPlayerAndDispatch(
                playerId,
                () -> newestEntries(storage, question),
                () -> USE_CASE.admit(question),
                player.server,
                () -> online.get() == null ? null : player,
                player,
                (same, entries) -> {
                    ServerPlayer viewer = online.get();
                    // The permission may have gone while the search was running.
                    boolean permitted = mayInspect(viewer.createCommandSourceStack());
                    showAnswer(USE_CASE.complete(question, entries, permitted, pageSize()),
                            page -> showPage(viewer, page), viewer::sendSystemMessage);
                },
                (same, failure) -> {
                    ServerPlayer viewer = online.get();
                    handleInspectFailure(question, failure,
                            () -> EventTrailPermissions.hasExactPermission(
                                    viewer.createCommandSourceStack(), EventTrailPermissions.STATUS_PERMISSION),
                            viewer::sendSystemMessage);
                });
        if (!handedOver.accepted()) player.sendSystemMessage(red(EventTrailQueryDispatcher.busyMessage()));
    }

    /** Runs on a search thread. */
    private static InspectUseCase.InspectRows newestEntries(EntryStore storage, InspectUseCase.QueryRequest question) {
        ExplosionVerdicts.PartReader parts = null;
        InspectUseCase.IdMark newest = null;
        if (storage instanceof AdvancedLogStorage searchable) {
            parts = searchable::explosionParts;
            newest = searchable::captureHighWaterMark;
        }
        return USE_CASE.executeWithVerdicts(
                question,
                (position, dimensionId, limit) ->
                        storage.newestAt(dimensionId.toString(), position, limit),
                parts,
                newest);
    }

    private static boolean mayInspect(CommandSourceStack source) {
        return EventTrailPermissions.hasExactPermission(source, INSPECT_PERMISSION);
    }

    private static Component noPermission() {
        return pageFailure(InspectUseCase.CompletionStatus.PERMISSION_DENIED, 1);
    }

    private static Component red(String text) {
        return Component.literal(text).withStyle(ChatFormatting.RED);
    }

    /**
     * The cheap check for every right click of every player: only a click with the main hand on the server's side gets
     * as far as the question of who's inspecting.
     */
    static boolean isInspectClick(boolean serverSide, boolean mainHand, BooleanSupplier inspecting) {
        return serverSide && mainHand && inspecting.getAsBoolean();
    }

    /** Hangs {@code inspect} and {@code page <number>} on the root command. */
    static void addCommands(LiteralArgumentBuilder<CommandSourceStack> root) {
        addCommands(root, EventTrailPermissions::hasExactPermission);
    }

    static void addCommands(
            LiteralArgumentBuilder<CommandSourceStack> root, BiPredicate<CommandSourceStack, String> permission) {
        root.then(Commands.literal("inspect")
                .requires(source -> permission.test(source, INSPECT_PERMISSION))
                .executes(context -> switchMode(context.getSource())));
        root.then(Commands.literal("page")
                .requires(source -> permission.test(source, PAGE_PERMISSION))
                .then(Commands.argument(PAGE_NUMBER, IntegerArgumentType.integer(1))
                        .executes(ExtendedLookup::turnPage)));
    }

    static int switchMode(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("Only a player in the game can use inspect mode."));
            return 0;
        }
        return switchMode(player.getUUID(), RecordingGate.get().isReady(),
                () -> EventTrailAvailabilityMessages.unavailable(source),
                answerTo(source), source::sendFailure);
    }

    /**
     * An ordinary answer to a command: it goes to whoever typed it, also with {@code /execute as}, not to the other
     * operators, and not at all while the game rule sendCommandFeedback is off.
     */
    static Consumer<Component> answerTo(CommandSourceStack source) {
        return line -> source.sendSuccess(() -> line, false);
    }

    /** While EventTrail isn't ready nothing is switched, not even off. */
    static int switchMode(
            UUID playerId,
            boolean ready,
            Supplier<String> notReadyText,
            Consumer<Component> tell,
            Consumer<Component> sendFailure) {
        InspectUseCase.ToggleResult result = USE_CASE.toggle(playerId, ready);
        if (result == InspectUseCase.ToggleResult.NOT_READY) {
            sendFailure.accept(Component.literal(notReadyText.get()));
            return 0;
        }
        afterToggle(playerId, result);
        if (result == InspectUseCase.ToggleResult.ENABLED) {
            tell.accept(Component.literal("Inspect mode is on.").withStyle(ChatFormatting.GREEN));
            tell.accept(Component.literal("Right-click a block to see what happened there.")
                    .withStyle(ChatFormatting.GRAY));
        } else {
            tell.accept(Component.literal("Inspect mode is off.").withStyle(ChatFormatting.GRAY));
        }
        return 1;
    }

    /**
     * Turning inspect on clears the viewer's teleport links, as before; turning it off keeps them, so
     * inspect's "@ x y z" link lives as long as lookup's row links do: until the viewer's next lookup page clears
     * them, or the per-viewer cap or expiry drops them.
     */
    static void afterToggle(UUID playerId, InspectUseCase.ToggleResult result) {
        if (result == InspectUseCase.ToggleResult.ENABLED) ExtendedLookup.clearTeleportLinks(playerId);
    }

    /** {@code /eventtrail page} while the player's latest results are those of an inspect, or there are none. */
    static int turnInspectPage(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) return 0;
        return pageInspect(
                player.getUUID(),
                IntegerArgumentType.getInteger(context, PAGE_NUMBER),
                mayInspect(source),
                page -> showPage(player, page),
                source::sendFailure);
    }

    private static void showPage(ServerPlayer player, InspectResultsView page) {
        for (Component line : RENDERER.renderInspect(withTeleport(player, page))) {
            player.sendSystemMessage(line);
        }
    }

    /**
     * The inspect side of {@code /eventtrail page} past the command context, a package-visible seam: a page of the
     * inspect snapshot goes to {@code showPage}; otherwise the one failure line goes to {@code sendFailure}.
     */
    static int pageInspect(UUID playerId, int requested, boolean permitted,
            Consumer<InspectResultsView> showPage, Consumer<Component> sendFailure) {
        InspectUseCase.Completion completion = USE_CASE.page(playerId, requested, permitted, pageSize());
        if (completion.hasPage()) {
            showPage.accept(completion.view());
            return 1;
        }
        sendFailure.accept(pageFailure(completion.status(), requested, nothingToPageReason(playerId)));
        return 0;
    }

    /**
     * The inspect query's failure callback (server thread), a package-visible seam: the request fails as a search
     * that did not finish (so the page reply says so), then the one red line is sent. Nothing else is sent: no
     * nothing-happened-here line, which only an inspect that finished with no rows may show.
     */
    static void handleInspectFailure(InspectUseCase.QueryRequest request, Throwable error,
            BooleanSupplier statusAuthorized, Consumer<Component> send) {
        if (!USE_CASE.fail(request)) return;
        reportQueryFailure(error, "block inspection", statusAuthorized, send);
    }

    private static void reportQueryFailure(Throwable error, String operation, BooleanSupplier statusAuthorized,
            Consumer<Component> send) {
        if (EventTrailQueryException.find(error) == null
                && !EventTrailQueryDispatcher.isExpectedRejection(error)) {
            LOGGER.error("Unexpected error during EventTrail {}", operation, error);
        }
        String message = EventTrailQueryDispatcher.isExpectedRejection(error)
                ? EventTrailQueryDispatcher.busyMessage()
                : EventTrailAvailabilityMessages.isUnavailable(error)
                ? EventTrailAvailabilityMessages.unavailable(statusAuthorized.getAsBoolean())
                : inspectSafeMessage(error);
        send.accept(Component.literal("§c" + message));
    }

    /**
     * The safe text for a failed inspect: the classified failure's own text with inspect's advice (an inspect has no
     * time range or filters to narrow), else the generic safe text.
     */
    private static String inspectSafeMessage(Throwable error) {
        EventTrailQueryException failure = EventTrailQueryException.find(error);
        return failure != null
                ? failure.getSafeUserMessage(EventTrailQueryException.Search.INSPECT)
                : EventTrailQueryException.safeUserMessage(error);
    }

    /** The first answer after a click. Only a search that finished may say that the log has nothing. */
    static void showAnswer(
            InspectUseCase.Completion answer, Consumer<InspectResultsView> showPage, Consumer<Component> tell) {
        switch (answer.status()) {
            case PAGE -> showPage.accept(answer.view());
            case EMPTY -> tell.accept(Component.literal("The log has nothing about this block.")
                    .withStyle(ChatFormatting.GRAY));
            case PERMISSION_DENIED -> tell.accept(noPermission());
            case STALE, INVALID_PAGE -> {
                // A newer click, a switch or a logout has made this answer worthless. The first page always exists.
            }
        }
    }

    /**
     * The failure line for a page request that shows no page. A page past the end uses the one shared
     * no-such-page message, the same as lookup paging.
     */
    static Component pageFailure(InspectUseCase.CompletionStatus status, int requested) {
        return pageFailure(status, requested, NothingToPage.NO_SEARCH);
    }

    /** As above; {@code reason}: why there is nothing to page through (see {@link #nothingToPageReason}). */
    static Component pageFailure(InspectUseCase.CompletionStatus status, int requested, NothingToPage reason) {
        if (status == InspectUseCase.CompletionStatus.PERMISSION_DENIED) {
            return Component.literal("§cYou don't have permission to use EventTrail inspect mode.");
        } else if (status == InspectUseCase.CompletionStatus.INVALID_PAGE) {
            return LookupMessages.noSuchPage(requested);
        }
        return nothingToTurn(reason);
    }

    /** Why a player has nothing to page through. */
    enum NothingToPage {
        /** No lookup or inspect yet, or the last one finished with nothing to page. */
        NO_SEARCH,
        /** A lookup, lookup page or inspect was admitted and has no result yet. */
        STILL_RUNNING,
        /** The last lookup or lookup page did not finish. */
        LOOKUP_DID_NOT_FINISH,
        /** The last inspect did not finish. */
        INSPECT_DID_NOT_FINISH
    }

    static NothingToPage nothingToPageReason(UUID playerId) {
        if (InvestigationSessions.REGISTRY.searchPending(playerId)) return NothingToPage.STILL_RUNNING;
        return InvestigationSessions.REGISTRY.failedSearchKind(playerId)
                .map(kind -> kind == PageState.RequestKind.INSPECT_POSITION
                        ? NothingToPage.INSPECT_DID_NOT_FINISH
                        : NothingToPage.LOOKUP_DID_NOT_FINISH)
                .orElse(NothingToPage.NO_SEARCH);
    }

    /** The red line when there's nothing to turn pages in. A search that didn't finish never reads like "no entries". */
    static Component nothingToTurn(NothingToPage reason) {
        return red(switch (reason) {
            case NO_SEARCH -> CommandTexts.NO_PAGES;
            case STILL_RUNNING -> "Your search is still running. Wait for its result first.";
            case LOOKUP_DID_NOT_FINISH ->
                    "There are no pages, because your last lookup didn't finish. Run a new lookup.";
            case INSPECT_DID_NOT_FINISH ->
                    "There are no pages, because your last inspect didn't finish. Inspect the block again or run a lookup.";
        });
    }

    /**
     * Inspect's "@ x y z" teleports by the same private link as lookup's coordinates, so clicking it runs the same
     * permission check (Owner 8:15 PM 11-22). Each shown page gets its own link.
     */
    private static InspectResultsView withTeleport(ServerPlayer player, InspectResultsView view) {
        if (!ExtendedLookup.canRunTeleportLinks(player.createCommandSourceStack())) return view;
        return view.withPositionCommand(ExtendedLookup.createPositionTarget(
                player.getUUID(), view.dimensionId(), view.position(), System.currentTimeMillis()));
    }

    static boolean revalidateInspectState(UUID playerId, boolean permitted) {
        return USE_CASE.revalidate(playerId, permitted);
    }

    public static void onPlayerLogout(UUID playerId) {
        InvestigationSessions.REGISTRY.logout(playerId);
        EventTrailQueryDispatcher.clearPlayer(playerId);
    }

    static void clearInspectResults(UUID playerId) {
        InvestigationSessions.REGISTRY.revokeInspect(playerId);
    }

    public static void clearRuntimeState() {
        InvestigationSessions.REGISTRY.clearAll();
    }

    /** Read each time, so that a changed setting counts from the next page on. */
    private static int pageSize() {
        return EventTrailConfig.INSPECT_PAGE_SIZE.get();
    }

    static boolean isInspecting(UUID playerId) {
        return InvestigationSessions.REGISTRY.isInspecting(playerId);
    }
}
