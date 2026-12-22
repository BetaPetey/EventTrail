package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.inventory.core.InventoryItemIdentity;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;
import io.github.betapetey.eventtrail.util.RateLimitedDiagnosticGate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.atomic.LongAdder;

/**
 * 9141, the attack side of an item frame: Alice punches map #12 out of a frame and EventTrail writes ONE take
 * (CONTAINER_WITHDRAWAL at the frame, ENTITY_BOUND) decided by the frame's own change alone (Owner 12-08 frame rule:
 * the take is decided by the frame's own change, never by what enters an inventory, and a pickup gets its own row).
 *
 * <p>Each {@code Player.attack} call pushes one token ({@link #enter}) and pops it in a finally ({@link #exit}),
 * restoring the outer token. Only the innermost token counts. A token is admitted only when the attack frame of
 * {@link EntityRemovalKills#admitted} opened for that very call (a refused, nested or FakePlayer call never is), and
 * only an admitted token on an exact vanilla frame holds a binding ({@link EntityStoreActions#beginFrameTake}). The
 * hook around the frame's own {@code setItem(EMPTY)} inside {@code dropItem(entity, false)} reports the clear:
 * {@link #beforeClear} copies the frame's stack when the frame IS the token's target, the entity IS the token's player,
 * the frame does not drop itself, its exact class is ItemFrame or GlowItemFrame, and it holds a stack;
 * {@link #afterClear} reads the frame again after the write and keeps the clear only when the frame is empty. The
 * witness is sealed only when the call returned normally, and the consumer
 * ({@link EntityStoreActions#finishFrameTake}) takes it once.</p>
 *
 * <p>A shot (Alice's arrow, trident, snowball or egg hits the frame): the frame's {@code hurt} pushes a token around its
 * own {@code dropItem} call ({@link #enterShot}), admitted only for the player {@link NeoForgeLaunchEvidence#shooterAt}
 * proves. A shot that names a player with no such proof writes nothing and is reported as a gap; a dispenser's or a
 * skeleton's names nobody. The token also keeps a punch around it from taking the shot's clear as its own.</p>
 *
 * <p>Fail-closed: a second qualifying clear in one token, a refill inside the write, a throw from the write, or any
 * failure here poisons the token: no take. Never throws into the game: every failure is counted and logged under a
 * rate gate. None of these methods takes a stack, a count or an inventory: they read the live frame themselves.</p>
 */
public final class FrameTakeWitness {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    private static final RateLimitedDiagnosticGate FAILURES = new RateLimitedDiagnosticGate(60_000L);
    private static final ThreadLocal<Token> INNERMOST = new ThreadLocal<>();
    private static final LongAdder FAILED = new LongAdder();

    private FrameTakeWitness() {
    }

    /** One {@code Player.attack} call's token; opaque outside this class. */
    public static final class Token {
        private final Player player;
        private final Entity target;
        private final Token outer;
        private final boolean admitted;
        /** Pushed by {@link #enterShot}: the call it brackets is the projectile's, whatever entity the clear names. */
        private final boolean shot;
        /** A shot that names a player nothing proves, or a real player's hit that is not their own packet. */
        private boolean unproven;
        /** The frame held an item when this token was pushed. */
        private boolean held;
        /** A call inside this one emptied the frame and has answered for it. */
        private boolean accounted;
        private EntityStoreActions.FrameWatch watch;
        /** A copy of the frame's stack at the one qualifying clear (all components, full count). */
        private ItemStack taken;
        /** The frame was read empty right after that clear's write. */
        private boolean cleared;
        private boolean poisoned;
        private boolean closed;

        private Token(Player player, Entity target, Token outer, boolean admitted, boolean shot) {
            this.player = player;
            this.target = target;
            this.outer = outer;
            this.admitted = admitted;
            this.shot = shot;
        }
    }

    /** One qualifying clear between its two reads; opaque outside this class. */
    public static final class Probe {
        private final Token token;
        private final ItemFrame frame;
        private boolean done;

        private Probe(Token token, ItemFrame frame) {
            this.token = token;
            this.frame = frame;
        }
    }

    /** The sealed witness of one owned clear, bound to its watch and consumed once. */
    static final class Sealed {
        private final EntityStoreActions.FrameWatch watch;
        private final InventoryItemIdentity item;
        private final long count;
        private boolean used;

