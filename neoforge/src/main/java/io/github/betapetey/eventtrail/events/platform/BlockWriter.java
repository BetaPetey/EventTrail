package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.world.level.LevelWriter;
import net.minecraft.world.level.block.Block;

/**
 * Whose code changes a block, read from the call stack at the moment when the game is about to write it. The nearest code
 * counts, leaving out the level's own methods and EventTrail's hooks. So what a neighbouring block or another mod's listener
 * does in the middle of a method is theirs, and not that method's.
 */
final class BlockWriter {
    private static final String ITEM_STACK = "net.minecraft.world.item.ItemStack";
    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private BlockWriter() {
    }

    /**
     * Whether the mod that {@code block} comes from makes this change by itself: its own code writes the block, and it
     * doesn't run because the player uses an item. Every mod's file is a module of its own.
     */
    static boolean isOwnMod(Block block) {
        return WALKER.walk(frames -> {
            var outwards = frames.dropWhile(BlockWriter::passesOn).toList();
            return !outwards.isEmpty()
                    && outwards.getFirst().getDeclaringClass().getModule() == block.getClass().getModule()
                    && outwards.stream().noneMatch(BlockWriter::usesAnItem);
        });
    }

    /** The method that makes the change, or null if the stack has no other code. */
    static StackWalker.StackFrame now() {
        return WALKER.walk(frames -> frames.dropWhile(BlockWriter::passesOn).findFirst().orElse(null));
    }

    private static boolean passesOn(StackWalker.StackFrame frame) {
        return LevelWriter.class.isAssignableFrom(frame.getDeclaringClass())
                || DirectStoreActions.hookFrame(frame.getClassName());
    }

    private static boolean usesAnItem(StackWalker.StackFrame frame) {
        return frame.getClassName().equals(ITEM_STACK)
                && (frame.getMethodName().equals("useOn") || frame.getMethodName().equals("onItemUseFirst"));
    }
}
