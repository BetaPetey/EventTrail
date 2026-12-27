package io.github.betapetey.eventtrail.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.betapetey.eventtrail.events.platform.NeoForgeItemDropAuditBridge;
import io.github.betapetey.eventtrail.events.platform.PlayerActionScopes;
import net.neoforged.neoforge.network.handling.ServerPayloadContext;
import org.spongepowered.asm.mixin.Mixin;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * GF-SCOPE-PAYLOAD (1): NeoForge 21.1 runs a server-bound payload's main-thread handler ({@code MainThreadPayloadHandler})
 * and the main-thread work of a network-thread handler as one task handed to the server payload context's
 * {@code enqueueWork} (run at once on the main thread, else submitted to the server's task queue). Both overloads hand
 * their task through {@link PlayerActionScopes#payloadWork}, so the player-action scope is open exactly while that
 * task runs on the server thread, for the payload's sender; a call made on the server thread (run inline) is handed on
 * unchanged, so it joins a scope already open or credits nothing. Nothing else changes: the task still runs, now or
 * queued, exactly as NeoForge decides. A separate class from {@link PayloadInputCountMixin} (D-674's input count), whose
 * work and checks are unchanged; the two wraps do not depend on each other's order. A network-thread handler that moves
 * its work to the server thread another way is not scoped (the known residual, as D-674's), and Architectury's
 * {@code PacketContext.queue} route is not claimed (not byte-checked).
 */
@Mixin(ServerPayloadContext.class)
abstract class PlayerActionScopePayloadMixin {
    @WrapMethod(method = "enqueueWork(Ljava/lang/Runnable;)Ljava/util/concurrent/CompletableFuture;", require = 1,
            expect = 1, allow = 1)
    private CompletableFuture<Void> eventtrail$payloadScope(Runnable task,
            Operation<CompletableFuture<Void>> original) {
        ServerPayloadContext context = (ServerPayloadContext) (Object) this;
        return original.call(PlayerActionScopes.payloadWork(context.listener(), context.payloadId(), NeoForgeItemDropAuditBridge.payloadDrops(task)));
    }

    @WrapMethod(method = "enqueueWork(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
            require = 1, expect = 1, allow = 1)
    private <T> CompletableFuture<T> eventtrail$payloadValueScope(Supplier<T> task,
            Operation<CompletableFuture<T>> original) {
        ServerPayloadContext context = (ServerPayloadContext) (Object) this;
        return original.call(PlayerActionScopes.payloadWork(context.listener(), context.payloadId(), NeoForgeItemDropAuditBridge.payloadDrops(task)));
    }
}
