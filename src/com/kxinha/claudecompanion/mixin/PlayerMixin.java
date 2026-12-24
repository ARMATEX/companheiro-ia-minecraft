package com.kxinha.claudecompanion.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.kxinha.claudecompanion.bot.BotManager;

import net.minecraft.world.entity.player.Player;

/** The server leaves moving a player to their client. The companion has none, so the server moves it. */
@Mixin(Player.class)
abstract class PlayerMixin {
    @Unique
    private boolean claudecompanion$serverMoved() {
        Player self = (Player) (Object) this;
        return !self.level().isClientSide() && BotManager.isBot(self.getUUID());
    }

    @Inject(method = "isClientAuthoritative", at = @At("HEAD"), cancellable = true)
    private void claudecompanion$authority(CallbackInfoReturnable<Boolean> cir) {
        if (claudecompanion$serverMoved()) cir.setReturnValue(false);
    }

    @Inject(method = {"canSimulateMovement", "isEffectiveAi"}, at = @At("HEAD"), cancellable = true)
    private void claudecompanion$simulate(CallbackInfoReturnable<Boolean> cir) {
        if (claudecompanion$serverMoved()) cir.setReturnValue(true);
    }
}
