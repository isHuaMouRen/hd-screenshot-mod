package me.hua.hdscreenshot.utils;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import me.hua.hdscreenshot.HDScreenshot;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;

public final class HDScreenshotCapturer {
	private static final int MAX_DIMENSION = 16_384;
	private static final long MAX_PIXEL_COUNT = 64_000_000L;
	private static final int MAX_FREEZE_WAIT_TICKS = 100;
	private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

	private static Capture activeCapture;

	private HDScreenshotCapturer() {
	}

	public static int captureSize(Minecraft client, int width, int height, Consumer<Component> feedback) {
		return start(client, width, height, feedback);
	}

	public static int captureTimes(Minecraft client, int scale, Consumer<Component> feedback) {
		if (scale < 2 || scale > 8) {
			feedback.accept(Component.literal("Scale must be between 2 and 8."));
			return 0;
		}

		RenderTarget target = client.gameRenderer.mainRenderTarget();
		long width = (long) target.width * scale;
		long height = (long) target.height * scale;
		if (width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
			feedback.accept(Component.literal("Requested image is too large."));
			return 0;
		}
		return start(client, (int) width, (int) height, feedback);
	}

	private static int start(Minecraft client, int width, int height, Consumer<Component> feedback) {
		if (activeCapture != null) {
			feedback.accept(Component.literal("An HD screenshot is already being captured."));
			return 0;
		}
		if (client.level == null) {
			feedback.accept(Component.literal("Join a world before taking an HD screenshot."));
			return 0;
		}

		RenderTarget target = client.gameRenderer.mainRenderTarget();
		int tileWidth = target.width;
		int tileHeight = target.height;
		if (tileWidth <= 0 || tileHeight <= 0 || width < tileWidth || height < tileHeight
			|| width > MAX_DIMENSION || height > MAX_DIMENSION || (long) width * height > MAX_PIXEL_COUNT) {
			feedback.accept(Component.literal(
				"Image must be at least the framebuffer size and no larger than 16,384 px per side or 64 million pixels."
			));
			return 0;
		}

		NativeImage image;
		try {
			image = new NativeImage(width, height, false);
		} catch (RuntimeException exception) {
			HDScreenshot.LOGGER.error("Could not allocate the HD screenshot image.", exception);
			feedback.accept(Component.literal("Could not allocate the HD screenshot image."));
			return 0;
		}

		Path outputPath;
		try {
			outputPath = createOutputPath(client.gameDirectory.toPath());
		} catch (RuntimeException exception) {
			image.close();
			HDScreenshot.LOGGER.error("Could not prepare the HD screenshot output path.", exception);
			feedback.accept(Component.literal("Could not prepare the HD screenshot output path."));
			return 0;
		}

		Capture capture = new Capture(client, client.level, width, height, tileWidth, tileHeight,
			image, outputPath, feedback);
		activeCapture = capture;
		tryFreezeIntegratedServer(capture);
		feedback.accept(Component.literal("Capturing " + width + "x" + height
			+ " HD screenshot with the camera locked. Permitted singleplayer tick-freeze commands will be used if available."));
		return 1;
	}

	public static boolean shouldHideRepeatedHud() {
		return activeCapture != null && activeCapture.preparedThisFrame;
	}

	public static void tick(Minecraft client) {
		Capture capture = activeCapture;
		if (capture == null) {
			return;
		}
		if (client.level != capture.level) {
			cancel(capture, "HD screenshot cancelled because the world changed.");
			return;
		}

		RenderTarget target = client.gameRenderer.mainRenderTarget();
		if (target.width != capture.tileWidth || target.height != capture.tileHeight) {
			cancel(capture, "HD screenshot cancelled because the framebuffer size changed.");
			return;
		}

		if (capture.freezeCheckPending && ++capture.freezeWaitTicks > MAX_FREEZE_WAIT_TICKS) {
			capture.freezeCheckPending = false;
			feedback(capture, "Could not check the integrated server tick state; continuing with the camera locked.");
		}
	}

