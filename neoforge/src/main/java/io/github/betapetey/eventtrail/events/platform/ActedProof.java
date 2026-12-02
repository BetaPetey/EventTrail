package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.core.EventTrailManager;
import io.github.betapetey.eventtrail.core.RecordingSnapshot;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * GF-ACTEDPROOF without rule K, the Owner's kill credit B (11-29 1:50 PM, FU-288): "A pet or familiar acting on its own
 * names no killer, like a machine. A player's own swing, click or attack, and its direct, immediate effects, are
 * theirs." A source that names a real player as both its direct and causing entity (DIRECT_PLAYER, and a player as an
 * explosion's direct source) is that player's own act only while it happens inside their own action on the server
 * thread:
 *
 * <ul>
 *   <li>their own click or key press (PlayerInputFrames), unless an open action scope masks it (suspended for a
 *       neighbour update or a chunk task, a foreign handle, or another player's scope);</li>
 *   <li>their own {@code Player.attack} (PlayerAttackFrames: a riptide spin and a sweep included);</li>
 *   <li>their own unmasked use, use-on, block action, interact, mod key (custom payload), menu button or held-item
 *       use tick scope (PlayerActionScopes);</li>
 *   <li>a marked ability hit ({@link #openMarkedHit}): the per-adapter marker for a mod whose ability lands its hit a
 *       tick or two after the player's own swing.</li>
 * </ul>
 *
 * <p>The player must also be alive and online: the server's own player object for that UUID, not removed, not a
 * FakePlayer. Anything else (a pet or familiar hitting with its owner's damage source, a mod's later-tick strike, a
 * stored source applied later) gives no kill row. For a mob victim nothing is recorded; a tracked player victim's death
 * row is still written and names no player and no weapon. An explosion gets a neutral row instead of the player.</p>
 *
 * <p>Order (the brief): the command mask first (inside a command the command screen withholds and counts the credit),
 * then the FakePlayer guard (it ran first in the death bridge, and a FakePlayer is never DIRECT_PLAYER), then this
 * test. Untouched: Thorns and other hit-backs (RETALIATION, decided earlier), the Iron's and Ars spell rules (their own
 * cast-hazard source, decided earlier; fire walls B, FU-254, is not built, so the gate accepts that existing source),
 * GF-LAUNCH's projectile and TNT credits (other kinds), and every non-player kind.</p>
 *
 * <p>Rule K is not built: a fatal hit with no attacker inside a player's action (a fall, lava, the void) stays as
 * today (ENVIRONMENT, no credit). Its seam is here: it would be one more rule beside {@link #screen}, asked only for
 * entityless sources, and is a separate Owner question.</p>
 *
 * <p>Nothing is thrown into the game short of a {@link VirtualMachineError}: a check that fails withholds.</p>
 */
public final class ActedProof {
    /** The one withheld result; its identity marks the death row that must name no player (as FramedSources does). */
    private static final EntityKillAttribution WITHHELD =
            EntityKillAttribution.unattributed(EntityKillAttribution.ProvenanceKind.UNSUPPORTED_SECONDARY);

    /**
     * The action scopes that are the player's own act: NeoForgeLaunchEvidence's acting scopes (use, use-on, block
     * action, interact) plus a mod key (custom payload), a menu button and a held-item use tick. Never a later tick's
     * ticket, a steered mount, a grave sneak or a later block destroy.
     */
    static final Set<PlayerActionScopeRules.Kind> PROOF_SCOPES = EnumSet.of(
            PlayerActionScopeRules.Kind.USE,
            PlayerActionScopeRules.Kind.USE_ON,
            PlayerActionScopeRules.Kind.PLAYER_ACTION,
            PlayerActionScopeRules.Kind.INTERACT,
            PlayerActionScopeRules.Kind.PAYLOAD,
            PlayerActionScopeRules.Kind.MENU_BUTTON,
            PlayerActionScopeRules.Kind.USE_TICK);

    /**
     * A marker's life in game ticks, the same bound as a scope ticket (ScopeTickets.MAX_TICKET_TICKS): a hit that lands
     * a tick or two after the swing fits well inside it.
     */
    static final long MAX_MARKER_TICKS = 20L;

    /** The innermost marked ability hit on this thread: the marker's player; {@code null} outside every one. */
    private static final ThreadLocal<ServerPlayer> MARKED = new ThreadLocal<>();

    private static final LongAdder MARK_REFUSALS = new LongAdder();
    private static final LongAdder HIT_REFUSALS = new LongAdder();

    private static final Hit NO_HIT = () -> { };

    private ActedProof() {
    }

    // ------------------------------------------------------------------------------------------------ the death gate

    /**
     * The death bridge's last rule, over the classifier's answer: a DIRECT_PLAYER credit to a real player stands only
     * inside that player's own action (see the class text); otherwise it is withheld and counted once. Every other
     * answer is returned unchanged. Never throws.
     */
    static EntityKillAttribution screen(EntityKillAttribution resolved, Entity causing) {
        try {
            if (resolved == null
                    || resolved.provenance() != EntityKillAttribution.ProvenanceKind.DIRECT_PLAYER) {
                return resolved;
            }
            ActorProvenance actor = resolved.accountablePlayer();
            if (actor == null || actor.actorKind() != ActorProvenance.ActorKind.PLAYER) return resolved;
            // The command mask first: the command screen, the last step of the death path, withholds and counts it.
            if (CommandCreditGuard.active()) return resolved;
            if (provesOrThrow(causing, actor.playerId())) return resolved;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            OwnActionCreditGuard.count(OwnActionCreditGuard.Reason.PROOF_FAILURE);
            return WITHHELD;
        }
        OwnActionCreditGuard.count(OwnActionCreditGuard.Reason.OUTSIDE_OWN_ACTION);
        return WITHHELD;
    }

    /** Whether {@code attribution} is this gate's withheld result (its death row names no player and no weapon). */
    static boolean withheld(EntityKillAttribution attribution) {
        return attribution == WITHHELD;
    }

    /**
     * The same test, counting nothing, for the last-hit proof and the explosion actor: {@code causing} is the alive,
     * online, real player {@code playerId} inside their own action. Any failure answers false. Never throws.
     */
    static boolean proves(Entity causing, UUID playerId) {
        try {
            return provesOrThrow(causing, playerId);
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * An explosion whose direct source is {@code player}: theirs only inside their own action, and never under a
     * hit-back (the GF-LAUNCH rule 4 mask, P2-K8). The caller applies the command mask first. Never throws.
     */
    static boolean provesExplosion(Player player) {
        try {
            if (player == null || RetaliationScope.hitBackOpen()) return false;
            return provesOrThrow(player, player.getUUID());
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static boolean provesOrThrow(Entity causing, UUID playerId) {
        if (!(causing instanceof ServerPlayer player) || playerId == null) return false;
        if (!playerId.equals(player.getUUID())) return false;
        return insideOwnAction(player) && aliveAndOnline(player);
    }

    /**
     * Not a FakePlayer, the server's own listed object for its UUID (on the server thread; a log-out or respawn ends
     * it), not removed, and alive. The listing is read first: it never throws.
     */
    private static boolean aliveAndOnline(ServerPlayer player) {
        return !NeoForgePlayerProvenance.isSynthetic(player)
                && NeoForgePlayerProvenance.isListedPlayer(player)
                && !player.isRemoved()
                && player.isAlive();
    }

    /** Inside this very player object's own input, attack, unmasked action scope or marked ability hit. */
    private static boolean insideOwnAction(ServerPlayer player) {
        if (PlayerAttackFrames.innermost() == player) return true;
        if (MARKED.get() == player) return true;
        if (PlayerActionScopes.launchActor(PROOF_SCOPES) == player) return true;
        return PlayerInputFrames.innermost() == player && !PlayerActionScopes.masksLaunch(player.getUUID());
    }

    // ------------------------------------------------------------------------------------------------ the marker

    /**
     * The per-adapter marker: a mod whose ability lands its hit a tick or two after the player's own swing takes one
     * while that swing (their own input, attack or action scope) runs, keeps it with the ability, and opens
     * {@link #openMarkedHit} around the later hit. It holds the player weakly and names nobody by itself.
     */
    public static final class Marker {
        private final Reference<ServerPlayer> player;
        private final UUID playerId;
        private final long gameTime;
        private final UUID serverRunId;
        private final long generation;

        Marker(Reference<ServerPlayer> player, UUID playerId, long gameTime, UUID serverRunId, long generation) {
            this.player = player;
            this.playerId = playerId;
            this.gameTime = gameTime;
            this.serverRunId = serverRunId;
            this.generation = generation;
        }

        /** The marked player's UUID. */
        public UUID playerId() {
            return playerId;
        }
    }

    /** An open marked hit; {@link #close} restores the frame it replaced. */
    public interface Hit extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Takes a marker for {@code player} only inside their own action now (not inside a marked hit, so a marker never
     * extends itself), on the server thread, for an alive, online, real player, outside a command. Empty on any doubt;
     * refusals are counted. Never throws.
     */
    public static Optional<Marker> mark(ServerPlayer player) {
        try {
            if (player == null || CommandCreditGuard.active()) return refuseMark();
            MinecraftServer server = player.server;
            if (server == null || !server.isSameThread()) return refuseMark();
            if (!aliveAndOnline(player)) return refuseMark();
            if (PlayerAttackFrames.innermost() != player
                    && PlayerActionScopes.launchActor(PROOF_SCOPES) != player
                    && !(PlayerInputFrames.innermost() == player
                    && !PlayerActionScopes.masksLaunch(player.getUUID()))) {
                return refuseMark();
            }
            RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
            return Optional.of(new Marker(new WeakReference<>(player), player.getUUID(),
                    serverTime(server), recording.serverRunId(), recording.generation()));
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            return refuseMark();
        }
    }

    /**
     * Opens a marked hit around the ability's later damage: inside it a DIRECT_PLAYER source naming the marked player
     * is theirs. Opened only when every guard of {@link #hitDecision} holds; otherwise it does nothing (counted) and
     * the gate decides as usual. Use it in try-with-resources. Never throws.
     */
    public static Hit openMarkedHit(Marker marker) {
        try {
            if (marker == null) return refuseHit();
            ServerPlayer stamped = marker.player.get();
            MinecraftServer server = stamped == null ? null : stamped.server;
            if (server == null) return refuseHit();
            boolean open = hitDecision(
                    server::isSameThread,
                    () -> {
                        RecordingSnapshot recording = EventTrailManager.getInstance().recordingSnapshot();
                        return Objects.equals(marker.serverRunId, recording.serverRunId())
                                && marker.generation == recording.generation();
                    },
                    () -> unexpired(marker.gameTime, serverTime(server)),
                    () -> {
                        PlayerList players = server.getPlayerList();
                        return players != null && LaterTickPlacements.stillOnline(marker.player,
                                ServerPlayer::isRemoved, () -> players.getPlayer(marker.playerId));
                    },
                    () -> aliveAndOnline(stamped),
                    () -> !CommandCreditGuard.active());
            return open ? enter(stamped) : refuseHit();
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            return refuseHit();
        }
    }

    /**
     * The marked-hit guards, in order, each asked only when the ones before it passed: the server thread, the
     * marker's own server run and recording generation, not expired, the very marked player object still the server's
     * current one for its UUID (a log-out or respawn ends the marker for good), alive and real, and no command running.
     */
    static boolean hitDecision(BooleanSupplier sameThread, BooleanSupplier sameRecording, BooleanSupplier unexpired,
                               BooleanSupplier stillOnline, BooleanSupplier alive, BooleanSupplier noCommand) {
        return sameThread.getAsBoolean()
                && sameRecording.getAsBoolean()
                && unexpired.getAsBoolean()
                && stillOnline.getAsBoolean()
                && alive.getAsBoolean()
                && noCommand.getAsBoolean();
    }

    /**
     * The server's own clock (the overworld's game time), never the player's current level, so a marker's age does not
     * depend on which dimension the player is in when it is taken or read. A missing overworld throws, and the caller
     * refuses.
     */
    private static long serverTime(MinecraftServer server) {
        return server.overworld().getGameTime();
    }

    /** Taken at {@code stampTime}, read at {@code now}: not before it and at most {@link #MAX_MARKER_TICKS} after. */
    static boolean unexpired(long stampTime, long now) {
        long age = now - stampTime;
        return age >= 0L && age <= MAX_MARKER_TICKS;
    }

    /** Pushes the frame for {@code player}; package-private for the tests, which check the guards separately. */
    static Hit enter(ServerPlayer player) {
        ServerPlayer previous = MARKED.get();
        MARKED.set(player);
        return new Hit() {
            private boolean closed;

            @Override
            public void close() {
                if (closed) return;
                closed = true;
                try {
                    if (previous == null) {
                        MARKED.remove();
                    } else {
                        MARKED.set(previous);
                    }
                } catch (VirtualMachineError fatal) {
                    throw fatal;
                } catch (Throwable ignored) {
                    // Closing never interrupts the ability's own result or exception.
                }
            }
        };
    }

    /** The innermost marked hit's player on this thread, or {@code null}. Package-private for the tests. */
    static ServerPlayer markedPlayer() {
        return MARKED.get();
    }

    /** Markers refused since this process started. */
    public static long markRefusals() {
        return MARK_REFUSALS.sum();
    }

    /** Marked hits refused since this process started. */
    public static long hitRefusals() {
        return HIT_REFUSALS.sum();
    }

    private static Optional<Marker> refuseMark() {
        MARK_REFUSALS.increment();
        return Optional.empty();
    }

    private static Hit refuseHit() {
        HIT_REFUSALS.increment();
        return NO_HIT;
    }
}
