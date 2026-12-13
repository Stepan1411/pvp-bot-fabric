package org.stepan1411.pvp_bot.mixin;

import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.stepan1411.pvp_bot.stats.Stats;

/**
 * HeroBot's BotPlayer overrides LivingEntity.damage without calling super, so the vanilla
 * damage mixin never sees bot victims. Hook the override directly.
 * remap=false + intermediary names are required because HeroBot is a separate mod jar.
 */
@Mixin(targets = "hero.bane.herobot.bot.BotPlayer", remap = false)
public abstract class HeroBotDamageMixin {

    @Inject(
            method = "method_64397(Lnet/minecraft/class_3218;Lnet/minecraft/class_1282;F)Z",
            at = @At("HEAD"),
            remap = false,
            require = 0
    )
    private void pvpbot$countDamage(ServerWorld world, DamageSource source, float amount, CallbackInfoReturnable<Boolean> cir) {
        Stats.logHeroHook();
        Stats.onIncomingDamage((LivingEntity) (Object) this, source, amount);
    }
}
