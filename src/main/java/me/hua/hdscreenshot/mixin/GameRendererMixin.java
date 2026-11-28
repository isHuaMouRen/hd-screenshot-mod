package me.hua.hdscreenshot.mixin;

import me.hua.hdscreenshot.utils.HDScreenshotCapturer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Shadow
	@Final
	private GameRenderState gameRenderState;

	@Inject(method = "renderLevel", at = @At("HEAD"))
	private void hdScreenshot$prepareTile(CallbackInfo callbackInfo) {
		HDScreenshotCapturer.beforeRender((GameRenderer) (Object) this, gameRenderState);
	}

	@Inject(method = "renderLevel", at = @At("TAIL"))
	private void hdScreenshot$captureTile(CallbackInfo callbackInfo) {
		HDScreenshotCapturer.afterRender((GameRenderer) (Object) this);
	}

	@Inject(method = "render3dHud", at = @At("HEAD"), cancellable = true)
	private void hdScreenshot$hideRepeatedHud(CameraRenderState camera, PlayerRenderState player,
											  OptionsRenderState options, boolean postEffectActive,
											  CallbackInfo callbackInfo) {
		if (HDScreenshotCapturer.shouldHideRepeatedHud()) {
			callbackInfo.cancel();
		}
	}
}
