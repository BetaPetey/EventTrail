package io.github.betapetey.eventtrail.events.bossesrise;

import io.github.betapetey.eventtrail.adapters.AdapterFailSafe;
import io.github.betapetey.eventtrail.adapters.AdapterKey;
import io.github.betapetey.eventtrail.events.evidence.EntityKillAttribution;
import io.github.betapetey.eventtrail.events.platform.NeoForgeEntityDeathAuditBridge;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Bosses'Rise lethal hits (FU-288 F1, kill credit B). A Bosses'Rise boss brought to 0 health does not die: the mod's
 * {@code maybeCancelDeath} sets its health back to 0.1, plays a death sequence (98 to 180 ticks; up to 256 for a
 * knocked-down Kraken) and then hits itself for 999 with a player-attack source naming the entity it kept, which can
 * be its current target and not the lethal hitter. So the death row would credit the wrong player, or (under
 * ActedProof) nobody. The Kraken, the Sandworm, the Infernal Dragon and the Underworld Knight go through this; the
 * Yeti does not: its own hurt method ends it ({@link #endedItself}, asked by {@code CountedKills}).
 *
 * <p>The two cancel-death hooks call {@link #maybeCancelDeath} around the mod's method. Before it, the boss must be
 * at 0 health and the source one the mod may cancel. After it, if the boss is alive again (the mod cancelled the
 * death) and the cancel started the boss's own death sequence, the death rules read the lethal source then, still
 * inside the same hit, command screen included ({@link NeoForgeEntityDeathAuditBridge#lethalHitAttribution}), and that
 * answer is kept for this boss object with the tick of the hit. So nothing is read, or counted, for a death the mod
 * lets happen. Only the cancel that starts the death sequence keeps, and the first kept answer wins, for
 * {@value #BOUND_TICKS} ticks: a hit during the sequence, cancelled again, keeps nothing, even when no kept answer is
 * left (after a server stop, a chunk unload, a long time out of ticking range, or a heal). The other bosses' hook asks
 * the mod's own "dead" state before its call; the state bosses (the Kraken and the Sandworm also cancel lethal hits
 * while already dying) mark their first keep in the boss's own saved data. A cancel that leaves the boss fighting (the
 * Underworld Knight's fake death and its phase-2 end) keeps nothing and drops any answer: that boss must still take a
 * later lethal hit, which is kept on its own. A boss seen alive above its kept health or removed drops its answer.</p>
 *
 * <p>The death bridge asks {@link #carried} for every death: a boss with a kept answer from an earlier tick dies with
 * that answer, which may name nobody, and its finishing hit's entities and weapon are not stored. Nothing here reads
 * the mod's kept entity (its source UUID or {@code getSourceEntity}). Server thread only; the table is locked anyway.
 * Fire, poison and other damage with no attacker keep what the death rules give them (nobody, or the engine's
 * last-attacker credit, as for any mob).</p>
 */
public final class BossesRiseLethalHits {
    /**
     * The longest wait from a cancelled death to the finishing hit, with room: the Kraken's knockdown wait (76 ticks)
     * plus its dying state (180); the Sandworm's dying state is 98, the Underworld Knight's 155, the Infernal Dragon's
     * 180 (its self-hits come every 88 ticks until that ends).
     */
    static final long BOUND_TICKS = 400L;

    private static final Map<UUID, Kept> KEPT = new HashMap<>();
    private static final ResourceLocation YETI = ResourceLocation.fromNamespaceAndPath("block_factorys_bosses", "yeti");

    /** What {@code BossesRiseBossDeathMixin} gives every boss of the mod's other base class, the Yeti among them. */
    public interface OwnEnd {
        /** Whether the boss is in the Yeti's state after its last blow; throws while it has no state at all. */
        boolean eventtrail$endedItself();

        /** Whether this object already gave out its kill score and loot, or joined its level as a body; never saved. */
        boolean eventtrail$paid();

        void eventtrail$setPaid();
    }

    private BossesRiseLethalHits() {
    }

    /**
     * The body of the state bosses' hook (the Kraken, the Sandworm): every death the mod cancels starts the boss's
     * death sequence. {@code call} runs the mod's own method exactly once.
     */
    public static void maybeCancelDeath(Object self, DamageSource source, Runnable call) {
        maybeCancelDeath(self, source, call, null);
    }

    /**
     * The body of both cancel-death hooks: {@code call} runs the mod's own method exactly once. {@code dying}, asked
     * only after a cancel, says whether the boss is now in its own death sequence (the other bosses' "dead" state);
     * {@code null} means every cancel is one.
     */
    public static void maybeCancelDeath(Object self, DamageSource source, Runnable call, BooleanSupplier dying) {
        LivingEntity boss = self instanceof LivingEntity living ? living : null;
        Lethal lethal = before(boss, source);
        boolean wasDying = lethal != null && dying != null && inDeathSequence(dying);
        call.run();
        after(boss, lethal, dying, wasDying);
    }

    /**
     * The kept answer for {@code victim}'s death now: present only for a boss whose death the mod cancelled on an
     * earlier tick, within {@value #BOUND_TICKS} ticks; empty on the tick the answer was kept. Never names a player the
     * death rules did not.
     */
    public static Optional<EntityKillAttribution> carried(LivingEntity victim) {
        if (victim == null) return Optional.empty();
        synchronized (KEPT) {
            if (KEPT.isEmpty()) return Optional.empty();
        }
        if (!(victim.level() instanceof ServerLevel level)) return Optional.empty();
        long now = level.getGameTime();
        Kept kept = live(victim, now);
        if (kept == null || kept.tick >= now) return Optional.empty();
        return Optional.of(kept.attribution != null ? kept.attribution
                : EntityKillAttribution.unattributed(EntityKillAttribution.ProvenanceKind.UNSUPPORTED_SECONDARY));
    }

    /**
     * Whether {@code mob} is a Yeti after its last blow, falling or frozen: whatever ends it now is no kill. The mod's own
     * state says so (2.1.2, read from its bytecode): {@code YetiEntity.hurt} sets "DEATH" at the lethal hit alone, before the
     * kill score, the loot and the 0.1 health; {@code setState} never leaves it; it is saved with the boss and loaded again;
     * and no other boss has a state of that name. If the state can't be read, because the hook didn't apply to another
     * version of the mod or its test fails there, every Yeti counts as one: nobody is named on a doubt. False for every
     * other mob. A failure is reported and never reaches the game.
     */
    public static boolean endedItself(LivingEntity mob) {
        if (!(mob instanceof OwnEnd boss)) return isYeti(mob);
        try {
            return boss.eventtrail$endedItself();
        } catch (NullPointerException noStateYet) {
            // A Yeti that has just appeared has no state until it first acts or is saved, and the mod's test doesn't expect
            // that. It lives: its last blow would have set one.
            return false;
        } catch (RuntimeException | LinkageError | StackOverflowError unreadable) {
            AdapterFailSafe.report(AdapterKey.BOSSES_RISE, "BossesRiseLethalHits.endedItself", unreadable);
            return isYeti(mob);
        }
    }

    private static boolean isYeti(LivingEntity mob) {
        return YETI.equals(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()));
    }

    /**
     * Whether what {@code mob} pays now is its first payment; for this object it never is again. False for a mob that can't
     * remember it, a Yeti whose hook didn't apply: no entry rather than two.
     */
    public static boolean paysFirst(LivingEntity mob) {
        if (!(mob instanceof OwnEnd boss) || boss.eventtrail$paid()) return false;
        boss.eventtrail$setPaid();
        return true;
    }

    /** {@code mob} joins a level: if it has ended itself, that was before, and whatever it still pays is no new kill. */
    public static void joined(LivingEntity mob) {
        if (mob instanceof OwnEnd boss && endedItself(mob)) boss.eventtrail$setPaid();
    }

    private static Lethal before(LivingEntity boss, DamageSource source) {
        if (boss == null || source == null || !(boss.level() instanceof ServerLevel level)) return null;
        long now = level.getGameTime();
        if (!boss.isDeadOrDying()) {
            dropIfAlive(boss, now);
            return null;
        }
        // The mod never cancels such a death (/kill, the void); the bridge reads it when the boss dies.
        if (source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return null;
        return new Lethal(source, now);
    }

    private static void after(LivingEntity boss, Lethal lethal, BooleanSupplier dying, boolean wasDying) {
        // Not cancelled (still at 0 health, or removed): the death reads its own source, once.
        if (lethal == null || boss.isRemoved() || boss.isDeadOrDying()) return;
        if (!inDeathSequence(dying)) {
            // The boss fights on (or fakes its death and revives): it must take another lethal hit to die.
            synchronized (KEPT) {
                KEPT.remove(boss.getUUID());
            }
            return;
        }
        if (wasDying || live(boss, lethal.tick) != null) return; // only the cancel that starts the death sequence keeps
        if (dying == null && boss.getPersistentData().getBoolean("eventtrail_bossesrise_kept")) return;
        EntityKillAttribution attribution = NeoForgeEntityDeathAuditBridge.lethalHitAttribution(boss, lethal.source);
        synchronized (KEPT) {
            prune(lethal.tick);
            KEPT.put(boss.getUUID(), new Kept(new WeakReference<>(boss), lethal.tick, attribution, boss.getHealth()));
            if (dying == null) boss.getPersistentData().putBoolean("eventtrail_bossesrise_kept", true);
        }
    }

    /** The mod's own answer; an unreadable one keeps nothing (the death then reads its own source). */
    private static boolean inDeathSequence(BooleanSupplier dying) {
        if (dying == null) return true;
        try {
            return dying.getAsBoolean();
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            return false;
        }
    }

    /** A non-lethal hit on a boss above its kept health: the death sequence is over. */
    private static void dropIfAlive(LivingEntity boss, long now) {
        synchronized (KEPT) {
            if (KEPT.isEmpty()) return;
            Kept kept = KEPT.get(boss.getUUID());
            if (kept != null && kept.boss.get() == boss && boss.getHealth() > kept.health) KEPT.remove(boss.getUUID());
            prune(now);
        }
    }

    /** The kept answer of this boss object, or null; a stale one (other object, removed, expired) is dropped. */
    private static Kept live(LivingEntity boss, long now) {
        synchronized (KEPT) {
            Kept kept = KEPT.get(boss.getUUID());
            if (kept == null) return null;
            if (kept.boss.get() != boss || stale(kept, now)) {
                KEPT.remove(boss.getUUID());
                return null;
            }
            return kept;
        }
    }

    /** Drops every stale answer; {@code now} is the calling level's clock (every kept tick is a level game time). */
    private static void prune(long now) {
        for (Iterator<Kept> it = KEPT.values().iterator(); it.hasNext(); ) {
            if (stale(it.next(), now)) it.remove();
        }
    }

    private static boolean stale(Kept kept, long now) {
        LivingEntity boss = kept.boss.get();
        return boss == null || boss.isRemoved() || now < kept.tick || now - kept.tick > BOUND_TICKS;
    }

    /** Test seam: forget every kept answer. */
    static void clearForTests() {
        synchronized (KEPT) {
            KEPT.clear();
        }
    }

    private record Lethal(DamageSource source, long tick) {
    }

    private record Kept(WeakReference<LivingEntity> boss, long tick, EntityKillAttribution attribution, float health) {
    }
}
