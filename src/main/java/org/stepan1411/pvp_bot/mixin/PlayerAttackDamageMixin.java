package org.stepan1411.pvp_bot.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.player.PlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.stepan1411.pvp_bot.stats.Stats;

/**
 * Captures the raw melee hit amount at the attacker side. This also covers HeroBot bots
 * because their BotPlayer.damage override bypasses LivingEntity.damage entirely.
 */
@Mixin(PlayerEntity.class)
public abstract class PlayerAttackDamageMixin {

    @Redirect(
            method = "attack(Lnet/minecraft/entity/Entity;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/entity/Entity;sidedDamage(Lnet/minecraft/entity/damage/DamageSource;F)Z"
            ),
            require = 0
    )
    private boolean pvpbot$countAttack(Entity target, DamageSource source, float amount) {
        if (target instanceof LivingEntity living) {
            Stats.onIncomingDamage(living, source, amount);
        }
        return target.sidedDamage(source, amount);
    }
}
