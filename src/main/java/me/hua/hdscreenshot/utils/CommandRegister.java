package me.hua.hdscreenshot.utils;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.network.chat.Component;

public class CommandRegister {

	public static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(HDScreenshotCapturer::tick);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
			dispatcher.register(LiteralArgumentBuilder.<FabricClientCommandSource>literal("hdscreenshot")

					.then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("size")
							.then(RequiredArgumentBuilder.<FabricClientCommandSource, Integer>argument(
											"width", IntegerArgumentType.integer(1, 16_384))
									.then(RequiredArgumentBuilder.<FabricClientCommandSource, Integer>argument(
													"height", IntegerArgumentType.integer(1, 16_384))
											.executes(context -> HDScreenshotCapturer.captureSize(
													context.getSource().getClient(),
													IntegerArgumentType.getInteger(context, "width"),
													IntegerArgumentType.getInteger(context, "height"),
													context.getSource()::sendFeedback
											)))))

					.then(LiteralArgumentBuilder.<FabricClientCommandSource>literal("times")
							.then(RequiredArgumentBuilder.<FabricClientCommandSource, Integer>argument(
											"scale", IntegerArgumentType.integer(2, 8))
									.executes(context -> HDScreenshotCapturer.captureTimes(
											context.getSource().getClient(),
											IntegerArgumentType.getInteger(context, "scale"),
											context.getSource()::sendFeedback
									))))

					.executes(context -> {
						context.getSource().sendFeedback(
								Component.literal("Usage: /hdscreenshot size <width> <height> | times <scale>")
						);
						return 0;
					})
			);
		});
	}
}