	public static void beforeRender(GameRenderer renderer, GameRenderState renderState) {
		Capture capture = activeCapture;
		if (capture == null || capture.awaitingReadback || capture.freezeCheckPending) {
			return;
		}

		CameraRenderState camera = renderState.levelRenderState.cameraRenderState;
		if (camera == null || camera.pos == null || camera.orientation == null
			|| camera.projectionMatrix == null || camera.viewRotationMatrix == null) {
			return;
		}

		capture.renderCamera = camera;
		capture.frameCamera = new CameraSnapshot(camera);
		if (capture.lockedCamera == null) {
			capture.lockedCamera = new CameraSnapshot(camera);
		}
		capture.lockedCamera.apply(camera);

		int tileColumn = capture.tileIndex % capture.tileColumns;
		int tileRow = capture.tileIndex / capture.tileColumns;
		float horizontalScale = (float) capture.width / capture.tileWidth;
		float verticalScale = (float) capture.height / capture.tileHeight;
		Matrix4f crop = new Matrix4f()
			.identity()
			.m00(horizontalScale)
			.m11(verticalScale)
			.m30(horizontalScale - 2 * tileColumn - 1)
			.m31(2 * tileRow + 1 - verticalScale);
		camera.projectionMatrix.mulLocal(crop);
		capture.preparedThisFrame = true;
	}

	public static void afterRender(GameRenderer renderer) {
		Capture capture = activeCapture;
		if (capture == null || !capture.preparedThisFrame) {
			return;
		}

		capture.preparedThisFrame = false;
		capture.awaitingReadback = true;
		try {
			Screenshot.takeScreenshot(renderer.mainRenderTarget(), image ->
				capture.client.execute(() -> completeTile(capture, image))
			);
		} catch (RuntimeException exception) {
			HDScreenshot.LOGGER.error("Failed to read an HD screenshot tile.", exception);
			cancel(capture, "HD screenshot failed while reading a tile.");
		} finally {
			if (capture.frameCamera != null && capture.renderCamera != null) {
				capture.frameCamera.apply(capture.renderCamera);
				capture.frameCamera = null;
				capture.renderCamera = null;
			}
		}
	}

	private static void completeTile(Capture capture, NativeImage tile) {
		if (activeCapture != capture) {
			tile.close();
			return;
		}

		try {
			if (tile.getWidth() != capture.tileWidth || tile.getHeight() != capture.tileHeight) {
				cancel(capture, "HD screenshot failed: framebuffer size changed during capture.");
				return;
			}

			int tileColumn = capture.tileIndex % capture.tileColumns;
			int tileRow = capture.tileIndex / capture.tileColumns;
			int destinationX = tileColumn * capture.tileWidth;
			int destinationY = tileRow * capture.tileHeight;
			int copyWidth = Math.min(capture.tileWidth, capture.width - destinationX);
			int copyHeight = Math.min(capture.tileHeight, capture.height - destinationY);
			capture.image.copyRect(tile, destinationX, destinationY,
				0, 0, copyWidth, copyHeight, false, false);
			capture.tileIndex++;
			capture.awaitingReadback = false;

			if (capture.tileIndex == capture.tileColumns * capture.tileRows) {
				activeCapture = null;
				releaseTickFreeze(capture);
				saveImage(capture);
			}
		} catch (RuntimeException exception) {
			HDScreenshot.LOGGER.error("Failed to assemble an HD screenshot tile.", exception);
			cancel(capture, "HD screenshot failed while assembling the image.");
		} finally {
			tile.close();
		}
	}

	private static void tryFreezeIntegratedServer(Capture capture) {
		Minecraft client = capture.client;
		if (!client.hasSingleplayerServer()) {
			return;
		}

		IntegratedServer server = client.getSingleplayerServer();
		ClientPacketListener connection = client.getConnection();
		if (server == null || !server.isRunning() || connection == null || !hasTickCommand(connection)) {
			return;
		}

		capture.freezeConnection = connection;
		capture.freezeCheckPending = true;
		try {
			server.execute(() -> {
				boolean alreadyFrozen = server.tickRateManager().isFrozen();
				client.execute(() -> {
					if (activeCapture != capture || !capture.freezeCheckPending) {
						return;
					}
					capture.freezeCheckPending = false;
					if (!alreadyFrozen && client.level == capture.level && client.getConnection() == connection) {
						connection.sendCommand("tick freeze");
						capture.issuedTickFreeze = true;
					}
				});
			});
		} catch (RuntimeException exception) {
			capture.freezeCheckPending = false;
			HDScreenshot.LOGGER.warn("Could not check the integrated server tick state.", exception);
		}
	}

	private static void releaseTickFreeze(Capture capture) {
		if (!capture.issuedTickFreeze) {
			return;
		}
		capture.issuedTickFreeze = false;
		ClientPacketListener connection = capture.client.getConnection();
		if (capture.client.level == capture.level && connection == capture.freezeConnection
			&& connection != null && hasTickCommand(connection)) {
			connection.sendCommand("tick unfreeze");
		} else {
			String message = "Could not restore the integrated server tick state after HD screenshot capture.";
			HDScreenshot.LOGGER.warn(message);
			feedback(capture, message);
		}
	}

