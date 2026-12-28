package com.example.ghostspear.mixin;

import com.example.ghostspear.GhostSpearMod;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Mobs use this to decide whether they can target something. Vanished players and ghosts are never targetable. */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {
    @Inject(method = "canBeSeenByAnyone", at = @At("HEAD"), cancellable = true)
    private void ghostspear$hideFromMobs(CallbackInfoReturnable<Boolean> cir) {
        if (GhostSpearMod.isHiddenFromMobs(((LivingEntity) (Object) this).getUUID())) {
            cir.setReturnValue(false);
        }
    }
}
