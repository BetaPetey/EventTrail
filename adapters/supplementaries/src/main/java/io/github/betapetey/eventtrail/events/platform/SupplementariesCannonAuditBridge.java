package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.adapters.RecordingGaps;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ExplosionActorProvenance;
import io.github.betapetey.eventtrail.util.ActorTexts;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Carries a player's own lighting of a Supplementaries cannon to the cannonball it fires, and the ball's blast to the
 * shared explosion bracket.
 *
 * <p>The cannon burns its fuse for a while and fires from its own tick, so no player action is open when the ball
 * appears. The proof is therefore made while the fuse is lit, inside the player's own click or packet, kept in memory
 * on that very cannon, and spent by the next shot, whatever comes of it. The mod's saved igniter, the player steering
 * the cannon and the ball's owner are never proof by themselves: redstone can fire a cannon that names a player.</p>
 *
 * <p>The mod does not say who lit it by hand. A click with flint and steel, a fire charge or any other igniter goes
 * through Moonlight's shared lighting code, which drops the player and lights the cannon for nobody, as redstone does.
 * So the cannon block's own click ({@link #click}) says who it is, for that one cannon and while that click runs. The
 * steering screen's packet does carry a name, which the mod does not check: its sender counts, whatever it says.</p>
 *
 * <p>A proven ball gets the same launcher mark as an arrow the player shot, so the existing explosion and kill rules
 * decide the rest: its blast's blocks are that player's, and so is a kill by the ball's own hit. When another player is
 * steering, the mod makes that player the ball's owner; the ball then carries the one who lit it as its real shooter,
 * and the owner is not named. Any other ball a cannon fires carries that nobody is proven, so its owner is not named
 * either.</p>
 *
 * <p>Anything else a cannon fires (a block, a thrown weapon) can do its work through its owner: a fired block is placed
 * by that player, a Pickarang breaks and hits with that player's own hand. The mod names whoever steers the cannon when
 * it goes off, also one who took the controls, or sat down in the cannon boat, after it was lit. Unless that player's own
 * click or packet lit it, the shot is marked ({@link UnprovenOwner}) and nothing it does names them. The one who did light
 * it is not named instead. This asks for less than the proof above, which a gadget in hand already prevents: it names
 * nobody, it only leaves the name that the log gives such a shot anyway.</p>
 *
 * <p>The proof is not saved. A fuse that was already burning when the cannon was loaded (lit just before a restart)
 * fires a ball whose blast is logged with no player if the mod saved a name with it, which it only has from the steering
 * screen; every other blast without proof is left exactly as it was. A shot that a player clearly lit and that still
 * cannot be credited is counted as a gap, so that it does not go unnoticed.</p>
 */
public final class SupplementariesCannonAuditBridge {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    private static final ResourceLocation CANNONBALL =
            ResourceLocation.fromNamespaceAndPath("supplementaries", "cannonball");
    /** A fuse this server saw being lit, but by no player's own action. */
    private static final FuseProof UNPROVEN = new FuseProof(null, null, null);
    /** On a ball instead of its real shooter: nobody is proven. No player has either id. */
    static final UUID NOBODY = new UUID(0L, 0L);
    /** The same, for a ball whose fuse was already burning when its cannon was loaded. */
    static final UUID LIT_BEFORE_LOADING = new UUID(0L, 1L);
    private static final Set<PlayerActionScopeRules.Kind> PACKET = EnumSet.of(PlayerActionScopeRules.Kind.PAYLOAD);
    private static final StackWalker WALKER = StackWalker.getInstance();
    private static final String CANNON_TILE = "net.mehvahdjukaar.supplementaries.common.block.tiles.CannonBlockTile";
    /** The real player's click a cannon block is handling on this thread. */
    private static final ThreadLocal<Click> CLICK = new ThreadLocal<>();
    /** The shot being fired on this thread, until its ball is added. */
    private static final ThreadLocal<Shot> SHOT = new ThreadLocal<>();
    /** The proven cannonball blast whose blocks are being removed on this thread. */
    private static final ThreadLocal<Explosion> BLAST = new ThreadLocal<>();

    private SupplementariesCannonAuditBridge() {
    }

    /**
     * One accepted lighting of one cannon's fuse. Held in memory only. {@code playerId}: the player whose own action is
     * proven to have done it, or null. {@code sentBy}: whose click or packet did it, also without that proof; never a
     * reason to name them.
     */
    public static final class FuseProof {
        private final UUID playerId;
        private final ServerLevel level;
        private final UUID sentBy;

