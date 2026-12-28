package com.example.ghostspear.mixin;

import com.example.ghostspear.GhostSpearMod;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** While a player is vanished, the server never shows that player's entity to anyone else. */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {
    @Inject(method = "broadcastToPlayer", at = @At("HEAD"), cancellable = true)
    private void ghostspear$hideWhenVanished(ServerPlayer viewer, CallbackInfoReturnable<Boolean> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        if (viewer != self && GhostSpearMod.isVanished(self.getUUID())) {
            cir.setReturnValue(false);
        }
    }
}
