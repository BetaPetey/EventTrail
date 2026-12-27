package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.entity.PartEntity;

import java.util.function.BooleanSupplier;

/**
 * Which damage the item in a player's hand deals itself, for the kill line's "with". The game's damage source names the
 * main hand for everything a player deals, a charm's or a script's hit in the same moment, too. So the item is tied to the
 * very damage call:
 *
 * <ul>
 *   <li>{@link #strike}: one of the two {@code hurt} calls of {@code Player.attack}, the blow and each sweep hit
 *       (PlayerAttackFrameMixin). It counts for that victim and that source object only, and names the item that the
 *       attack began with ({@link #swing}), whatever the hand holds when the victim dies.</li>
 *   <li>{@link #useTick}: the item's own {@code onUseTick} (PlayerActionScopeUseTickMixin), as a draining scepter kills.</li>
 * </ul>
 *
 * <p>In both, a hit that an event of the hit sets off ({@link #hurt}) is not the item's own, not even at the same victim
 * with the same source. Each holds its entities only while its call runs. It credits nobody and changes no damage.</p>
 */
public final class ItemStrikes {
    private static final ThreadLocal<Swing> SWING = new ThreadLocal<>();
    private static final ThreadLocal<Strike> STRIKE = new ThreadLocal<>();
    private static final ThreadLocal<Tick> TICK = new ThreadLocal<>();

    /** One {@code Player.attack}, with the item it began with. */
    private static final class Swing {
        private final Player attacker;
        private final ItemStack inHand;
        private ItemStack item;
        private boolean struck;

        private Swing(Player attacker) {
            this.attacker = attacker;
            this.inHand = hand(attacker);
            this.item = copy(inHand);
        }

        /** A copy of that item; null when the hand held another one by the first blow, so that nobody knows which struck. */
        private ItemStack item() {
            if (!struck) {
                struck = true;
                if (!stillHeld()) item = null;
            }
            return item;
        }

        /** An item that only changed in the hand, a weapon that used some of its energy, say, is still the same one. */
        private boolean stillHeld() {
            try {
                ItemStack now = hand(attacker);
                return now != null && item != null && now.isEmpty() == item.isEmpty()
                        && (now == inHand || ItemStack.isSameItemSameComponents(item, now));
            } catch (RuntimeException | LinkageError | StackOverflowError unreadable) {
                return false;
            }
        }
    }

    private record Strike(Player attacker, Entity struck, DamageSource source, ItemStack item, Hits hits) {
    }

    private record Tick(LivingEntity user, ItemStack stack, Hits hits) {
    }

    /** The outermost hit that is running inside a strike or a use tick, and how many run in all. */
    private static final class Hits {
        private Entity struck;
        private DamageSource source;
        private int running;

        private void begin(Entity victim, DamageSource damage) {
            if (running++ > 0) return;
            struck = victim;
            source = damage;
        }

        private void end() {
            if (--running > 0) return;
            struck = null;
            source = null;
        }

        /** Whether {@code victim} dies by the outermost hit itself, or outside any (a scepter ends its victim without one). */
        private boolean own(Entity victim, DamageSource damage) {
            return running == 0 || running == 1 && struck == victim && source == damage;
        }
    }

    private ItemStrikes() {
    }

    /** Runs {@code attacker}'s own {@code Player.attack}, with a copy of the item in the hand taken before any of its events. */
    public static void swing(Player attacker, Runnable attack) {
        Swing outer = SWING.get();
        try {
            SWING.set(new Swing(attacker));
            attack.run();
        } finally {
            restore(SWING, outer);
        }
    }

    /** Runs one {@code hurt} call of {@code attacker}'s own {@code Player.attack}. */
    public static boolean strike(Player attacker, Entity struck, DamageSource source, BooleanSupplier hurt) {
        Strike outer = STRIKE.get();
        try {
            Swing swing = SWING.get();
            ItemStack item = swing != null && swing.attacker == attacker ? swing.item() : copy(hand(attacker));
            STRIKE.set(new Strike(attacker, struck, source, item, new Hits()));
            return hurt.getAsBoolean();
        } finally {
            restore(STRIKE, outer);
        }
    }

    /** Runs the own use tick of the {@code stack} that {@code user} is using. */
    public static void useTick(LivingEntity user, ItemStack stack, Runnable tick) {
        Tick outer = TICK.get();
        try {
            TICK.set(new Tick(user, stack, new Hits()));
            tick.run();
        } finally {
            restore(TICK, outer);
        }
    }

    /** Runs any living entity's {@code hurt}; inside a strike or a use tick it tells the item's hit from one it sets off. */
    public static boolean hurt(LivingEntity struck, DamageSource source, BooleanSupplier hurt) {
        Strike strike = STRIKE.get();
        Tick tick = TICK.get();
        if (strike == null && tick == null) return hurt.getAsBoolean();
        if (strike != null) strike.hits.begin(struck, source);
        if (tick != null) tick.hits.begin(struck, source);
        try {
            return hurt.getAsBoolean();
        } finally {
            if (strike != null) strike.hits.end();
            if (tick != null) tick.hits.end();
        }
    }

    /**
     * The item that struck, when {@code victim} dies of the very hit that {@code player}'s attack, the innermost one, is
     * dealing now (the empty stack for a bare hand); null for any other hit, and when the item isn't known.
     */
    static ItemStack struck(Player player, Entity victim, DamageSource source) {
        Strike strike = STRIKE.get();
        return strike != null && strike.attacker == player && strike.source == source && strike.hits.own(victim, source)
                && (strike.struck == victim || strike.struck instanceof PartEntity<?> part && part.getParent() == victim)
                ? strike.item : null;
    }

    /** Whether {@code victim} dies in the own use tick of the item in {@code player}'s main hand, by that tick's own hit. */
    static boolean drained(Player player, Entity victim, DamageSource source) {
        Tick tick = TICK.get();
        return tick != null && tick.user == player && tick.stack == player.getMainHandItem() && tick.hits.own(victim, source);
    }

    private static <T> void restore(ThreadLocal<T> local, T outer) {
        if (outer == null) local.remove();
        else local.set(outer);
    }

    /**
     * The item that {@code Player.attack} and its damage source strike with. Null when it cannot be read: the attack goes
     * on, and only the line's item is missing.
     */
    private static ItemStack hand(Player player) {
        try {
            return player.getWeaponItem();
        } catch (RuntimeException | LinkageError | StackOverflowError unreadable) {
            return null;
        }
    }

    private static ItemStack copy(ItemStack stack) {
        try {
            return stack == null ? null : stack.copy();
        } catch (RuntimeException | LinkageError | StackOverflowError unreadable) {
            return null;
        }
    }
}