        private FuseProof(UUID playerId, ServerLevel level, UUID sentBy) {
            this.playerId = playerId;
            this.level = level;
            this.sentBy = sentBy;
        }
    }

    /**
     * One shot. {@code shooterId} is whom the mod names as its shooter: the steering player, else the saved igniter.
     * {@code litBeforeLoading}: the mod saved an igniter for a fuse this server never saw being lit.
     */
    private record Shot(FuseProof proof, UUID shooterId, boolean litBeforeLoading) {
    }

    private record Click(ServerPlayer player, Level level, BlockPos position) {
    }

    /** {@code CannonBlock.useItemOn}: while it runs, the cannon at {@code position} is lit by {@code player}. */
    public static void click(Level level, BlockPos position, Player player, Runnable original) {
        Click previous = CLICK.get();
        Click click = null;
        if (level instanceof ServerLevel && player instanceof ServerPlayer real
                && !NeoForgePlayerProvenance.isSynthetic(real) && NeoForgePlayerProvenance.isListedPlayer(real)) {
            click = new Click(real, level, position.immutable());
        }
        set(CLICK, click);
        try {
            original.run();
        } finally {
            set(CLICK, previous);
        }
    }

    /**
     * {@code CannonBlockTile.ignite}: keeps a proof on the cannon only when this call lit an unlit fuse and a player's
     * own running action did it. A lit cannon ignores the call, so its proof stays.
     */
    public static void ignite(SupplementariesLitCannon cannon, Level level, BlockPos position, Entity igniter,
            Runnable original) {
        boolean unlit = false;
        ServerPlayer lighter = null;
        FuseProof proof = UNPROVEN;
        try {
            unlit = cannon.eventtrail$fuse() <= 0;
            if (unlit) lighter = lighter(level, position, igniter);
            if (lighter != null) proof = prove(level, lighter);
            if (unlit && proof.playerId == null) proof = new FuseProof(null, null, sender(level, position, igniter));
        } catch (RuntimeException | LinkageError failure) {
            proof = UNPROVEN;
            logFailure(failure);
        }
        original.run();
        if (unlit && cannon.eventtrail$fuse() > 0) {
            cannon.eventtrail$setFuseProof(proof);
            if (lighter != null && proof.playerId == null) gap("Cannon lit by a player while other work was running");
        }
    }

    /** {@code CannonBlockTile.fire}: the cannon's proof is spent, and open for this one shot. */
    public static void fire(SupplementariesLitCannon cannon, Runnable original) {
        FuseProof proof = cannon.eventtrail$fuseProof();
        cannon.eventtrail$setFuseProof(null);
        UUID steering = cannon.eventtrail$steeredBy();
        UUID igniter = cannon.eventtrail$ignitedBy();
        Shot previous = SHOT.get();
        // Always this shot's own: an unproven one masks an outer one.
        SHOT.set(new Shot(proof, steering != null ? steering : igniter, proof == null && igniter != null));
        try {
            original.run();
        } finally {
            set(SHOT, previous);
        }
    }

    /**
     * The server add of a cannon's payload: a proven shot's cannonball becomes its player's own projectile, and any other
     * projectile the mod gives to a player whose own click or packet did not fire it is marked as not theirs.
     */
    public static boolean launch(ServerLevel level, Entity payload, BooleanSupplier original) {
        boolean added = original.getAsBoolean();
        Shot shot = SHOT.get();
        if (added && shot != null) {
            try {
                if (payload instanceof Projectile ball && payload instanceof ProjectileActionEvidenceCarrier carrier
                        && ball.getType().builtInRegistryHolder().is(CANNONBALL)) {
                    SHOT.remove();
                    if (!proven(shot, level, ball)) {
                        if (shot.proof != null && shot.proof.playerId != null && !CommandPresence.inCommand()) {
                            gap("Cannon shot could not be tied to the player who lit it");
                        }
                        carrier.eventtrail$setRealShooterId(shot.litBeforeLoading ? LIT_BEFORE_LOADING : NOBODY);
                    } else if (shot.proof.playerId.equals(shot.shooterId)) {
                        carrier.eventtrail$setActionLauncherId(shot.proof.playerId);
                    } else {
                        carrier.eventtrail$setRealShooterId(shot.proof.playerId);
                    }
                } else if (payload instanceof Projectile other && other.getOwner() instanceof Player named
                        && (shot.proof == null || !named.getUUID().equals(shot.proof.sentBy))) {
                    UnprovenOwner.mark(other, named);
                    if (shot.proof != null && shot.proof.playerId != null && !CommandPresence.inCommand()) {
                        gap("Cannon shot lit by a player whom the mod does not name");
                    }
                }
            } catch (RuntimeException | LinkageError failure) {
                logFailure(failure);
            }
        }
        return added;
    }

