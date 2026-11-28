package me.hua.hdscreenshot.utils;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;

public final class HotkeyRegister {
	private static final KeyMapping HD_SCREENSHOT_KEY = KeyMappingHelper.registerKeyMapping(
			new KeyMapping(
					"key.hd-screenshot.capture",
					InputConstants.Type.KEYBOARD,
					InputConstants.KEY_F8,
					KeyMapping.Category.MISC
			),
			KeyMappingContext.IN_GAME
	);

	private HotkeyRegister() {
	}

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			HDScreenshotCapturer.tick(client);
			while (HD_SCREENSHOT_KEY.consumeClick()) {
				HDScreenshotCapturer.captureTimes(
						client,
						4,
						message -> client.gui.chatListener().handleSystemMessage(message, false)
				);
			}
		});
	}
}