        private Sealed(EntityStoreActions.FrameWatch watch, InventoryItemIdentity item, long count) {
            this.watch = watch;
            this.item = item;
            this.count = count;
        }

        static Sealed issue(EntityStoreActions.FrameWatch watch, InventoryItemIdentity item, long count) {
            return new Sealed(watch, item, count);
        }

        /** True once, for the watch it was sealed for; false when replayed or for any other watch. */
        boolean consume(EntityStoreActions.FrameWatch by) {
            if (used || by == null || by != watch) return false;
            used = true;
            return true;
        }

        InventoryItemIdentity item() {
            return item;
        }

        long count() {
            return count;
        }
    }

    /**
     * Pushes this call's token (first inside the attack wrap, after the attack frame opened). {@code admitted}: the
     * frame of {@link EntityRemovalKills#admitted} for this call; a FakePlayer's call passes false (masked). Never
     * throws; null only when not even the token could be pushed.
     */
    public static Token enter(Player player, Entity target, boolean admitted) {
        Token token;
        try {
            token = new Token(player, target, INNERMOST.get(), admitted, false);
            INNERMOST.set(token);
        } catch (Throwable failure) {
            report("enter", failure);
            return null;
        }
        try {
            if (target instanceof ItemFrame frame) {
                if (admitted && player instanceof ServerPlayer server) {
                    token.watch = EntityStoreActions.beginFrameTake(server, frame, false);
                }
                token.unproven = !admitted && EntityStoreActions.FRAME_TAKE_ENTITIES.contains(frame.getClass())
                        && realHit(player);
                token.held = !frame.getItem().isEmpty();
            }
        } catch (Throwable failure) {
            report("enter", failure);
        }
        return token;
    }

    /** A real player's hit on the server thread: no FakePlayer's, no stand-in's and none that a command makes. */
    private static boolean realHit(Player player) {
        return player instanceof ServerPlayer real && !FakePlayerAttackGuard.active() && !CommandPresence.inCommand()
                && !NeoForgePlayerProvenance.isSynthetic(real) && NeoForgePlayerProvenance.isListedPlayer(real);
    }

    /**
     * Pushes a token around the frame's own {@code dropItem} call when a projectile's hit makes it, admitted for the
     * player whom the launch proof names. A blast's hit gets a token that is never admitted, so a punch around it does
     * not take it as its own, even when the blast names the puncher. Null for any other damage (a punch). Never throws.
     */
    public static Token enterShot(ItemFrame frame, DamageSource source) {
        Token token = null;
        try {
            if (frame == null || source == null) return null;
            if (source.is(DamageTypeTags.IS_EXPLOSION)) {
                token = new Token(null, frame, INNERMOST.get(), false, true);
                INNERMOST.set(token);
                token.held = !frame.getItem().isEmpty();
                return token;
            }
            if (!(source.getDirectEntity() instanceof Projectile projectile)) return null;
            ServerPlayer shooter = NeoForgeLaunchEvidence.shooterAt(projectile, frame);
            token = new Token(shooter, frame, INNERMOST.get(), shooter != null, true);
            INNERMOST.set(token);
            if (shooter != null) {
                token.watch = EntityStoreActions.beginFrameTake(shooter, frame, true);
            } else {
                token.unproven = EntityStoreActions.FRAME_TAKE_ENTITIES.contains(frame.getClass())
                        && NeoForgeLaunchEvidence.namesAPlayer(projectile);
            }
            token.held = !frame.getItem().isEmpty();
        } catch (Throwable failure) {
            report("enter shot", failure);
        }
        return token;
    }

