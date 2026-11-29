package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.CommandEntryCount;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.execution.ExecutionContext;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.Consumer;

/**
 * FU-058b: counts each entry of {@code Commands.executeCommandInContext}, the one method that runs a command queue,
 * before the command runs ({@link CommandEntryCount}). A second wrap on the same method as
 * {@code CommandExecutionScopeMixin}, which it leaves unchanged: MixinExtras chains the two wraps, and either order
 * bumps the count before the command's work. Presence only: no source, command text or entity is kept.
 */
@Mixin(Commands.class)
abstract class CommandEntryCountMixin {
    @WrapMethod(
            method = "executeCommandInContext(Lnet/minecraft/commands/CommandSourceStack;Ljava/util/function/Consumer;)V",
            require = 1,
            expect = 1,
            allow = 1)
    private static void eventtrail$countCommandEntry(
            CommandSourceStack source,
            Consumer<ExecutionContext<CommandSourceStack>> action,
            Operation<Void> original) {
        CommandEntryCount.entered();
        original.call(source, action);
    }
}
