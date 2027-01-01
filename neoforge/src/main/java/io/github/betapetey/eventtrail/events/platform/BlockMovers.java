package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.EventTrailIds;
import io.github.betapetey.eventtrail.adapters.hooks.HookAdmission;
import io.github.betapetey.eventtrail.adapters.hooks.check.ClassSource;
import io.github.betapetey.eventtrail.adapters.hooks.check.ModFileClassSource;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.tree.ClassNode;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The methods in which another mod changes blocks inside a player's click, and the player neither broke nor placed them:
 * an elevator's cabin that leaves, or a machine that comes apart. {@link PlayerActionScopes} asks whether one of them is
 * changing a block itself. What the player does before and after it in the same click stays the player's, and so does
 * whatever else changes because of it or while it runs: a torch that falls off the cabin's outside wall, or a block that
 * another mod takes away when it hears of the ride.
 *
 * <p>The game can't tell such a change from a real one: a wand that destroys blocks makes the same calls. So each method is
 * named here with what it {@link Does}, and the next mod like this is one more line in {@link #KNOWN}: the very method that
 * changes the blocks, not one further out.</p>
 */
@EventBusSubscriber(modid = EventTrailIds.MOD_ID, value = Dist.DEDICATED_SERVER)
public final class BlockMovers {
    /** What a method does, and so which of its block changes are nobody's. */
    enum Does {
        /**
         * It takes blocks out of the world, or sets them back, only to move them: no block change that it makes itself is
         * kept. Never for a method that also destroys or gives something.
         */
        MOVES("When a player makes this mod move blocks, the log can say that the player broke or placed them."),
        /**
         * Something that a mod had made of several blocks comes apart, because the player broke one of them, and the method
         * puts the others back. Only a block that takes another one's place in it is nobody's. The broken block, and
         * whatever falls off meanwhile, is the player's break, as beside any other broken block.
         */
        PUTS_BACK("When a player breaks one block of something that this mod had made of several, the log can say that the"
                + " player placed the others.");

        final String without;

        Does(String without) {
            this.without = without;
        }
    }

    /** The mod's id and name, its class and method, as the game names them on the call stack, and what that does. */
    record Mover(String mod, String name, String type, String method, Does does) {
    }

    static final List<Mover> KNOWN = List.of(
            new Mover("movingelevators", "Moving Elevators",
                    "com.supermartijn642.movingelevators.elevator.ElevatorCage", "createCageAndClear", Does.MOVES),
            // Every machine of this mod, and of Immersive Petroleum.
            new Mover("immersiveengineering", "Immersive Engineering",
                    "blusunrize.immersiveengineering.common.blocks.multiblocks.IETemplateMultiblock", "disassemble",
                    Does.PUTS_BACK),
            // What the mod offers to others who build machines with it.
            new Mover("immersiveengineering", "Immersive Engineering",
                    "blusunrize.immersiveengineering.api.multiblocks.TemplateMultiblock", "disassemble", Does.PUTS_BACK),
            // The Feedthrough Insulator, three blocks that the mod takes apart in a way of its own.
            new Mover("immersiveengineering", "Immersive Engineering",
                    "blusunrize.immersiveengineering.common.blocks.metal.FeedthroughBlock", "onRemove", Does.PUTS_BACK));

    private static final Logger LOGGER = LogManager.getLogger(EventTrailIds.MOD_ID);

    /** The methods of the installed mods. Empty without such a mod, and then no call stack is ever read for this. */
    private static volatile Map<Does, List<Mover>> watched = Map.of();

    private BlockMovers() {
    }

    @SubscribeEvent
    public static void onServerAboutToStart(ServerAboutToStartEvent event) {
        try {
            find(HookAdmission::installed, new ModFileClassSource(false), message -> LOGGER.warn("{}", message));
        } catch (Throwable failure) {
            // The server starts either way; the log then says what it said without this class.
            LOGGER.error("[EVENTTRAIL_COMPATIBILITY] The look for mods that move blocks failed ({})",
                    failure.getClass().getSimpleName());
        }
    }

    /** Which of these mods are installed. One warning for each method that the installed version lacks. */
    static void find(Predicate<String> installed, ClassSource classes, Consumer<String> warnings) {
        List<Mover> found = KNOWN.stream().filter(mover -> installed.test(mover.mod())).toList();
        watched = found.stream().collect(Collectors.groupingBy(Mover::does));
        for (Mover mover : found) {
            if (hasMethod(mover, classes)) continue;
            warnings.accept("[EVENTTRAIL_COMPATIBILITY] EventTrail could not find " + mover.type() + "." + mover.method()
                    + " in the installed version of " + mover.name() + ". " + mover.does().without);
        }
    }

    private static boolean hasMethod(Mover mover, ClassSource classes) {
        try {
            ClassNode type = classes.find(mover.type().replace('.', '/'));
            return type != null && type.methods.stream().anyMatch(method -> method.name.equals(mover.method()));
        } catch (Exception | LinkageError unreadable) {
            return false;
        }
    }

    /** Whether a method that only moves blocks is changing one itself now. */
    static boolean movingNow() {
        return changesNow(Does.MOVES);
    }

    /**
     * Whether a mod puts {@code now} back in the place of {@code old}, because something that it had made of several blocks
     * comes apart. The call stack is read only when one block takes another one's place, which is rare in a click.
     */
    static boolean putsBack(BlockState old, BlockState now) {
        return !old.isAir() && !now.isAir() && changesNow(Does.PUTS_BACK);
    }

    /**
     * Whether such a method is changing a block itself now ({@link BlockWriter}). What a block does because its neighbour
     * has gone, and what another mod does when it hears of that, also happens inside the method, but it isn't the method's.
     */
    private static boolean changesNow(Does does) {
        List<Mover> movers = watched.get(does);
        return movers != null && isOneOf(movers, BlockWriter.now());
    }

    private static boolean isOneOf(List<Mover> movers, StackWalker.StackFrame writer) {
        if (writer == null) return false;
        for (Mover mover : movers) {
            if (writer.getMethodName().equals(mover.method()) && writer.getClassName().equals(mover.type())) return true;
        }
        return false;
    }
}
