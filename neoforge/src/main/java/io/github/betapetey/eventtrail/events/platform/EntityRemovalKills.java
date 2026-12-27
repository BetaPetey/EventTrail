package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailConfig;
import io.github.betapetey.eventtrail.core.RecordingGate;
import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.CommittedEntityDeathEvidence;
import io.github.betapetey.eventtrail.events.evidence.EntityDamageEvidence;
import io.github.betapetey.eventtrail.events.evidence.EntityIdentity;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import io.github.betapetey.eventtrail.events.location.AuditBlockLocations;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * GF-ENTITYREMOVAL Part B (Owner Q13 and Q42, 2026-11-14, as the second review corrected them): a kill row for an
 * entity a real player removes without the normal death, inside that player's own attack or entity interaction.
 *
 * <p>Two frames, both on the server thread, both for an admitted real player only (never a FakePlayer or a mod's
 * fake: {@link NeoForgePlayerProvenance#isSynthetic}, {@link NeoForgePlayerProvenance#isAdmittedPlayer}):</p>
 * <ul>
 *   <li>ATTACK: opened inside the player's own {@code Player.attack(target)} (so a cancelled AttackEntityEvent ends
 *       it with nothing removed), and only when that call is the one his own attack packet makes for that same target
 *       (bound B2, shared with GF-ACTEDPROOF E2: a script or mod calling {@code Player.attack} outside his packet,
 *       such as CraftTweaker's {@code ExpandPlayer#attack}, opens nothing). Removal reasons KILLED and DISCARDED.</li>
 *   <li>INTERACT: opened around his own entity-interaction packet (the click, never the attack) by its own
 *       {@code @WrapMethod} on {@code handleInteract} ({@code EntityRemovalInteractMixin}): the same extent as
 *       GF-SCOPE's entity-interact bracket, with this class's stricter admission. Removal reason KILLED only: buckets,
 *       shears, leash knots and capture tools discard and are not kills.</li>
 * </ul>
 *
 * <p>Guards (second review and p2gf-12, unchanged): the removed entity is the frame's target or
 * {@code target.is(removed)} (a part forwarding to its whole); its Java class is not asked (B1: a LivingEntity chair,
 * package or statue counts) except that projectiles, players, item entities and experience orbs never count; a
 * LivingEntity whose {@code die()} was entered in the frame, or that is dying or dead, is the death path's (One
 * Killer, no double row), and the body of a mob that was killed before is nobody's ({@link CountedKills});
 * unload and dimension-change reasons never count; at most one row per frame, and when the
 * target itself was taken first, a later removal of the whole it is part of takes its place (the row names the whole,
 * never the part); nothing inside a command or a FakePlayer attack. The removal is seen at the head of
 * {@code Entity.setRemoved} and the row is written when the frame closes, only if the entity is then removed with that
 * same reason. The row names the frame's own player, never Minecraft's kill credit or last attacker (P2-K6). Row
 * format: the existing entity-kill row and codec version, no new field; the interaction row's damage type is one new
 * value, {@code eventtrail:player_interaction}, in the existing damage-type key.</p>
 *
 * <p>Never throws into the game: every failure is counted and logged through its own rate gate.</p>
 */
public final class EntityRemovalKills {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);

    /** The damage type an attack-removal row carries: the player's own melee attack. */
    static final ResourceLocation ATTACK_DAMAGE_TYPE = ResourceLocation.fromNamespaceAndPath("minecraft", "player_attack");
    /** The fixed id an interaction-removal row carries (no damage happened; precedent: UNREGISTERED_DAMAGE_TYPE). */
    static final ResourceLocation INTERACT_DAMAGE_TYPE =
            ResourceLocation.fromNamespaceAndPath("eventtrail", "player_interaction");
    /** The message id of a vanilla player attack, as a melee kill row stores it. */
    static final String ATTACK_MESSAGE_ID = "player";

    private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<AttackPacket> PACKET = new ThreadLocal<>();
    /** Open frames on every thread: the removal hook reads this first and returns at once when it is zero. */
    private static final AtomicInteger OPEN = new AtomicInteger();

    private static final LongAdder REFUSED = new LongAdder();
    private static final LongAdder WRITTEN = new LongAdder();
    private static final LongAdder FAILED = new LongAdder();

    private EntityRemovalKills() {
    }

    /** Which frame a removal is seen in. */
    public enum Kind {
        ATTACK,
        INTERACT
    }

    /** An open frame or bracket; closing it ends it once. Never throws. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final Scope NOOP = () -> { };

    /** The player's own attack packet being handled on this thread: its player and the entity it names. */
    private record AttackPacket(ServerPlayer player, Entity target) {
    }

    /** The removal seen in a frame: the live entity, its reason, and the facts captured before it left the level. */
    private record Pending(Entity victim, Entity.RemovalReason reason, EntityIdentity identity,
                           ResourceLocation dimensionId, BlockPos position) {
    }

    private static final class Frame implements Scope {
        final Kind kind;
        final ServerPlayer player;
        final Entity target;
        final ItemStack weapon;
        final Set<UUID> diedInFrame = new HashSet<>();
        Pending pending;
        /**
         * The affected entities of the last null-source blast in this ATTACK frame that the attack-removal rule gave
         * this frame's player (NeoForgeLaunchEvidence#onDetonate); each detonate in the frame replaces it.
         */
        List<Entity> blast;
        /** That blast's own damage source, the very object Minecraft hurts its victims with; null when unread. */
        DamageSource blastDamage;
        boolean closed;

        Frame(Kind kind, ServerPlayer player, Entity target, ItemStack weapon) {
            this.kind = kind;
            this.player = player;
            this.target = target;
            this.weapon = weapon;
        }

        @Override
        public void close() {
            EntityRemovalKills.close(this);
        }
    }

    // ----- opening --------------------------------------------------------------------------------------------------

    /**
     * Called around {@code ServerGamePacketListenerImpl#handleInteract}. An attack packet marks "this player's attack
     * on this target" for the extent of the handler (the attack frame itself opens later, inside Player.attack); an
     * interaction packet opens the INTERACT frame. Off the server thread (the first, rescheduling call) it does
     * nothing.
     */
    public static Scope openInteractPacket(ServerPlayer player, ServerboundInteractPacket packet) {
        try {
            if (player == null || packet == null || player.server == null || !player.server.isSameThread()) return NOOP;
            if (ACTIVE.get() != null || PACKET.get() != null) return NOOP; // never nested: the outer bracket stands
            Entity target = packet.getTarget(player.serverLevel());
            if (target == null) return NOOP;
            InteractionHand hand = PlayerActionScopes.interactionHand(packet);
            if (hand == null) {
                if (!realPlayer(player)) return NOOP;
                AttackPacket mark = new AttackPacket(player, target);
                PACKET.set(mark);
                return () -> {
                    if (PACKET.get() == mark) PACKET.remove();
                };
            }
            Admission admission = admission(() -> true, () -> false, () -> NeoForgePlayerProvenance.isSynthetic(player),
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player), () -> true, CommandCreditGuard::active);
            if (admission != Admission.OPEN) return NOOP;
            return open(Kind.INTERACT, player, target, player.getItemInHand(hand));
        } catch (Throwable failure) {
            report("open interact", failure);
            return NOOP;
        }
    }

    /**
     * Called first inside a real player's {@code Player.attack(target)} (the FakePlayer path never calls it). Opens the
     * ATTACK frame only for the attack his own packet makes on that same target.
     */
    public static Scope openAttack(Player attacker, Entity target) {
        try {
            if (!(attacker instanceof ServerPlayer player) || target == null || player.server == null) return NOOP;
            AttackPacket mark = PACKET.get();
            Admission admission = admission(player.server::isSameThread, () -> ACTIVE.get() != null,
                    () -> NeoForgePlayerProvenance.isSynthetic(player),
                    () -> NeoForgePlayerProvenance.isAdmittedPlayer(player),
                    () -> boundToPacket(mark == null ? null : mark.player(), mark == null ? null : mark.target(),
                            player, target),
                    () -> CommandCreditGuard.active() || FakePlayerAttackGuard.active());
            if (admission != Admission.OPEN) return NOOP;
            return open(Kind.ATTACK, player, target, player.getWeaponItem());
        } catch (Throwable failure) {
            report("open attack", failure);
            return NOOP;
        }
    }

    /**
     * 9141: whether {@code scope} is an open ATTACK frame this class opened for that very call: never the no-op scope
     * of a refused or nested call (a nested call still sees the outer frame, so this is asked of the scope, never of
     * the thread's open frame). Read-only; never throws.
     */
    public static boolean admitted(Scope scope) {
        return scope instanceof Frame frame && frame.kind == Kind.ATTACK && !frame.closed;
    }

    private static boolean realPlayer(ServerPlayer player) {
        return !NeoForgePlayerProvenance.isSynthetic(player) && NeoForgePlayerProvenance.isAdmittedPlayer(player);
    }

    /** Opens a frame once its admission passed; package-private so the tests can drive a frame's lifecycle. */
    static Scope open(Kind kind, ServerPlayer player, Entity target, ItemStack weapon) {
        Frame frame = new Frame(kind, player, target, weapon == null || weapon.isEmpty() ? ItemStack.EMPTY : weapon.copy());
        ACTIVE.set(frame);
        OPEN.incrementAndGet();
        return frame;
    }

    /** Frames open on every thread (the removal hook's fast check); for the tests. */
    static int openFrames() {
        return OPEN.get();
    }

    /** Whether this thread's open frame saw {@code die()} entered for that entity; for the tests. */
    static boolean diedInOpenFrame(UUID entityId) {
        Frame frame = ACTIVE.get();
        return frame != null && !frame.closed && frame.diedInFrame.contains(entityId);
    }

    /** The player of this thread's open, unclosed ATTACK frame when its target is {@code target} (identity), else null. Read-only; never throws. */
    static ServerPlayer attackingNow(Entity target) {
        if (OPEN.get() == 0 || target == null) return null;
        try {
            Frame frame = ACTIVE.get();
            return frame != null && !frame.closed && frame.kind == Kind.ATTACK && frame.target == target ? frame.player : null;
        } catch (Throwable failure) {
            report("attacking", failure);
            return null;
        }
    }

    /**
     * The player of this thread's open, unclosed ATTACK frame when the frame's own target was removed in this frame (its
     * pending removal is the target itself, not a whole it is part of), that removal has happened with the reason seen,
     * and the target is in {@code level} exactly at {@code center} (a blast the removed entity sets off at its own
     * coordinates: Draconic's GuardianCrystalEntity.hurt). Null otherwise. Read-only; never throws.
     */
    static ServerPlayer attackRemovedNow(Level level, Vec3 center) {
        if (OPEN.get() == 0 || level == null || center == null) return null;
        try {
            Frame frame = ACTIVE.get();
            if (frame == null || frame.closed || frame.kind != Kind.ATTACK) return null;
            Pending pending = frame.pending;
            Entity target = frame.target;
            if (pending == null || target == null || pending.victim() != target) return null;
            if (!committed(target.isRemoved(), target.getRemovalReason(), pending.reason())) return null;
            if (target.level() != level || !center.equals(target.position())) return null;
            return frame.player;
        } catch (Throwable failure) {
            report("attack removal", failure);
            return null;
        }
    }

    /**
     * Keeps {@code affected} and the blast's own {@code damage} as the blast of this thread's open ATTACK frame when that
     * frame's player is {@code player}; a null player, list or damage clears it. Called at every vanilla detonate while
     * such a frame is open. Never throws.
     */
    static void keepAttackBlast(ServerPlayer player, List<Entity> affected, DamageSource damage) {
        if (OPEN.get() == 0) return;
        try {
            Frame frame = ACTIVE.get();
            if (frame == null || frame.closed || frame.kind != Kind.ATTACK) return;
            frame.blast = null;
            frame.blastDamage = null;
            if (player == null || affected == null || damage == null || frame.player != player) return;
            frame.blastDamage = damage;
            frame.blast = new ArrayList<>(affected);
        } catch (Throwable failure) {
            report("attack blast", failure);
        }
    }

    /**
     * The player of this thread's open, unclosed ATTACK frame when {@code source} is the kept blast's own damage source
     * (identity) and {@code victim} (identity) is among its affected entities, else null: standing in the blast is not
     * proof, dying of that blast's damage is. Read-only; never throws.
     */
    static ServerPlayer attackBlastPlayer(Entity victim, DamageSource source) {
        Frame frame = attackBlastFrame(victim, source);
        return frame == null ? null : frame.player;
    }

    /**
     * The entity whose blast that is: the frame's own target, which the player's hit removed (a Guardian Crystal).
     * Null whenever {@link #attackBlastPlayer} is. Read-only; never throws.
     */
    static Entity attackBlastCause(Entity victim, DamageSource source) {
        Frame frame = attackBlastFrame(victim, source);
        return frame == null ? null : frame.target;
    }

    private static Frame attackBlastFrame(Entity victim, DamageSource source) {
        if (OPEN.get() == 0 || victim == null || source == null) return null;
        try {
            Frame frame = ACTIVE.get();
            if (frame == null || frame.closed || frame.kind != Kind.ATTACK) return null;
            List<Entity> blast = frame.blast;
            if (blast == null || frame.blastDamage != source) return null;
            for (Entity entity : blast) {
                if (entity == victim) return frame;
            }
            return null;
        } catch (Throwable failure) {
            report("attack blast", failure);
            return null;
        }
    }

    /** Whether this thread has an open, unclosed ATTACK frame (the detonate's fast check). Never throws. */
    static boolean attackFrameOpen() {
        if (OPEN.get() == 0) return false;
        try {
            Frame frame = ACTIVE.get();
            return frame != null && !frame.closed && frame.kind == Kind.ATTACK;
        } catch (Throwable failure) {
            report("attack blast", failure);
            return false;
        }
    }

    /** How a frame open answers, in its guard order. */
    enum Admission {
        OPEN,
        /** A frame is already open on this thread: the inner call opens nothing and the outer frame stands. */
        NESTED,
        REFUSED
    }

    /**
     * The guards every frame passes, in order, each asked only when the ones before it passed: the server thread, no
     * frame open, not a FakePlayer or fake, an admitted player, the B2 packet bound, no command or FakePlayer attack.
     */
    static Admission admission(BooleanSupplier sameThread, BooleanSupplier frameOpen, BooleanSupplier synthetic,
                               BooleanSupplier admitted, BooleanSupplier boundToPacket, BooleanSupplier masked) {
        if (!sameThread.getAsBoolean()) return Admission.REFUSED;
        if (frameOpen.getAsBoolean()) return Admission.NESTED;
        if (synthetic.getAsBoolean()) return Admission.REFUSED;
        if (!admitted.getAsBoolean()) return Admission.REFUSED;
        if (!boundToPacket.getAsBoolean()) return Admission.REFUSED;
        if (masked.getAsBoolean()) return Admission.REFUSED;
        return Admission.OPEN;
    }

    /**
     * B2: the attack is the one the player's own attack packet makes, on the entity that packet names (both by
     * identity). No packet mark, another player's mark or another target: no frame.
     */
    static boolean boundToPacket(Object markPlayer, Object markTarget, Object attacker, Object target) {
        return markPlayer != null && markTarget != null && markPlayer == attacker && markTarget == target;
    }

    // ----- the removal observer -------------------------------------------------------------------------------------

    /** Called at the head of every {@code LivingEntity.die}: a death entered in the frame belongs to the death path. */
    public static void dieEntered(LivingEntity entity) {
        if (OPEN.get() == 0 || entity == null) return;
        try {
            Frame frame = ACTIVE.get();
            if (frame != null && !frame.closed) frame.diedInFrame.add(entity.getUUID());
        } catch (Throwable failure) {
            report("die", failure);
        }
    }

    /**
     * Called at the head of every {@code Entity.setRemoved(RemovalReason)}. Returns at once when no frame is open.
     * Returns the verdict for the tests (null: no open frame on this thread, or a failure, counted).
     */
    public static Verdict beforeRemoved(Entity entity, Entity.RemovalReason reason) {
        if (OPEN.get() == 0) return null;
        try {
            Frame frame = ACTIVE.get();
            if (frame == null || frame.closed || entity == null) return null;
            boolean living = entity instanceof LivingEntity;
            Verdict verdict = decide(frame.kind, reason,
                    () -> isTarget(frame.target, entity),
                    () -> alreadyTaken(frame.target, frame.pending == null ? null : frame.pending.victim(), entity),
                    () -> excludedType(entity),
                    () -> living && (frame.diedInFrame.contains(entity.getUUID())
                            || CountedKills.counted((LivingEntity) entity)),
                    () -> living && dyingOrDead((LivingEntity) entity),
                    () -> inLevel(entity),
                    () -> CommandCreditGuard.active() || FakePlayerAttackGuard.active());
            if (verdict != Verdict.WRITE) {
                // Only the frame's own target is counted; other removals in the frame are not its business.
                if (verdict != Verdict.NOT_TARGET) REFUSED.increment();
                return verdict;
            }
            ServerLevel level = (ServerLevel) entity.level();
            var physical = AuditBlockLocations.capture(level, entity.blockPosition())
                    .flatMap(location -> location.currentPointLocation(entity.position()));
            if (physical.isEmpty()) {
                REFUSED.increment();
                return Verdict.NOT_IN_LEVEL;
            }
            frame.pending = new Pending(entity, reason, NeoForgeEntityDeathAuditBridge.entityIdentity(entity),
                    physical.get().dimensionId(), physical.get().position());
            return verdict;
        } catch (Throwable failure) {
            report("removal", failure);
            return null;
        }
    }

    /** What a removal inside a frame is, in the guard order of {@link #decide}. */
    public enum Verdict {
        WRITE,
        /** Neither the frame's target nor the whole the target is part of. */
        NOT_TARGET,
        /** Not a reason this frame takes: unload, dimension change, or DISCARDED in an interaction. */
        REASON,
        /** The frame already holds its one removal. */
        ALREADY_TAKEN,
        /** A projectile, a player, an item entity or an experience orb. */
        EXCLUDED_TYPE,
        /** A LivingEntity whose die() ran (in the frame, or before it), or that was killed before: never a second row. */
        DIED,
        /** Off the server thread, not in a server level, already removed, or not the level's own entity. */
        NOT_IN_LEVEL,
        /** A command or a FakePlayer attack is running. */
        MASKED
    }

    /** Which removal reasons a frame takes: an attack KILLED or DISCARDED, an interaction KILLED only. */
    static boolean reasonTaken(Kind kind, Entity.RemovalReason reason) {
        if (reason == null || kind == null) return false;
        return switch (kind) {
            case ATTACK -> reason == Entity.RemovalReason.KILLED || reason == Entity.RemovalReason.DISCARDED;
            case INTERACT -> reason == Entity.RemovalReason.KILLED;
        };
    }

    /**
     * The guard order of the removal branch, each fact read from the live entity only when every guard before it
     * passed (a removal that is not the target is never read further); package-private for the tests.
     */
    static Verdict decide(Kind kind, Entity.RemovalReason reason, BooleanSupplier target,
                          BooleanSupplier alreadyTaken, BooleanSupplier excludedType, BooleanSupplier diedInFrame,
                          BooleanSupplier dyingOrDead, BooleanSupplier inLevel, BooleanSupplier masked) {
        if (!target.getAsBoolean()) return Verdict.NOT_TARGET;
        if (!reasonTaken(kind, reason)) return Verdict.REASON;
        if (alreadyTaken.getAsBoolean()) return Verdict.ALREADY_TAKEN;
        if (excludedType.getAsBoolean()) return Verdict.EXCLUDED_TYPE;
        if (diedInFrame.getAsBoolean() || dyingOrDead.getAsBoolean()) return Verdict.DIED;
        if (!inLevel.getAsBoolean()) return Verdict.NOT_IN_LEVEL;
        if (masked.getAsBoolean()) return Verdict.MASKED;
        return Verdict.WRITE;
    }

    /** The frame's target itself, or the whole the target is part of ({@code target.is(removed)}). */
    static boolean isTarget(Entity target, Entity removed) {
        if (target == null || removed == null) return false;
        return target == removed || target.is(removed);
    }

    /**
     * Whether the frame already holds its one removal. One exception: when the removal it holds is the target itself
     * and this removal is the whole the target is part of ({@code target.is(removed)}), the whole takes its place, so a
     * part that is a real level entity and is removed before its whole never names the part. Package-private for the
     * tests.
     */
    static boolean alreadyTaken(Entity target, Entity pendingVictim, Entity removed) {
        if (pendingVictim == null) return false;
        return !(pendingVictim == target && removed != target && target != null && target.is(removed));
    }

    static boolean excludedType(Entity entity) {
        return entity instanceof Projectile || entity instanceof Player || entity instanceof ItemEntity
                || entity instanceof ExperienceOrb;
    }

    private static boolean dyingOrDead(LivingEntity entity) {
        return entity.isDeadOrDying() || entity.getPose() == Pose.DYING;
    }

    private static boolean inLevel(Entity entity) {
        return entity.level() instanceof ServerLevel level
                && level.getServer().isSameThread()
                && entity.isAddedToLevel()
                && !entity.isRemoved()
                && level.getEntity(entity.getUUID()) == entity;
    }

    // ----- closing --------------------------------------------------------------------------------------------------

    private static void close(Frame frame) {
        if (frame.closed) return;
        frame.closed = true;
        try {
            if (ACTIVE.get() == frame) ACTIVE.remove();
        } catch (Throwable failure) {
            report("close", failure);
        }
        OPEN.decrementAndGet();
        try {
            finish(frame);
        } catch (Throwable failure) {
            report("close", failure);
        }
    }

    private static void finish(Frame frame) {
        Pending pending = frame.pending;
        if (pending == null) return;
        if (!committed(pending.victim().isRemoved(), pending.victim().getRemovalReason(), pending.reason())) {
            REFUSED.increment();
            return;
        }
        if (!EventTrailConfig.RECORD_KILLS.get()) return;
        if (!RecordingGate.get().admitCapture()) return; // counted there
        String name = frame.player.getName().getString();
        CommittedEntityDeathEvidence evidence = evidence(frame.kind, System.currentTimeMillis(), pending.identity(),
                pending.dimensionId(), pending.position(),
                NeoForgeEntityDeathAuditBridge.entityIdentity(frame.player), frame.player.getUUID(), name,
                frame.weapon);
        NeoForgeEntityDeathAuditBridge.persist(evidence);
        WRITTEN.increment();
    }

    /** The removal seen at the head of setRemoved really happened, with that same reason. */
    static boolean committed(boolean removedNow, Entity.RemovalReason reasonNow, Entity.RemovalReason seen) {
        return removedNow && seen != null && reasonNow == seen;
    }

    /**
     * The immutable evidence of one removal kill: the existing entity-kill shape, the frame's player as the direct and
     * causing entity and as the DIRECT_PLAYER killer, the attack's weapon (the item in the used hand for an
     * interaction, marked held). Package-private for the row tests.
     */
    static CommittedEntityDeathEvidence evidence(Kind kind, long now, EntityIdentity victim, ResourceLocation dimensionId,
                                                 BlockPos position, EntityIdentity playerIdentity, UUID playerId,
                                                 String playerName, ItemStack weapon) {
        boolean attack = kind == Kind.ATTACK;
        ActorProvenance killer = new ActorProvenance(ActorProvenance.ActorKind.PLAYER,
                ActorProvenance.Causality.DIRECT, playerId, playerName, null);
        EntityDamageEvidence damage = new EntityDamageEvidence(
                attack ? ATTACK_DAMAGE_TYPE : INTERACT_DAMAGE_TYPE,
                attack ? ATTACK_MESSAGE_ID : null,
                playerIdentity,
                playerIdentity,
                null,
                weapon,
                false,
                false,
                false,
                attack ? EntityDamageEvidence.WeaponSource.DAMAGE : EntityDamageEvidence.WeaponSource.HELD);
        return new CommittedEntityDeathEvidence(
                now,
                UUID.randomUUID(),
                victim,
                dimensionId,
                position,
                damage,
                EntityKillAttribution.accountable(EntityKillAttribution.ProvenanceKind.DIRECT_PLAYER, killer),
                false,
                attack ? CommittedEntityDeathEvidence.ProofKind.REMOVED_INSIDE_PLAYER_ATTACK
                        : CommittedEntityDeathEvidence.ProofKind.REMOVED_BY_PLAYER_INTERACTION);
    }

    // ----- counters -------------------------------------------------------------------------------------------------

    /** Removals of a frame's own target that a guard refused (no row), since this process started. */
    public static long refused() {
        return REFUSED.sum();
    }

    /** Removal kills handed to the writer, since this process started. */
    public static long written() {
        return WRITTEN.sum();
    }

    /** Failures (counted, logged, no row), since this process started. */
    public static long failed() {
        return FAILED.sum();
    }

    private static void report(String site, Throwable failure) {
        try {
            FAILED.increment();
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_REMOVAL_KILL] Entity removal kill {} failed ({}); counted, not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // The count above runs first; a logging failure must not reach the game.
        }
    }
}
