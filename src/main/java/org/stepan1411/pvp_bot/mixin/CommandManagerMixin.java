package org.stepan1411.pvp_bot.mixin;

import com.mojang.brigadier.ParseResults;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.stepan1411.pvp_bot.stats.Stats;

/** Counts pvpbot commands typed by players (1.21 routes them through CommandManager.execute). */
@Mixin(CommandManager.class)
public abstract class CommandManagerMixin {

    @Inject(method = "execute(Lcom/mojang/brigadier/ParseResults;Ljava/lang/String;)V", at = @At("HEAD"))
    private void pvpbot$countCommand(ParseResults<ServerCommandSource> parse, String command, CallbackInfo ci) {
        Stats.recordParsedCommand(parse);
    }
}