	private static boolean hasTickCommand(ClientPacketListener connection) {
		var tickCommand = connection.getCommands().getRoot().getChild("tick");
		return tickCommand != null
			&& tickCommand.getChild("freeze") != null
			&& tickCommand.getChild("unfreeze") != null;
	}

	private static void saveImage(Capture capture) {
		Thread.startVirtualThread(() -> {
			try {
				Files.createDirectories(capture.outputPath.getParent());
				capture.image.writeToFile(capture.outputPath);
				HDScreenshot.LOGGER.info("Saved HD screenshot to {}", capture.outputPath);
				capture.client.execute(() ->
					capture.feedback.accept(Component.literal("HD screenshot saved to " + capture.outputPath))
				);
			} catch (IOException exception) {
				HDScreenshot.LOGGER.error("Could not save HD screenshot to {}.", capture.outputPath, exception);
				capture.client.execute(() ->
					capture.feedback.accept(Component.literal("Could not save HD screenshot. See the game log for details."))
				);
			} finally {
				capture.image.close();
			}
		});
	}

	private static Path createOutputPath(Path gameDirectory) {
		Path screenshotDirectory = gameDirectory.resolve("screenshots");
		String timestamp = LocalDateTime.now().format(FILE_TIMESTAMP);
		Path outputPath = screenshotDirectory.resolve("hd-screenshot-" + timestamp + ".png");
		int suffix = 1;
		while (Files.exists(outputPath)) {
			outputPath = screenshotDirectory.resolve("hd-screenshot-" + timestamp + "-" + suffix++ + ".png");
		}
		return outputPath;
	}

	private static void cancel(Capture capture, String message) {
		if (activeCapture != capture) {
			return;
		}
		activeCapture = null;
		releaseTickFreeze(capture);
		capture.image.close();
		feedback(capture, message);
	}

	private static void feedback(Capture capture, String message) {
		capture.feedback.accept(Component.literal(message));
	}

	private static final class Capture {
		private final Minecraft client;
		private final ClientLevel level;
		private final int width;
		private final int height;
		private final int tileWidth;
		private final int tileHeight;
		private final int tileColumns;
		private final int tileRows;
		private final NativeImage image;
		private final Path outputPath;
		private final Consumer<Component> feedback;
		private int tileIndex;
		private int freezeWaitTicks;
		private boolean awaitingReadback;
		private boolean preparedThisFrame;
		private boolean freezeCheckPending;
		private boolean issuedTickFreeze;
		private ClientPacketListener freezeConnection;
		private CameraRenderState renderCamera;
		private CameraSnapshot lockedCamera;
		private CameraSnapshot frameCamera;

		private Capture(Minecraft client, ClientLevel level, int width, int height, int tileWidth, int tileHeight,
						NativeImage image, Path outputPath, Consumer<Component> feedback) {
			this.client = client;
			this.level = level;
			this.width = width;
			this.height = height;
			this.tileWidth = tileWidth;
			this.tileHeight = tileHeight;
			this.tileColumns = (width + tileWidth - 1) / tileWidth;
			this.tileRows = (height + tileHeight - 1) / tileHeight;
			this.image = image;
			this.outputPath = outputPath;
			this.feedback = feedback;
		}
	}

	private static final class CameraSnapshot {
		private final BlockPos blockPos;
		private final Vec3 position;
		private final float xRot;
		private final float yRot;
		private final Quaternionf orientation;
		private final Matrix4f projectionMatrix;
		private final Matrix4f viewRotationMatrix;
		private final Frustum cullFrustum;

		private CameraSnapshot(CameraRenderState camera) {
			this.blockPos = camera.blockPos;
			this.position = camera.pos;
			this.xRot = camera.xRot;
			this.yRot = camera.yRot;
			this.orientation = new Quaternionf(camera.orientation);
			this.projectionMatrix = new Matrix4f(camera.projectionMatrix);
			this.viewRotationMatrix = new Matrix4f(camera.viewRotationMatrix);
			this.cullFrustum = camera.cullFrustum == null ? null : new Frustum(camera.cullFrustum);
		}

		private void apply(CameraRenderState camera) {
			camera.blockPos = blockPos;
			camera.pos = position;
			camera.xRot = xRot;
			camera.yRot = yRot;
			camera.orientation.set(orientation);
			camera.projectionMatrix.set(projectionMatrix);
			camera.viewRotationMatrix.set(viewRotationMatrix);
			camera.cullFrustum = cullFrustum == null ? null : new Frustum(cullFrustum);
		}
	}
}
