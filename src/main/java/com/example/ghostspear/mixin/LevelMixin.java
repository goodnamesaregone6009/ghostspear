package com.example.ghostspear.mixin;

import com.example.ghostspear.GhostSpearMod;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * While a player is in ghost state, the world's "find entities in this box" searches never return them.
 * Most mobs, bots, arrows and explosions find their victims this way, so they can no longer find you.
 * (If a method name changes in a future version, require = 0 makes the hook quietly do nothing.)
 */
@Mixin(Level.class)
public abstract class LevelMixin {
    @Inject(method = "getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;",
            at = @At("RETURN"), cancellable = true, require = 0)
    private void ghostspear$hideFromAreaSearch(Entity except, AABB area, Predicate<? super Entity> predicate,
                                               CallbackInfoReturnable<List<Entity>> cir) {
        cir.setReturnValue(ghostspear$withoutVanished(cir.getReturnValue()));
    }

    @Inject(method = "getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;",
            at = @At("RETURN"), cancellable = true, require = 0)
    private <T extends Entity> void ghostspear$hideFromTypedSearch(EntityTypeTest<Entity, T> test, AABB area,
                                                                   Predicate<? super T> predicate,
                                                                   CallbackInfoReturnable<List<T>> cir) {
        cir.setReturnValue(ghostspear$withoutVanished(cir.getReturnValue()));
    }

    private static <E extends Entity> List<E> ghostspear$withoutVanished(List<E> list) {
        boolean any = false;
        for (E e : list) {
            if (GhostSpearMod.isVanished(e.getUUID())) {
                any = true;
                break;
            }
        }
        if (!any) return list;
        List<E> out = new ArrayList<>(list.size());
        for (E e : list) {
            if (!GhostSpearMod.isVanished(e.getUUID())) out.add(e);
        }
        return out;
    }
}
