package org.stepan1411.pvp_bot.mixin;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.stepan1411.pvp_bot.stats.Stats;

/** Counts pvpbot commands executed programmatically through the dispatcher. */
@Mixin(CommandDispatcher.class)
public abstract class CommandDispatcherMixin {

    @Inject(method = "execute(Lcom/mojang/brigadier/ParseResults;)I", at = @At("HEAD"))
    private void pvpbot$countCommand(ParseResults<?> parse, CallbackInfoReturnable<Integer> cir) {
        Stats.recordParsedCommand(parse);
    }
}
