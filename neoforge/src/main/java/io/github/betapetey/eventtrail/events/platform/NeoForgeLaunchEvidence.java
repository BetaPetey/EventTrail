package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import io.github.betapetey.eventtrail.events.evidence.ExplosionActorProvenance;
import io.github.betapetey.eventtrail.events.spells.ArsSpellAuditRuntime;
import io.github.betapetey.eventtrail.events.spells.IronsSpellAuditRuntime;
import io.github.betapetey.eventtrail.util.ActorTexts;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.MinecartTNT;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * GF-LAUNCH (build plan Part 1 rules 1 to 4, Part 2 E1 to E8): the launch mark, the proven projectile's tick bracket
 * and the readers that credit a launch when the damage or the explosion carries no player.
 *
 * <p><b>Marks.</b> A mark is written only when a non-living entity joins a level (never loaded from disk) inside a real,
 * listed player's own action, and never on a living entity. Rule 1, inside his packet (the projectile launch context of
 * handleUseItem, handleUseItemOn, RELEASE_USE_ITEM and handleInteract) or, with no packet context on the thread at all,
 * inside his own use-tick or payload scope (G-LAUNCH-SCOPES): a LightningBolt with no cause or his cause (Owner Q2); an
 * AreaEffectCloud he owns; a PrimedTnt he owns, or an ownerless PrimedTnt of a mod type (E4) added inside one of his
 * rule-1 scopes (MARKING_SCOPES, never his break session); a projectile whose owner assignment the packet proved, or an
 * ownerless projectile added inside such a scope (the unowned case); any other TraceableEntity or OwnableEntity he owns
 * (E5, EvokerFangs).
 * Rule 2, inside the tick bracket of his proven projectile (E3): the same kinds owned by him or by
 * nobody (an AreaEffectCloud and an owned effect only when his), at depth 1; a depth-1 entity never opens a bracket, so
 * proof is inherited once. A PrimedTnt mark also writes the TNT igniter mark (E2, rule 3). Masks: a command running
 * (Q4), an explosion removing blocks in that level, a suspended, foreign or other player's GF-SCOPE frame, a hit-back
 * (a RetaliationScope VICTIM frame or being-hurt entry open on the thread, P2-K8), and inside a bracket any
 * neighbour-changed callback or chunk task. Item entities, experience orbs and plain entities are never marked (the
 * turret risk). An entity with the bracket projectile's own UUID (its copy through a portal) is never its child.</p>
 *
 * <p><b>Bound.</b> A mark proves nothing after {@link #LAUNCH_PROOF_TICKS} game ticks, except on a PrimedTnt, whose
 * mark lasts the entity's own life (a long fuse). A marked projectile that came to rest (one whole tick without moving)
 * and then moved again loses its mark (build plan :896). The packet-proven projectile owner mark of
 * {@link NeoForgeProjectileActionAuditBridge} keeps its own unbounded meaning for direct hits.</p>
 *
 * <p><b>Brackets.</b> The tick bracket (E3) is the {@code Entity#tick} of a depth-0 marked projectile inside the bound
 * whose launcher is online; the strike bracket (E6) is one {@code Entity#thunderHit} of a marked bolt. Neither is ever
 * opened for an Iron's Spells or Ars Nouveau entity. Rule 4 (E8): a null-source explosion inside the tick bracket, or
 * inside his own unsuspended acting scope (use, use-on, player-action, interact, use tick, payload task or break
 * session; ACTING_SCOPES), names him (IMMEDIATE_SECONDARY); in a scope, on its block rows only. A break session is any
 * outermost destroyBlock call made with his player object (a machine's or a later-tick vein miner's too), so no kill
 * reader may take ACTING_SCOPES, a DESTROY frame or rule 4 as his own click or tick. E7 b credits entityless
 * explosion damage only to the entities of a vanilla explosion whose provenance rule 4 resolved to the launcher in the
 * same bracket (read at its {@code ExplosionEvent.Detonate}).</p>
 *
 * <p>An end crystal or TNT minecart's own blast names a player on its block rows only with exact attack or projectile hit proof.</p>
 *
 * <p>Attack removal (Owner 10:37 PM 12-19, Draconic #11 G): a null-source explosion set off, with no bracket open, inside
 * a real player's own open packet-bound attack frame whose target this attack removed and that explodes exactly at the
 * removed target's position (a Draconic Guardian Crystal broken by a melee hit) names him on its block rows
 * ({@link #attackRemovalExplosionActor}), and its damage to the entities of that blast, read at its detonate in the same
 * frame, is his kill (TNT_IGNITER, {@link #entitylessCredit}). Never inside a command, a hit-back, a masked launch or
 * while another explosion removes blocks.</p>
 *
 * <p>No kill credit ever comes from Minecraft's kill credit (p2gf-13 F3). Every hook-facing method catches
 * {@link Throwable}, counts it and answers "not proven", so the game's call always runs.</p>
 */
public final class NeoForgeLaunchEvidence {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000);
    private static final LongAdder NOT_CHECKED = new LongAdder();

    /** The lifetime bound of a mark that is not on a PrimedTnt: one minute at 20 ticks per second. */
    static final long LAUNCH_PROOF_TICKS = 1200L;
    /** The depth of a child added during a proven projectile's tick (rule 2): never passed on further. */
    static final int CHILD_DEPTH = 1;
    /** The most entities one tick bracket notes as hit (a piercing arrow). */
    static final int MAX_HITS = 8;

    /**
     * Rule 1's scopes, read by observeJoin and markForCurrentAction: the scopes whose ownerless adds and adapter marks
     * are the player's (never an attack, a break session, a steered tick, a vanilla menu button (MENU_BUTTON), a
     * ticket's later work or a grave sneak): his use, use-on, block-action and interact packets, his own item's use
     * tick, finish or release, and a server-bound custom payload's task (a mod key, or a mod screen's button sent as a
     * payload). Never DESTROY: an attack packet stores a launch context but opens no scope, so a break its on-hit code
     * makes with his player opens an outermost DESTROY frame, and what that break adds is not his.
     */
    static final Set<PlayerActionScopeRules.Kind> MARKING_SCOPES = EnumSet.of(
            PlayerActionScopeRules.Kind.USE,
            PlayerActionScopeRules.Kind.USE_ON,
            PlayerActionScopeRules.Kind.PLAYER_ACTION,
            PlayerActionScopeRules.Kind.INTERACT,
            PlayerActionScopeRules.Kind.PAYLOAD,
            PlayerActionScopeRules.Kind.USE_TICK);

    /**
     * Rule 4's scopes, read only by nullSourceExplosionActor: MARKING_SCOPES plus his own break session (DESTROY),
     * whose null-source explosions name him on their block rows (G-LAUNCH-SCOPES). A break session is any outermost
     * destroyBlock call made with his real, listed player object, which a machine or a later-tick vein miner can make,
     * so no kill reader may take this set, a DESTROY frame or nullSourceExplosionActor as his own click or tick.
     */
    static final Set<PlayerActionScopeRules.Kind> ACTING_SCOPES = EnumSet.of(
            PlayerActionScopeRules.Kind.USE,
            PlayerActionScopeRules.Kind.USE_ON,
            PlayerActionScopeRules.Kind.PLAYER_ACTION,
            PlayerActionScopeRules.Kind.INTERACT,
            PlayerActionScopeRules.Kind.DESTROY,
            PlayerActionScopeRules.Kind.PAYLOAD,
            PlayerActionScopeRules.Kind.USE_TICK);

    /**
     * G-LAUNCH-SCOPES: the part of MARKING_SCOPES that runs with no packet context, whose own player acts in rule 1 and
     * proves an owner assignment: his item's use tick, finish or release and a custom payload's task. A break session
     * is a rule-4 scope only (ACTING_SCOPES), so DESTROY is not here.
     */
    static final Set<PlayerActionScopeRules.Kind> SCOPE_ONLY_ACTING = EnumSet.of(
            PlayerActionScopeRules.Kind.PAYLOAD,
            PlayerActionScopeRules.Kind.USE_TICK);

    private static final ThreadLocal<Bracket> ACTIVE = new ThreadLocal<>();
    /** Open brackets on every thread: the hot paths read this first. */
    private static final AtomicInteger OPEN = new AtomicInteger();

    private NeoForgeLaunchEvidence() {
    }

    /**
     * Registers the join listener (LOWEST priority, cancelled joins skipped: a cancelled join added nothing) and the
     * detonate listener of E7 b (LOWEST, so it reads the affected list every other listener left).
     */
    public static void register(IEventBus bus) {
        bus.addListener(EventPriority.LOWEST, false, EntityJoinLevelEvent.class, NeoForgeLaunchEvidence::onEntityJoin);
        bus.addListener(EventPriority.LOWEST, false, ExplosionEvent.Detonate.class, NeoForgeLaunchEvidence::onDetonate);
    }

    // ----- the rule over one join's facts ---------------------------------------------------------------------------

    /** The kinds of joining entity a mark can be written on. */
    enum Shape {
        LIGHTNING,
        CLOUD,
        /** A PrimedTnt of a mod's type (rule 3, E4). */
        MOD_PRIMED_TNT,
        /** Vanilla {@code EntityType.TNT}. */
        VANILLA_PRIMED_TNT,
        PROJECTILE,
        /** Any other non-living TraceableEntity or OwnableEntity (E5, EvokerFangs). */
        OWNED_EFFECT,
        /** Living entities, item entities, experience orbs and plain entities: never marked. */
        NONE
    }

    /**
     * Rules 1 and 2 over the facts of one join, package-private for the rule tests. {@code owner} is the entity's
     * owner or cause at the add (null for none), {@code actor} the acting player (rule 1) or launcher (rule 2),
     * {@code child} whether the add runs inside his proven projectile's tick bracket, {@code ownerlessAllowed} whether
     * one of his rule-1 scopes (MARKING_SCOPES) is open and unmasked, and {@code proven} whether his packet or his own
     * use-tick or payload scope proved the projectile's owner assignment to him.
     */
    static boolean marks(Shape shape, Object owner, Object actor, boolean child, boolean ownerlessAllowed,
                         boolean proven) {
        if (shape == null || actor == null) return false;
        boolean his = owner != null && owner == actor;
        return switch (shape) {
            case LIGHTNING -> owner == null || his;
            case CLOUD, OWNED_EFFECT -> his;
            case MOD_PRIMED_TNT -> his || (owner == null && (child || ownerlessAllowed));
            case VANILLA_PRIMED_TNT -> his || (owner == null && child);
            case PROJECTILE -> child ? owner == null || his : (his && proven) || (owner == null && ownerlessAllowed);
            case NONE -> false;
        };
    }

    /** Whether a mark made at {@code markedAt} still proves at {@code now} (package-private for the bound tests). */
    static boolean withinBound(long markedAt, long now) {
        long age = now - markedAt;
        return age >= 0L && age <= LAUNCH_PROOF_TICKS;
    }

    static Shape shape(Entity entity) {
        if (entity == null || entity instanceof LivingEntity || entity instanceof ItemEntity
                || entity instanceof ExperienceOrb) {
            return Shape.NONE;
        }
        if (entity instanceof LightningBolt) return Shape.LIGHTNING;
        if (entity instanceof AreaEffectCloud) return Shape.CLOUD;
        if (entity instanceof PrimedTnt tnt) {
            return tnt.getType() == EntityType.TNT ? Shape.VANILLA_PRIMED_TNT : Shape.MOD_PRIMED_TNT;
        }
        if (entity instanceof Projectile) return Shape.PROJECTILE;
        if (entity instanceof TraceableEntity || entity instanceof OwnableEntity) return Shape.OWNED_EFFECT;
        return Shape.NONE;
    }

    private static Object owner(Entity entity, Shape shape) {
        return switch (shape) {
            case LIGHTNING -> ((LightningBolt) entity).getCause();
            case CLOUD -> ((AreaEffectCloud) entity).getOwner();
            case MOD_PRIMED_TNT, VANILLA_PRIMED_TNT -> ((PrimedTnt) entity).getOwner();
            case PROJECTILE -> ((Projectile) entity).getOwner();
            case OWNED_EFFECT -> entity instanceof TraceableEntity traceable
                    ? traceable.getOwner()
                    : ((OwnableEntity) entity).getOwner();
            case NONE -> null;
        };
    }

    // ----- the join -------------------------------------------------------------------------------------------------

    static void onEntityJoin(EntityJoinLevelEvent event) {
        try {
            if (event.loadedFromDisk()) return;
            observeJoin(event.getEntity(), event.getLevel());
        } catch (Throwable failure) {
            report("join", failure);
        }
    }

    /** One add: clears any earlier mark, then writes one when rule 1 or rule 2 proves the add the player's own. */
    static void observeJoin(Entity entity, Level level) {
        if (!(entity instanceof LaunchEvidenceCarrier carrier)) return;
        Shape shape = shape(entity);
        if (shape == Shape.NONE) return;
        if (carrier.eventtrail$launchPlayerId() != null) carrier.eventtrail$setLaunch(null, 0L, 0);
        if (spellEntity(entity)) return;
        if (!(level instanceof ServerLevel serverLevel) || !onServerThread(serverLevel)) return;
        if (CommandCreditGuard.active() || ExplosionRemovalAudit.removingBlocksNow(level)) return;
        // P2-K8: anything added inside a victim's hit-back is the victim's answer, never the attacker's launch.
        if (RetaliationScope.hitBackOpen()) return;

        ServerPlayer actor;
        boolean child;
        boolean ownerlessAllowed = false;
        Bracket bracket = innermost();
        if (bracket != null) {
            // Rule 2 only inside a proven projectile's own tick, unsuspended, not disturbed after rest, in its level;
            // a strike adds nothing, and the projectile itself (its portal copy has its UUID) is never its own child.
            if (bracket.kind != Bracket.Kind.TICK || !bracket.proves() || bracket.self(entity)
                    || bracket.level != level) {
                return;
            }
            actor = onlinePlayer(serverLevel.getServer(), bracket.launcherId);
            child = true;
        } else {
            actor = NeoForgeProjectileActionAuditBridge.actingPlayer();
            // G-LAUNCH-SCOPES: with no packet context on this thread, his own use-tick or payload scope acts for him.
            if (actor == null) actor = scopeActor(level);
            if (actor == null || actor.level() != level) return;
            child = false;
            // Never his break session: an attack's on-hit break opens a DESTROY frame under the attack's context.
            ownerlessAllowed = PlayerActionScopes.launchActor(MARKING_SCOPES) == actor;
        }
        if (actor == null || !realPlayer(actor) || PlayerActionScopes.masksLaunch(actor.getUUID())) return;

        boolean proven = shape == Shape.PROJECTILE
                && entity instanceof ProjectileActionEvidenceCarrier projectileCarrier
                && actor.getUUID().equals(projectileCarrier.eventtrail$getActionLauncherId());
        if (!marks(shape, owner(entity, shape), actor, child, ownerlessAllowed, proven)) return;
        write(entity, carrier, actor.getUUID(), level.getGameTime(), child ? CHILD_DEPTH : 0);
    }

    private static void write(Entity entity, LaunchEvidenceCarrier carrier, UUID playerId, long gameTime, int depth) {
        carrier.eventtrail$setLaunch(playerId, gameTime, depth);
        // E2 and rule 3: a marked PrimedTnt is lit by him, read where vanilla TNT's igniter mark is read.
        if (entity instanceof PrimedTnt && entity instanceof TntActionEvidenceCarrier igniter) {
            igniter.eventtrail$setActionIgniterId(playerId);
        }
    }

    /** Clears the launch mark (an unproven owner change of a projectile). Never throws. */
    static void clear(Entity entity) {
        try {
            if (entity instanceof LaunchEvidenceCarrier carrier && carrier.eventtrail$launchPlayerId() != null) {
                carrier.eventtrail$setLaunch(null, 0L, 0);
            }
        } catch (Throwable failure) {
            report("clear", failure);
        }
    }

    // ----- reading a mark -------------------------------------------------------------------------------------------

    /**
     * The player a mark on {@code entity} still names, or null: a non-living, non-spell entity whose mark is inside
     * the bound or, on a PrimedTnt, whose igniter mark is the same player (the entity's own life).
     */
    static UUID launcherOf(Entity entity) {
        if (!(entity instanceof LaunchEvidenceCarrier carrier)) return null;
        UUID playerId = carrier.eventtrail$launchPlayerId();
        if (playerId == null || entity instanceof LivingEntity || spellEntity(entity)) return null;
        if (entity instanceof PrimedTnt) {
            return entity instanceof TntActionEvidenceCarrier igniter
                    && playerId.equals(igniter.eventtrail$getActionIgniterId()) ? playerId : null;
        }
        return withinBound(carrier.eventtrail$launchGameTime(), entity.level().getGameTime()) ? playerId : null;
    }

    /** Whether a mark on {@code entity} still names {@code playerId}. Never throws. */
    static boolean markedBy(Entity entity, UUID playerId) {
        try {
            return playerId != null && playerId.equals(launcherOf(entity));
        } catch (Throwable failure) {
            report("read", failure);
            return false;
        }
    }

    /** Rule 3: a PrimedTnt of any type counts like vanilla TNT once GF-LAUNCH marked it. */
    static boolean countsLikeVanillaTnt(PrimedTnt tnt) {
        try {
            return launcherOf(tnt) != null;
        } catch (Throwable failure) {
            report("read", failure);
            return false;
        }
    }

    /**
     * E5 and the explosion side of rule 1: a non-living, non-projectile entity marked by {@code playerId} as the
     * direct entity of damage he causes (an AreaEffectCloud, EvokerFangs, an owned mod effect). Never a PrimedTnt,
     * whose credit stays on the TNT rules. Never throws.
     */
    static boolean provesEffect(Entity entity, UUID playerId) {
        return !(entity instanceof Projectile) && !(entity instanceof PrimedTnt) && markedBy(entity, playerId);
    }

    /** A kill credit a GF-LAUNCH reader gives: the online real player and the kind. */
    record Credit(ServerPlayer player, EntityKillAttribution.ProvenanceKind kind) {
    }

    /**
     * E4, E5 and the unowned case: damage whose direct entity carries a mark and whose causing entity is null. A
     * PrimedTnt, or a non-projectile's explosion, is TNT_IGNITER; anything else PLAYER_PROJECTILE. The player must be
     * online and real. Empty inside a command. Never throws.
     */
    static Optional<Credit> markedDirectCredit(Entity direct, DamageSource source) {
        try {
            if (direct == null || source == null || CommandCreditGuard.active()) return Optional.empty();
            UUID playerId = launcherOf(direct);
            if (playerId == null || !(direct.level() instanceof ServerLevel level)) return Optional.empty();
            ServerPlayer player = onlinePlayer(level.getServer(), playerId);
            if (player == null) return Optional.empty();
            boolean tnt = direct instanceof PrimedTnt
                    || (!(direct instanceof Projectile) && source.is(DamageTypeTags.IS_EXPLOSION));
            return Optional.of(new Credit(player, tnt
                    ? EntityKillAttribution.ProvenanceKind.TNT_IGNITER
                    : EntityKillAttribution.ProvenanceKind.PLAYER_PROJECTILE));
        } catch (Throwable failure) {
            report("read", failure);
            return Optional.empty();
        }
    }

    /**
     * E6 and E7: damage with no direct and no causing entity to {@code victim}, inside this thread's innermost bracket.
     * A strike bracket credits LIGHTNING_BOLT damage to the struck entity (E6). A tick bracket not disturbed after rest
     * credits any such damage to an entity its projectile hit (E7 a), and explosion damage to an entity of the vanilla
     * explosion whose provenance rule 4 resolved to the launcher at its detonate in this bracket (E7 b, build plan
     * :4773), while the bracket is unsuspended and no other explosion removes blocks. All PLAYER_PROJECTILE, to the
     * online launcher. Damage on any later tick (burning, wither) is outside every bracket and never credited (P2-K6).
     * The hit-back mask is not asked here: the victim's own being-hurt entry is open during its own death. With no
     * bracket open, the very damage source of the blast an attack removal set off in this thread's open attack frame
     * ({@link #onDetonate}), to an entity of that blast, is that player's kill, TNT_IGNITER (an explosive kill, as a
     * marked non-projectile's explosion is). Never throws.
     */
    static Optional<Credit> entitylessCredit(LivingEntity victim, DamageSource source) {
        if (victim == null || source == null) return Optional.empty();
        if (OPEN.get() == 0 && !EntityRemovalKills.attackFrameOpen()) return Optional.empty();
        try {
            if (CommandCreditGuard.active()) return Optional.empty();
            Bracket bracket = OPEN.get() == 0 ? null : innermost();
            if (bracket == null) return attackBlastCredit(victim, source);
            if (bracket.level != victim.level()) return Optional.empty();
            boolean credited = switch (bracket.kind) {
                case STRIKE -> bracket.struck == victim && source.is(DamageTypes.LIGHTNING_BOLT);
                case TICK -> !bracket.disturbed() && (bracket.hit(victim)
                        || (source.is(DamageTypeTags.IS_EXPLOSION) && bracket.suspended == 0
                        && bracket.inBlast(victim) && !ExplosionRemovalAudit.removingBlocksNow(bracket.level)));
            };
            if (!credited) return Optional.empty();
            ServerPlayer player = onlinePlayer(bracket.level.getServer(), bracket.launcherId);
            return player == null
                    ? Optional.empty()
                    : Optional.of(new Credit(player, EntityKillAttribution.ProvenanceKind.PLAYER_PROJECTILE));
        } catch (Throwable failure) {
            report("read", failure);
            return Optional.empty();
        }
    }

    /**
     * The player out of whose own proven projectile's flight the bolt came that is striking on this thread in this moment
     * ({@link #CHILD_DEPTH}; such a child opens no bracket but its strike), for damage that names no entity; null for anything
     * else. A bolt that was only added in the player's click is not enough here: a server script can do that, too. It proves no
     * kill by itself: the caller ({@link CountedKills}) goes on to the death rules, and they credit only LIGHTNING_BOLT damage
     * to the very entity this strike hits, outside a command, to a player who is online ({@link #entitylessCredit}).
     */
    static UUID strikingNow(DamageSource source) {
        if (source.getDirectEntity() != null || source.getEntity() != null) return null;
        Bracket bracket = OPEN.get() == 0 ? null : innermost();
        if (bracket == null || !(bracket.entity instanceof LaunchEvidenceCarrier bolt)) return null;
        // Only its cause says who called it: the mob that is hit, say, can call one in that flight, too. Read now, because
        // Channeling sets the cause after the bolt joined.
        if (!(bracket.entity instanceof LightningBolt lightning) || lightning.getCause() == null
                || !bracket.launcherId.equals(lightning.getCause().getUUID())) return null;
        return bolt.eventtrail$launchDepth() == CHILD_DEPTH ? bracket.launcherId : null;
    }

    /**
     * Rule 4 and E8: the player a null-source explosion set off now names, or null: the launcher inside an
     * unsuspended tick bracket not disturbed after rest, or the player of his own unsuspended acting scope
     * (ACTING_SCOPES, his break session included); never inside a command, a strike, a hit-back (P2-K8) or while
     * another explosion removes blocks in the bracket's level (or, with no bracket, the player's). In a scope it names
     * the blast's block rows only: a break session may be a machine's or a later-tick break with his player object, so
     * no kill reader may take its answer as his own click or tick. Never throws.
     */
    static ServerPlayer nullSourceExplosionActor() {
        try {
            if (CommandCreditGuard.active() || RetaliationScope.hitBackOpen()) return null;
            Bracket bracket = OPEN.get() == 0 ? null : innermost();
            ServerPlayer player;
            Level level;
            if (bracket != null) {
                if (bracket.kind != Bracket.Kind.TICK || !bracket.proves()) return null;
                player = onlinePlayer(bracket.level.getServer(), bracket.launcherId);
                level = bracket.level;
            } else {
                player = PlayerActionScopes.launchActor(ACTING_SCOPES);
                level = player == null ? null : player.level();
            }
            if (player == null || !realPlayer(player) || PlayerActionScopes.masksLaunch(player.getUUID())) return null;
            return ExplosionRemovalAudit.removingBlocksNow(level) ? null : player;
        } catch (Throwable failure) {
            report("explosion", failure);
            return null;
        }
    }

    /**
     * An end crystal's or TNT minecart's own explosion (exact vanilla classes): the player of his own unsuspended tick
     * bracket whose projectile hit that very entity, or, with no bracket, the player of his open packet-bound attack
     * frame on it; never inside a command (either form: the guard's depth or the mod-command depth, as
     * CommandPresence.inCommand() reads them), a hit-back, a masked launch or while another explosion removes blocks.
     * Anything else is nobody (the ghast rule). Never throws.
     */
    static ServerPlayer contactExplosionActor(Entity direct) {
        try {
            if (direct == null || (direct.getClass() != EndCrystal.class && direct.getClass() != MinecartTNT.class)) return null;
            if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()) return null;
            Bracket bracket = OPEN.get() == 0 ? null : innermost();
            ServerPlayer player;
            if (bracket != null) {
                if (bracket.kind != Bracket.Kind.TICK || !bracket.proves() || !bracket.hit(direct)) return null;
                player = onlinePlayer(bracket.level.getServer(), bracket.launcherId);
            } else {
                player = EntityRemovalKills.attackingNow(direct);
            }
            if (player == null || !realPlayer(player) || PlayerActionScopes.masksLaunch(player.getUUID())) return null;
            return ExplosionRemovalAudit.removingBlocksNow(direct.level()) ? null : player;
        } catch (Throwable failure) {
            report("contact", failure);
            return null;
        }
    }

    /**
     * Attack removal (Draconic #11 G): the player of this thread's open packet-bound attack frame when no bracket is
     * open, the frame's own target was removed in this attack (the removal seen and committed) and {@code explosion}
     * is centred exactly on that removed target in {@code level} (a Guardian Crystal's {@code hurt} discards it, then
     * explodes with no source at its own coordinates). Never inside a command (either form), a hit-back, a masked
     * launch or while another explosion removes blocks in {@code level}; a null level or explosion is nobody. The
     * caller asks only for an explosion with no direct and no indirect source. Never throws.
     */
    static ServerPlayer attackRemovalExplosionActor(Level level, Explosion explosion) {
        try {
            if (level == null || explosion == null) return null;
            if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()) return null;
            if (OPEN.get() > 0 && innermost() != null) return null;
            ServerPlayer player = EntityRemovalKills.attackRemovedNow(level, explosion.center());
            if (player == null || !realPlayer(player) || PlayerActionScopes.masksLaunch(player.getUUID())) return null;
            return ExplosionRemovalAudit.removingBlocksNow(level) ? null : player;
        } catch (Throwable failure) {
            report("attack removal", failure);
            return null;
        }
    }

    /**
     * The attack-removal kill read of {@link #entitylessCredit}: the own damage source of the blast kept in this
     * thread's open attack frame, outside every command, to an entity of that blast, while no other explosion removes
     * blocks in the victim's level; the frame's player online, listed and real. Another explosion's damage to the same
     * entity names nobody. TNT_IGNITER. Never throws (the caller catches).
     */
    private static Optional<Credit> attackBlastCredit(LivingEntity victim, DamageSource source) {
        if (!source.is(DamageTypeTags.IS_EXPLOSION) || CommandPresence.inCommand()) return Optional.empty();
        ServerPlayer player = EntityRemovalKills.attackBlastPlayer(victim, source);
        if (player == null || !realPlayer(player) || onlinePlayer(player.server, player.getUUID()) != player) {
            return Optional.empty();
        }
        if (ExplosionRemovalAudit.removingBlocksNow(victim.level())) return Optional.empty();
        return Optional.of(new Credit(player, EntityKillAttribution.ProvenanceKind.TNT_IGNITER));
    }

    /**
     * 9141, an item frame hit by {@code projectile}: the player who shot or threw it, or null. Only inside that very
     * projectile's own unsuspended tick bracket (so its launch is proven to an online, real, listed player) after it hit
     * {@code target}; never inside a command, a hit-back, a masked launch or while an explosion removes blocks. That
     * player may be in another dimension by now: the proof is the launch. Never throws.
     */
    static ServerPlayer shooterAt(Projectile projectile, Entity target) {
        if (OPEN.get() == 0 || projectile == null || target == null) return null;
        try {
            if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()) return null;
            Bracket bracket = innermost();
            if (bracket == null || bracket.kind != Bracket.Kind.TICK || bracket.entity != projectile
                    || !bracket.proves() || !bracket.hit(target) || bracket.level != target.level()) {
                return null;
            }
            ServerPlayer player = onlinePlayer(bracket.level.getServer(), bracket.launcherId);
            if (player == null || PlayerActionScopes.masksLaunch(player.getUUID())) return null;
            return ExplosionRemovalAudit.removingBlocksNow(bracket.level) ? null : player;
        } catch (Throwable failure) {
            report("shot", failure);
            return null;
        }
    }

    /**
     * Whether {@code projectile} names a real player at all: its launch mark, its packet-proven launcher or its owner.
     * Only to count a hit that no proof credits (a dispenser's and a skeleton's name nobody). Never throws.
     */
    static boolean namesAPlayer(Projectile projectile) {
        try {
            if (projectile == null) return false;
            if (projectile instanceof LaunchEvidenceCarrier carrier && carrier.eventtrail$launchPlayerId() != null) return true;
            if (projectile instanceof ProjectileActionEvidenceCarrier carrier
                    && carrier.eventtrail$getActionLauncherId() != null) return true;
            return projectile.getOwner() instanceof ServerPlayer owner && !NeoForgePlayerProvenance.isSynthetic(owner);
        } catch (Throwable failure) {
            report("shot", failure);
            return false;
        }
    }

    /**
     * G-LAUNCH-SCOPES: the player of this thread's own open use-tick or payload scope, when no packet context is stored on
     * this thread at all (an invalidated one never falls back), no bracket is open, and no command, hit-back or other
     * explosion removing blocks in {@code level} is running. He is real and listed, not removed, on his own server thread
     * and in {@code level}; his scope is unsuspended and no foreign handle runs in it (launchActor). Null otherwise.
     * Never throws.
     */
    static ServerPlayer scopeActor(Level level) {
        try {
            if (level == null || NeoForgeProjectileActionAuditBridge.actionContextPresent()) return null;
            if (OPEN.get() > 0 && innermost() != null) return null;
            if (CommandCreditGuard.active() || RetaliationScope.hitBackOpen()) return null;
            ServerPlayer player = PlayerActionScopes.launchActor(SCOPE_ONLY_ACTING);
            if (player == null || player.isRemoved() || !player.server.isSameThread() || player.level() != level
                    || !realPlayer(player)) {
                return null;
            }
            return ExplosionRemovalAudit.removingBlocksNow(level) ? null : player;
        } catch (Throwable failure) {
            report("scope", failure);
            return null;
        }
    }

    /**
     * G-LAUNCH-SCOPES, the owner proof with no packet: the UUID of {@link #scopeActor} when {@code owner} is that very
     * player and {@code projectile} is not yet added to its level; null otherwise. Never throws.
     */
    static UUID scopeLauncherFor(Projectile projectile, Entity owner) {
        try {
            if (projectile == null || !(owner instanceof ServerPlayer) || projectile.isAddedToLevel()) return null;
            ServerPlayer player = scopeActor(projectile.level());
            return player != null && owner == player ? player.getUUID() : null;
        } catch (Throwable failure) {
            report("scope", failure);
            return null;
        }
    }

    /**
     * E7 b (build plan :4773): at a vanilla explosion's detonate (inside {@code Explosion#explode}, before its damage)
     * inside a tick bracket, keeps the affected entities when the explosion has no source entity and its provenance
     * (rule 4) resolves to the launcher; otherwise keeps none. Each detonate in the bracket replaces the last. With no
     * bracket open, the same for this thread's open attack frame ({@link #attackDetonate}).
     */
    static void onDetonate(ExplosionEvent.Detonate event) {
        if (OPEN.get() == 0) {
            if (EntityRemovalKills.attackFrameOpen()) attackDetonate(event);
            return;
        }
        try {
            Bracket bracket = innermost();
            if (bracket == null) {
                if (EntityRemovalKills.attackFrameOpen()) attackDetonate(event);
                return;
            }
            if (bracket.kind != Bracket.Kind.TICK) return;
            bracket.blast = null;
            Explosion explosion = event.getExplosion();
            if (explosion == null || event.getLevel() != bracket.level || !bracket.proves()
                    || explosion.getDirectSourceEntity() != null || explosion.getIndirectSourceEntity() != null) {
                return;
            }
            Optional<ActorProvenance> actor = ExplosionCause.of(explosion);
            if (actor.isEmpty() || actor.get().actorKind() != ActorProvenance.ActorKind.PLAYER
                    || !bracket.launcherId.equals(actor.get().playerId())) {
                return;
            }
            List<Entity> affected = event.getAffectedEntities();
            bracket.blast = affected == null ? null : new ArrayList<>(affected);
        } catch (Throwable failure) {
            report("detonate", failure);
        }
    }

    /**
     * Attack removal (Draconic #11 G), at a detonate with no bracket open inside this thread's open attack frame: keeps
     * the affected entities and the explosion's own damage source in the frame when the explosion has no source entity
     * and both the attack-removal rule and the explosion's whole provenance (its block rows' actor) name the frame's
     * player; otherwise, or when that damage source cannot be read, clears the frame's blast. Each detonate in the
     * frame replaces the last. Never throws.
     */
    private static void attackDetonate(ExplosionEvent.Detonate event) {
        ServerPlayer kept = null;
        List<Entity> affected = null;
        DamageSource damage = null;
        try {
            Explosion explosion = event.getExplosion();
            Level level = event.getLevel();
            if ((Object) explosion instanceof ExplosionDamageCarrier own && explosion.getDirectSourceEntity() == null
                    && explosion.getIndirectSourceEntity() == null) {
                ServerPlayer player = attackRemovalExplosionActor(level, explosion);
                if (player != null) {
                    Optional<ActorProvenance> actor = ExplosionCause.of(level, explosion);
                    if (actor.isPresent() && actor.get().actorKind() == ActorProvenance.ActorKind.PLAYER
                            && player.getUUID().equals(actor.get().playerId())) {
                        kept = player;
                        affected = event.getAffectedEntities();
                        damage = own.eventtrail$blastDamage();
                    }
                }
            }
        } catch (Throwable failure) {
            report("detonate", failure);
            kept = null;
            affected = null;
        }
        EntityRemovalKills.keepAttackBlast(kept, affected, damage);
    }

    /** The online, listed, real player of {@code entity}'s mark (E4, E5 explosions), or null. Never throws. */
    static ServerPlayer markedLauncher(Entity entity) {
        try {
            UUID playerId = launcherOf(entity);
            if (playerId == null || !(entity.level() instanceof ServerLevel level)) return null;
            return onlinePlayer(level.getServer(), playerId);
        } catch (Throwable failure) {
            report("read", failure);
            return null;
        }
    }

    // ----- the adapter side (build plan :486, :6215) ----------------------------------------------------------------

    /**
     * The one launch ticket type for every adapter: an in-memory ticket for ExplosionRemovalAudit.Cause.fromTicket
     * whose actor is the player of {@code entity}'s mark, immediate-secondary. It answers the neutral label once the
     * entity is gone, its mark changed or the player left. Empty when no mark proves now. Never throws.
     */
    public static Optional<ExplosionRemovalAudit.LaunchTicket> ticket(Entity entity, String neutralLabel) {
        try {
            ServerPlayer player = markedLauncher(entity);
            if (player == null) return Optional.empty();
            UUID playerId = player.getUUID();
            MinecraftServer server = player.server;
            Optional<ActorProvenance> actor = ExplosionActorProvenance.playerIdentity(playerId,
                    player.getName().getString(), false, ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                    ActorTexts.BLAST_BY_PLAYER);
            if (actor.isEmpty() || actor.get().actorKind() != ActorProvenance.ActorKind.PLAYER) return Optional.empty();
            return Optional.of(new ExplosionRemovalAudit.LaunchTicket(actor.get(), neutralLabel,
                    () -> !entity.isRemoved() && playerId.equals(launcherOf(entity))
                            && onlinePlayer(server, playerId) != null));
        } catch (Throwable failure) {
            report("ticket", failure);
            return Optional.empty();
        }
    }

    /**
     * Draconic #11 M2 (Owner 10:37 PM 12-19): the block-entity twin of {@link #ticket(Entity, String)}. A ticket for the
     * player of this thread's own unsuspended acting scope (ACTING_SCOPES, his break session included: rule 4's scope
     * set), asked while his action makes {@code owner} certain to explode later (a Draconic reactor core set
     * BEYOND_HOPE inside his break of a component). Every mask {@link #nullSourceExplosionActor} applies: never inside a
     * command (either form), a hit-back, an open bracket, a masked launch or while another explosion removes blocks in
     * the owner's level; the player real, listed and in the owner's level; the owner not removed, in a server level, on
     * its server thread. Empty otherwise. The ticket names him on block rows only (no kill reader reads it). Never
     * throws.
     */
    public static Optional<BlockTicket> blockTicket(BlockEntity owner, String neutralLabel) {
        try {
            if (owner == null || owner.isRemoved() || !(owner.getLevel() instanceof ServerLevel level)
                    || !onServerThread(level)) {
                return Optional.empty();
            }
            if (CommandPresence.inCommand() || RetaliationScope.hitBackOpen()) return Optional.empty();
            if (OPEN.get() > 0 && innermost() != null) return Optional.empty();
            ServerPlayer player = PlayerActionScopes.provenBreakActor(ACTING_SCOPES);
            if (player == null || !realPlayer(player) || PlayerActionScopes.masksLaunch(player.getUUID())
                    || player.level() != level) {
                return Optional.empty();
            }
            if (ExplosionRemovalAudit.removingBlocksNow(level)) return Optional.empty();
            Optional<ActorProvenance> actor = ExplosionActorProvenance.playerIdentity(player.getUUID(),
                    player.getName().getString(), false, ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                    ActorTexts.BLAST_BY_PLAYER);
            if (actor.isEmpty() || actor.get().actorKind() != ActorProvenance.ActorKind.PLAYER) return Optional.empty();
            return Optional.of(new BlockTicket(actor.get(), neutralLabel, owner, level, player.getUUID(),
                    player.server));
        } catch (Throwable failure) {
            report("block ticket", failure);
            return Optional.empty();
        }
    }

    /**
     * For a per-mod adapter's hook on a mod entity that is no Projectile, PrimedTnt, LightningBolt, AreaEffectCloud,
     * TraceableEntity or OwnableEntity (a plain Entity holding only an owner UUID, MissileThrusterEntity): marks it at
     * depth 0 for the player of this thread's packet only when {@code ownerId}, the owner the mod gave it, is that
     * player and one of his rule-1 scopes (MARKING_SCOPES; with no packet, his use-tick or payload scope) is open and
     * unmasked (build plan :6215, :6216; never an attack packet or a break session). Rule 1's masks apply, the hit-back
     * mask included, and only while the entity is not yet added. A living entity is never marked. Returns whether it
     * marked. Never throws.
     */
    public static boolean markForCurrentAction(Entity entity, UUID ownerId) {
        try {
            if (ownerId == null || !(entity instanceof LaunchEvidenceCarrier carrier) || entity instanceof LivingEntity
                    || entity instanceof ItemEntity || entity instanceof ExperienceOrb
                    || entity.isAddedToLevel() || spellEntity(entity)) {
                return false;
            }
            Level level = entity.level();
            if (!(level instanceof ServerLevel serverLevel) || !onServerThread(serverLevel)) return false;
            if (OPEN.get() > 0 && innermost() != null) return false;
            if (CommandCreditGuard.active() || ExplosionRemovalAudit.removingBlocksNow(level)) return false;
            if (RetaliationScope.hitBackOpen()) return false;
            ServerPlayer actor = NeoForgeProjectileActionAuditBridge.actingPlayer();
            if (actor == null) actor = scopeActor(level);
            // launchActor answers only his own rule-1 scope, unsuspended and with no Foreign handle (rule 1's mask).
            if (actor == null || actor.level() != level || !realPlayer(actor) || !ownerId.equals(actor.getUUID())
                    || PlayerActionScopes.launchActor(MARKING_SCOPES) != actor) {
                return false;
            }
            write(entity, carrier, actor.getUUID(), level.getGameTime(), 0);
            return true;
        } catch (Throwable failure) {
            report("adapter", failure);
            return false;
        }
    }

    // ----- brackets -------------------------------------------------------------------------------------------------

    /**
     * E3: the tick bracket of a depth-0 marked projectile inside the bound whose launcher is online. A projectile that
     * came to rest and has moved since (a piston, a broken wall, another entity) loses its mark here and opens nothing
     * (build plan :896). Never throws.
     */
    public static Bracket openTick(Entity entity) {
        try {
            if (!(entity instanceof LaunchEvidenceCarrier carrier) || carrier.eventtrail$launchPlayerId() == null) {
                return Bracket.NOOP;
            }
            if (!(entity instanceof Projectile) || carrier.eventtrail$launchDepth() != 0 || entity.isRemoved()) {
                return Bracket.NOOP;
            }
            Vec3 at = entity.position();
            Vec3 rest = carrier.eventtrail$launchRest();
            if (rest != null && !rest.equals(at)) {
                // Came to rest, then disturbed again between ticks: the proof ends.
                carrier.eventtrail$setLaunch(null, 0L, 0);
                return Bracket.NOOP;
            }
            UUID launcher = launcherOf(entity);
            if (launcher == null || !(entity.level() instanceof ServerLevel level) || !onServerThread(level)) {
                return Bracket.NOOP;
            }
            if (onlinePlayer(level.getServer(), launcher) == null) return Bracket.NOOP;
            return push(Bracket.Kind.TICK, entity, launcher, null, level, at, rest != null);
        } catch (Throwable failure) {
            report("tick", failure);
            return Bracket.NOOP;
        }
    }

    /** E6: one strike of a marked bolt on {@code struck}. Never throws. */
    public static Bracket openStrike(LightningBolt bolt, Entity struck) {
        try {
            if (!(bolt instanceof LaunchEvidenceCarrier carrier) || carrier.eventtrail$launchPlayerId() == null
                    || struck == null) {
                return Bracket.NOOP;
            }
            UUID launcher = launcherOf(bolt);
            if (launcher == null || !(bolt.level() instanceof ServerLevel level) || !onServerThread(level)) {
                return Bracket.NOOP;
            }
            if (onlinePlayer(level.getServer(), launcher) == null) return Bracket.NOOP;
            return push(Bracket.Kind.STRIKE, bolt, launcher, struck, level, null, false);
        } catch (Throwable failure) {
            report("strike", failure);
            return Bracket.NOOP;
        }
    }

    /** E7 a: the entity a projectile hits while its own tick bracket is the innermost. Never throws. */
    public static void noteHit(Projectile projectile, HitResult result) {
        if (OPEN.get() == 0) return;
        try {
            Bracket bracket = innermost();
            if (bracket == null || bracket.kind != Bracket.Kind.TICK || bracket.entity != projectile) return;
            if (result instanceof EntityHitResult hit && hit.getEntity() != null && bracket.hits.size() < MAX_HITS) {
                bracket.hits.add(hit.getEntity());
            }
        } catch (Throwable failure) {
            report("hit", failure);
        }
    }

    /**
     * GF-SCOPE's neighbour and chunk-task masks inside a bracket: while one runs, no child is marked and no explosion is
     * credited. Returns whether a bracket was suspended; only then is {@link #resumeBracket} called. Never throws.
     */
    public static boolean suspendBracket() {
        if (OPEN.get() == 0) return false;
        try {
            Bracket bracket = innermost();
            if (bracket == null) return false;
            bracket.suspended++;
            return true;
        } catch (Throwable failure) {
            report("suspend", failure);
            return false;
        }
    }

    /** Ends one suspension that returned true. Never throws. */
    public static void resumeBracket() {
        try {
            Bracket bracket = ACTIVE.get();
            if (bracket != null && bracket.suspended > 0) bracket.suspended--;
        } catch (Throwable failure) {
            report("resume", failure);
        }
    }

    private static Bracket push(Bracket.Kind kind, Entity entity, UUID launcher, Entity struck, ServerLevel level,
                                Vec3 openedAt, boolean restedAtOpen) {
        Bracket bracket = new Bracket(kind, entity, launcher, struck, level, ACTIVE.get(), openedAt, restedAtOpen);
        OPEN.incrementAndGet();
        bracket.counted = true;
        try {
            ACTIVE.set(bracket);
        } catch (Throwable failure) {
            // A set that threw (after storing, say) leaves a closed, unarmed bracket that proves nothing.
            bracket.closed = true;
            bracket.counted = false;
            OPEN.decrementAndGet();
            throw failure;
        }
        // KL-60: armed only once the set has returned.
        bracket.armed = true;
        return bracket;
    }

    /** The innermost armed, open bracket of this thread, or null. */
    private static Bracket innermost() {
        Bracket bracket = ACTIVE.get();
        return bracket == null || !bracket.armed || bracket.closed ? null : bracket;
    }

    /** Whether a bracket is open on this thread (for tests and the hot paths). */
    static boolean bracketOpen() {
        return OPEN.get() > 0 && innermost() != null;
    }

    /**
     * Draconic #11 M2: a player's proof bound to one block entity, made only by {@link #blockTicket}. In memory only, weakly
     * held (a stored ticket never keeps its block entity alive). {@link #ticket} answers the player while that very
     * block entity is still the one loaded at its position in its level and the player is online; {@link #handOn}
     * passes the proof on, while it still holds, to work the owner's own action started (a meltdown's removal process,
     * which outlives the core block), alive while the player is online. Never throws.
     */
    public static final class BlockTicket {
        private final ActorProvenance actor;
        private final String neutralLabel;
        private final WeakReference<BlockEntity> owner;
        private final WeakReference<ServerLevel> level;
        private final BlockPos at;
        private final UUID playerId;
        private final MinecraftServer server;

        private BlockTicket(ActorProvenance actor, String neutralLabel, BlockEntity owner, ServerLevel level,
                            UUID playerId, MinecraftServer server) {
            this.actor = actor;
            this.neutralLabel = neutralLabel;
            this.owner = new WeakReference<>(owner);
            this.level = new WeakReference<>(level);
            this.at = owner.getBlockPos().immutable();
            this.playerId = playerId;
            this.server = server;
        }

        /** The launch ticket for the owner's own explosion: the player while {@link #live()} holds. */
        public ExplosionRemovalAudit.LaunchTicket ticket() {
            return new ExplosionRemovalAudit.LaunchTicket(actor, neutralLabel, this::live);
        }

        /**
         * A launch ticket for work the owner's explosion hands on (outliving the owner block): present only while this
         * ticket still holds and no command runs; it then names the player while he is online.
         */
        public Optional<ExplosionRemovalAudit.LaunchTicket> handOn() {
            try {
                if (CommandPresence.inCommand() || !live()) return Optional.empty();
                return Optional.of(new ExplosionRemovalAudit.LaunchTicket(actor, neutralLabel,
                        () -> onlinePlayer(server, playerId) != null));
            } catch (Throwable failure) {
                report("hand on", failure);
                return Optional.empty();
            }
        }

        /** The very owner, not removed, still in its level, its chunk loaded and still the one at its position. */
        boolean live() {
            BlockEntity entity = owner.get();
            ServerLevel world = level.get();
            return entity != null && world != null && !entity.isRemoved() && entity.getLevel() == world
                    && world.hasChunkAt(at) && world.getBlockEntity(at) == entity
                    && onlinePlayer(server, playerId) != null;
        }
    }

    /**
     * Whether {@code projectile}'s own tick is the innermost bracket of this thread and still proves: nothing suspends
     * it, and a projectile that lay still when the tick began has not moved since.
     */
    static boolean inOwnProvenTick(Projectile projectile) {
        if (OPEN.get() == 0 || projectile == null) return false;
        Bracket bracket = innermost();
        return bracket != null && bracket.entity == projectile && bracket.proves();
    }

    /** One open bracket: a proven projectile's tick or a marked bolt's strike. */
    public static final class Bracket implements AutoCloseable {
        enum Kind { TICK, STRIKE }

        static final Bracket NOOP = new Bracket(null, null, null, null, null, null, null, false);

        final Kind kind;
        final Entity entity;
        final UUID launcherId;
        final Entity struck;
        final ServerLevel level;
        final Bracket previous;
        final List<Entity> hits = new ArrayList<>(1);
        /** The tick projectile's position at open (null when unknown) and whether it was at rest then. */
        final Vec3 openedAt;
        final boolean restedAtOpen;
        /** E7 b: the affected entities of the last detonate in this bracket that rule 4 resolved to the launcher. */
        List<Entity> blast;
        int suspended;
        boolean counted;
        boolean armed;
        boolean closed;

        private Bracket(Kind kind, Entity entity, UUID launcherId, Entity struck, ServerLevel level,
                        Bracket previous, Vec3 openedAt, boolean restedAtOpen) {
            this.kind = kind;
            this.entity = entity;
            this.launcherId = launcherId;
            this.struck = struck;
            this.level = level;
            this.previous = previous;
            this.openedAt = openedAt;
            this.restedAtOpen = restedAtOpen;
        }

        boolean hit(Entity victim) {
            for (Entity hit : hits) {
                if (hit == victim) return true;
            }
            return false;
        }

        boolean inBlast(Entity victim) {
            List<Entity> affected = blast;
            if (affected == null) return false;
            for (Entity entity : affected) {
                if (entity == victim) return true;
            }
            return false;
        }

        /** Build plan :896: it was at rest when this tick began and has moved during it. */
        boolean disturbed() {
            return restedAtOpen && entity != null && !Objects.equals(entity.position(), openedAt);
        }

        /** A child, a null-source explosion or a blast may be credited now: unsuspended and not disturbed. */
        boolean proves() {
            return suspended == 0 && !disturbed();
        }

        /** The bracket's own projectile, or its copy through a portal (the same UUID): never its own child. */
        boolean self(Entity other) {
            if (other == entity) return true;
            UUID own = entity == null ? null : entity.getUUID();
            return own != null && own.equals(other.getUUID());
        }

        /**
         * At the tick's end (build plan :896): a projectile that did not move in this tick has come to rest there; one
         * that was at rest and moved has been disturbed again and loses its mark. Never throws.
         */
        private void settle() {
            try {
                if (kind != Kind.TICK || openedAt == null || entity.isRemoved()
                        || !(entity instanceof LaunchEvidenceCarrier carrier)
                        || !launcherId.equals(carrier.eventtrail$launchPlayerId())) {
                    return;
                }
                Vec3 now = entity.position();
                if (now == null) return;
                if (!now.equals(openedAt)) {
                    if (restedAtOpen) carrier.eventtrail$setLaunch(null, 0L, 0);
                } else if (!restedAtOpen) {
                    carrier.eventtrail$setLaunchRest(now);
                }
            } catch (Throwable failure) {
                report("settle", failure);
            }
        }

        @Override
        public void close() {
            if (this == NOOP || closed) return;
            closed = true;
            settle();
            try {
                if (ACTIVE.get() == this) {
                    if (previous == null) ACTIVE.remove();
                    else ACTIVE.set(previous);
                } else {
                    // Closed out of order: nothing on this thread is trusted any more.
                    ACTIVE.remove();
                }
            } catch (Throwable failure) {
                report("close", failure);
            } finally {
                if (counted) OPEN.decrementAndGet();
            }
        }
    }

    // ----- helpers --------------------------------------------------------------------------------------------------

    private static boolean spellEntity(Entity entity) {
        // Iron's Spells and Ars Nouveau entities have their own accepted-cast proofs (SA-irons, SA-ars).
        return IronsSpellAuditRuntime.isIronEntity(entity) || ArsSpellAuditRuntime.isArsEntity(entity);
    }

    private static boolean onServerThread(ServerLevel level) {
        MinecraftServer server = level.getServer();
        return server != null && server.isSameThread();
    }

    private static boolean realPlayer(ServerPlayer player) {
        return !NeoForgePlayerProvenance.isSynthetic(player) && NeoForgePlayerProvenance.isListedPlayer(player);
    }

    /** The PlayerList's own, real player for {@code playerId}, or null (left, a FakePlayer, no server). */
    private static ServerPlayer onlinePlayer(MinecraftServer server, UUID playerId) {
        if (server == null || playerId == null || server.getPlayerList() == null) return null;
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        return player != null && !player.isRemoved() && realPlayer(player) ? player : null;
    }

    /** Failures counted (never silent); the report never throws into the game. */
    public static long notChecked() {
        return NOT_CHECKED.sum();
    }

    private static void report(String site, Throwable failure) {
        try {
            NOT_CHECKED.increment();
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_LAUNCH] Launch evidence {} failed ({}); counted, not proven",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // The count above runs first; a logging failure must not reach the game.
        }
    }
}