    /**
     * {@code CannonBallExplosion.finalizeExplosion}: a proven player's blast runs inside the shared bracket, and so,
     * with no player named, does the blast of a ball whose fuse was already burning when its cannon was loaded.
     */
    public static void blast(Explosion explosion, Runnable original) {
        Level level = null;
        ExplosionRemovalAudit.Cause cause = null;
        try {
            Entity ball = explosion.getDirectSourceEntity();
            if (ball != null && ball.level() instanceof ServerLevel serverLevel) {
                cause = realShooterCause(ball);
                if (cause != null || litBeforeLoading(ball) || creditsPlayer(explosion)) level = serverLevel;
                else if (hasShooter(ball) && !CommandPresence.inCommand()) {
                    gap("Cannonball blast whose player is gone");
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            level = null;
            logFailure(failure);
        }
        if (level == null) {
            original.run();
            return;
        }
        ExplosionRemovalAudit.Body<Void> body = () -> {
            original.run();
            return null;
        };
        Explosion previous = BLAST.get();
        BLAST.set(explosion);
        try {
            if (cause == null) {
                ExplosionRemovalAudit.run(level, explosion, body);
            } else {
                ExplosionRemovalAudit.run(level, BlockPos.containing(explosion.center()), cause, body);
            }
        } finally {
            set(BLAST, previous);
        }
    }

    /** The one block write of {@code CannonBallExplosion.destroyBlockNoEffects}: a row only if the block changed. */
    public static boolean remove(Explosion explosion, Level level, BlockPos position, BooleanSupplier original) {
        // Only this blast's own bracket: an unproven blast inside another explosion adds nothing to that one.
        if (BLAST.get() != explosion) return original.getAsBoolean();
        return ExplosionRemovalAudit.around(level, position, original::getAsBoolean);
    }

    /**
     * The player whose running action lights the cannon at {@code position}, or null: redstone, an arrow, a dispenser, a
     * command, or a name with no action of that player behind it.
     */
    private static ServerPlayer lighter(Level level, BlockPos position, Entity igniter) {
        if (CommandPresence.inCommand()) return null;
        Click click = CLICK.get();
        if (igniter == null && click != null && click.level == level && click.position.equals(position)) {
            return click.player;
        }
        // Inside a packet only the steering screen's own lights a cannon under a name, or without one but through the
        // tile's method for that packet. Redstone a packet sets off does neither.
        ServerPlayer sender = PlayerActionScopes.launchActor(PACKET);
        if (sender != null) return igniter != null || steeredWithoutAName() ? sender : null;
        return igniter instanceof ServerPlayer player
                && PlayerActionScopes.launchActor(NeoForgeLaunchEvidence.MARKING_SCOPES) == player ? player : null;
    }

    /**
     * Whose click or packet lights the cannon at {@code position}, by the same three ways as {@link #lighter}, but also
     * when no action of theirs is open (a gadget in hand keeps it shut). Never the name inside the packet. Null for
     * everything that is no listed player's own doing there: a command, a hit-back, a running blast, redstone.
     */
    private static UUID sender(Level level, BlockPos position, Entity igniter) {
        if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()
                || ExplosionRemovalAudit.removingBlocksNow(level)) return null;
        ServerPlayer sender = NeoForgeProjectileActionAuditBridge.actingPlayer();
        boolean lit;
        if (sender != null) {
            Click click = CLICK.get();
            lit = igniter == null ? click != null && click.player == sender && click.level == level
                    && click.position.equals(position) : igniter == sender;
        } else {
            sender = PlayerActionScopes.payloadSender();
            lit = sender != null && (igniter != null || steeredWithoutAName());
        }
        return lit && !NeoForgePlayerProvenance.isSynthetic(sender) && NeoForgePlayerProvenance.isListedPlayer(sender)
                ? sender.getUUID() : null;
    }

    private static boolean steeredWithoutAName() {
        return WALKER.walk(frames -> frames.limit(32).anyMatch(frame -> CANNON_TILE.equals(frame.getClassName())
                && "setTrustedInternalAttributes".equals(frame.getMethodName())));
    }

    private static FuseProof prove(Level level, ServerPlayer player) {
        if (!(level instanceof ServerLevel serverLevel)) return UNPROVEN;
        // The masks of NeoForgeLaunchEvidence.markForCurrentAction, for a launch that happens later.
        if (RetaliationScope.hitBackOpen()
                || ExplosionRemovalAudit.removingBlocksNow(level)) {
            return UNPROVEN;
        }
        ServerPlayer actor = NeoForgeProjectileActionAuditBridge.actingPlayer();
        if (actor == null) actor = NeoForgeLaunchEvidence.scopeActor(level);
        if (actor != player || PlayerActionScopes.launchActor(NeoForgeLaunchEvidence.MARKING_SCOPES) != player) {
            return UNPROVEN;
        }
        return new FuseProof(player.getUUID(), serverLevel, player.getUUID());
    }

    private static boolean proven(Shot shot, ServerLevel level, Projectile ball) {
        if (shot.proof == null || shot.proof.playerId == null || level != shot.proof.level
                || CommandPresence.inCommand()) {
            return false;
        }
        // The very ball the mod made for this shot: owned by whom it names, or by nobody when it names nobody (a click)
        // or they are gone.
        if (ball.getOwner() != (shot.shooterId == null ? null : level.getEntity(shot.shooterId))) return false;
        ServerPlayer player = level.getServer().getPlayerList().getPlayer(shot.proof.playerId);
        return player != null && player.level() == level;
    }

    private static boolean litBeforeLoading(Entity ball) {
        return ball instanceof ProjectileActionEvidenceCarrier carrier
                && LIT_BEFORE_LOADING.equals(carrier.eventtrail$getRealShooterId());
    }

    /** Whether the ball was a proven player's when it was fired and nobody took it over since. */
    private static boolean hasShooter(Entity ball) {
        if (!(ball instanceof ProjectileActionEvidenceCarrier carrier)) return false;
        UUID shooter = carrier.eventtrail$getRealShooterId();
        return shooter == null ? carrier.eventtrail$getActionLauncherId() != null
                : !NOBODY.equals(shooter) && !LIT_BEFORE_LOADING.equals(shooter);
    }

    private static void gap(String detail) {
        RecordingGaps.drop(AdapterKey.SUPPLEMENTARIES, RecordingGaps.Gap.ACTION_NOT_ATTRIBUTABLE, detail);
    }

    /** Whether the existing explosion rules credit the blast to the player who fired the ball. */
    private static boolean creditsPlayer(Explosion explosion) {
        return ExplosionCause.of(explosion)
                .filter(actor -> actor.actorKind() == ActorProvenance.ActorKind.PLAYER)
                .isPresent();
    }

    /** The blast's cause when the player who lit the cannon is not the ball's owner; null for every other ball. */
    private static ExplosionRemovalAudit.Cause realShooterCause(Entity ball) {
        ServerPlayer shooter = NeoForgeProjectileActionAuditBridge.realShooter(ball);
        if (shooter == null || CommandPresence.inCommand()) return null;
        return ExplosionActorProvenance.playerIdentity(shooter.getUUID(), shooter.getName().getString(), false,
                        ActorProvenance.Causality.IMMEDIATE_SECONDARY, ActorTexts.BLAST_BY_PLAYERS_SHOT)
                .map(actor -> ExplosionRemovalAudit.Cause.fromTicket(new ExplosionRemovalAudit.LaunchTicket(actor,
                        "Cannonball", () -> NeoForgeProjectileActionAuditBridge.realShooter(ball) == shooter)))
                .orElse(null);
    }

    private static <T> void set(ThreadLocal<T> holder, T value) {
        if (value == null) holder.remove();
        else holder.set(value);
    }

    private static void logFailure(Throwable failure) {
        FAILURES.acquire().ifPresent(emission -> LOGGER.error(
                "Could not observe a Supplementaries cannon shot ({}); {} similar cannon failures suppressed",
                EventTrailDiagnostics.safeFailureSummary(failure), emission.suppressedSinceLastEmission()));
    }
}