    /**
     * Pops {@code token} and restores the outer one (in the attack wrap's finally). {@code normal}: the game's call
     * returned normally; only then is a kept clear sealed and handed to the consumer. Ends the token's watch once
     * either way. An item that left the frame in this call with no such clear is one gap when a command ran, or when
     * the hit or shot is a player's that nothing proves; never two for one item. Never throws.
     */
    public static void exit(Token token, boolean normal) {
        if (token == null) return;
        EntityStoreActions.FrameWatch watch = null;
        Sealed sealed = null;
        try {
            if (token.closed) return;
            token.closed = true;
            watch = token.watch;
            token.watch = null;
            Token current = INNERMOST.get();
            boolean innermost = current == token;
            // Pop every closed token from the top: the outer one is restored, and a closed token never stays.
            Token top = current;
            while (top != null && top.closed) top = top.outer;
            if (top == null) INNERMOST.remove();
            else INNERMOST.set(top);
            if (!innermost) report("exit", new IllegalStateException("not the innermost token"));
            if (watch != null && innermost && normal && token.admitted && token.cleared && !token.poisoned
                    && token.taken != null) {
                sealed = Sealed.issue(watch, InventoryItemIdentity.of(token.taken), token.taken.getCount());
            }
        } catch (Throwable failure) {
            report("exit", failure);
            sealed = null;
        } finally {
            token.taken = null;
        }
        if (normal && emptied(token)) {
            if (token.outer != null && token.outer.target == token.target) token.outer.accounted = true;
            if (sealed == null && !token.accounted) {
                if (watch != null) EntityStoreActions.commandInFrameTake(watch);
                else if (token.unproven) EntityStoreActions.unprovenFrameTake(token.shot);
            }
        }
        if (watch != null) EntityStoreActions.finishFrameTake(watch, sealed);
    }

    /** Whether the token's frame held an item when it was pushed and holds none now. */
    private static boolean emptied(Token token) {
        try {
            return token.held && token.target instanceof ItemFrame frame && frame.getItem().isEmpty();
        } catch (Throwable failure) {
            report("emptied", failure);
            return false;
        }
    }

    /**
     * Before the frame's own {@code setItem(EMPTY)} in {@code dropItem(entity, dropSelf)}: the probe of a qualifying
     * clear, or null (nothing to record). A second qualifying clear in one token poisons it. Never throws.
     */
    public static Probe beforeClear(ItemFrame frame, Entity entity, boolean dropSelf) {
        Token token = null;
        try {
            token = INNERMOST.get();
            if (token == null || token.closed || token.poisoned || !token.admitted || token.watch == null) return null;
            if (frame == null || frame != token.target) return null;
            if (!token.shot && (entity == null || entity != token.player)) return null;
            if (dropSelf) return null;
            if (!EntityStoreActions.FRAME_TAKE_ENTITIES.contains(frame.getClass())) return null;
            ItemStack item = frame.getItem();
            if (item == null || item.isEmpty()) return null;
            if (token.taken != null) {
                token.poisoned = true;
                return null;
            }
            token.taken = item.copy();
            return new Probe(token, frame);
        } catch (Throwable failure) {
            if (token != null) token.poisoned = true;
            report("before clear", failure);
            return null;
        }
    }

    /**
     * After the write returned: keeps the clear only when the frame is now empty (a refill inside the write poisons
     * the token). Never throws.
     */
    public static void afterClear(Probe probe) {
        if (probe == null) return;
        try {
            if (probe.done) return;
            probe.done = true;
            ItemStack now = probe.frame.getItem();
            if (now == null || !now.isEmpty()) probe.token.poisoned = true;
            else probe.token.cleared = true;
        } catch (Throwable failure) {
            probe.token.poisoned = true;
            report("after clear", failure);
        }
    }

    /** The write threw: poisons the token (no take). Never throws. */
    public static void failedClear(Probe probe) {
        if (probe == null) return;
        try {
            probe.done = true;
            probe.token.poisoned = true;
        } catch (Throwable failure) {
            report("failed clear", failure);
        }
    }

    /** Whether a token is open on this thread (tests). */
    static boolean tokenOpenOnThread() {
        return INNERMOST.get() != null;
    }

    /** Failures (counted, logged, no take), since this process started. */
    static long failed() {
        return FAILED.sum();
    }

    private static void report(String site, Throwable failure) {
        try {
            FAILED.increment();
            FAILURES.acquire().ifPresent(ignored -> LOGGER.error(
                    "[EVENTTRAIL_FRAME_TAKE] Item frame take {} failed ({}); counted, not recorded",
                    site, EventTrailDiagnostics.safeFailureSummary(failure)));
        } catch (Throwable ignored) {
            // The count above runs first; a logging failure must not reach the game.
        }
    }
}
