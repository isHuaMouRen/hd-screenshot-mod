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
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Consumer;

public final class HDScreenshotCapturer {
	private static final long MEBIBYTE = 1024L * 1024L;
	private static final long MINIMUM_SYSTEM_RESERVE = 512L * MEBIBYTE;
	private static final long MINIMUM_HEAP_RESERVE = 128L * MEBIBYTE;
	private static final long MINIMUM_ENCODER_RESERVE = 64L * MEBIBYTE;
	private static final int MAX_FREEZE_WAIT_TICKS = 100;
	private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss.SSS");

	private static Capture activeCapture;
	private static volatile double averageTileMillis;
	private static volatile double averageWriteBytesPerSecond;

	private HDScreenshotCapturer() {
	}

	public static int captureSize(Minecraft client, int width, int height, Consumer<Component> feedback) {
		return start(client, width, height, feedback);
	}

	public static int captureTimes(Minecraft client, int scale, Consumer<Component> feedback) {
		if (scale < 2) {
			feedback.accept(Component.literal("Scale must be at least 2."));
			return 0;
		}

		RenderTarget target = client.gameRenderer.mainRenderTarget();
		long width = (long) target.width * scale;
		long height = (long) target.height * scale;
		if (width > Integer.MAX_VALUE || height > Integer.MAX_VALUE || width <= 0 || height <= 0) {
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
		if (tileWidth <= 0 || tileHeight <= 0 || width < tileWidth || height < tileHeight) {
			feedback.accept(Component.literal("Image dimensions must be at least the framebuffer size."));
			return 0;
		}

		CaptureEstimate estimate;
		try {
			estimate = estimateCapture(client, width, height, tileWidth, tileHeight, target);
		} catch (ArithmeticException exception) {
			feedback.accept(Component.literal("Requested image is too large to estimate safely."));
			return 0;
		}

		if (!estimate.safeToStart) {
			feedback.accept(Component.literal(formatEstimate(estimate, width, height)
					+ " Capture cancelled to preserve system and Java heap memory."));
			return 0;
		}

		NativeImage image;
		try {
			image = new NativeImage(width, height, false);
		} catch (OutOfMemoryError error) {
			HDScreenshot.LOGGER.error("Native memory allocation failed for the HD screenshot.", error);
			feedback.accept(Component.literal("Capture cancelled: image allocation failed despite the memory estimate."));
			return 0;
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
				image, outputPath, feedback, estimate);
		activeCapture = capture;
		tryFreezeIntegratedServer(capture);
		feedback.accept(Component.literal(formatEstimate(estimate, width, height) + " Capture started."));
		return 1;
	}

	private static CaptureEstimate estimateCapture(Minecraft client, int width, int height,
												   int tileWidth, int tileHeight, RenderTarget target) {
		long pixelCount = Math.multiplyExact((long) width, height);
		long outputBytes = Math.multiplyExact(pixelCount, 4L);
		long tilePixels = Math.multiplyExact((long) tileWidth, tileHeight);
		long tileImageBytes = Math.multiplyExact(tilePixels, 4L);
		int readbackBytesPerPixel = target.getColorTexture() == null
				? 4
				: Math.max(4, target.getColorTexture().getFormat().blockSize());
		long readbackBytes = Math.multiplyExact(tilePixels, readbackBytesPerPixel);
		long encoderReserve = Math.max(MINIMUM_ENCODER_RESERVE, outputBytes / 4);
		long peakBytes = Math.addExact(Math.addExact(outputBytes, encoderReserve),
				Math.addExact(tileImageBytes, readbackBytes));

		long tileColumns = ((long) width + tileWidth - 1) / tileWidth;
		long tileRows = ((long) height + tileHeight - 1) / tileHeight;
		long tileCount = Math.multiplyExact(tileColumns, tileRows);
		double tileMillis = averageTileMillis;
		if (tileMillis <= 0) {
			tileMillis = Math.max(50.0, 1000.0 / Math.max(1, client.getFps()));
		}
		double writeRate = averageWriteBytesPerSecond > 0
				? averageWriteBytesPerSecond
				: 25.0 * MEBIBYTE;
		double estimatedMillis = tileCount * tileMillis + outputBytes / writeRate * 1000.0;

		long availableSystemBytes = -1;
		var operatingSystem = ManagementFactory.getOperatingSystemMXBean();
		if (operatingSystem instanceof com.sun.management.OperatingSystemMXBean memoryBean) {
			availableSystemBytes = memoryBean.getFreeMemorySize();
		}
		long systemReserve = availableSystemBytes < 0
				? 0
				: Math.max(MINIMUM_SYSTEM_RESERVE, availableSystemBytes / 5);
		long availableHeapBytes = availableHeapBytes();
		boolean safeToStart = availableSystemBytes > systemReserve
				&& peakBytes <= availableSystemBytes - systemReserve
				&& availableHeapBytes >= MINIMUM_HEAP_RESERVE;

		return new CaptureEstimate(peakBytes, outputBytes, availableSystemBytes, systemReserve,
				availableHeapBytes, tileCount, estimatedMillis, safeToStart);
	}

	private static long availableHeapBytes() {
		Runtime runtime = Runtime.getRuntime();
		long usedHeapBytes = runtime.totalMemory() - runtime.freeMemory();
		return Math.max(0, runtime.maxMemory() - usedHeapBytes);
	}

	private static String formatEstimate(CaptureEstimate estimate, int width, int height) {
		String availableMemory = estimate.availableSystemBytes < 0
				? "unavailable"
				: formatBytes(estimate.availableSystemBytes);
		return String.format(Locale.ROOT,
				"HD screenshot %dx%d; %d tiles; estimated peak memory %s; available system memory %s; safety reserve %s; available Java heap %s; estimated time %s.",
				width, height, estimate.tileCount, formatBytes(estimate.peakBytes),
				availableMemory, formatBytes(estimate.systemReserveBytes), formatBytes(estimate.availableHeapBytes),
				formatDuration(estimate.estimatedMillis));
	}

	private static String formatBytes(long bytes) {
		return String.format(Locale.ROOT, "%.1f MiB", bytes / (double) MEBIBYTE);
	}

	private static String formatDuration(double millis) {
		long seconds = Math.max(1, (long) Math.ceil(millis / 1000.0));
		if (seconds < 60) {
			return seconds + " s";
		}
		return seconds / 60 + " min " + seconds % 60 + " s";
	}

	private static void recordTileStart(Capture capture) {
		long now = System.nanoTime();
		if (capture.lastTileStartNanos != 0) {
			double sampleMillis = (now - capture.lastTileStartNanos) / 1_000_000.0;
			averageTileMillis = averageTileMillis == 0
					? sampleMillis
					: averageTileMillis * 0.75 + sampleMillis * 0.25;
		}
		capture.lastTileStartNanos = now;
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

		long tileColumn = capture.tileIndex % capture.tileColumns;
		long tileRow = capture.tileIndex / capture.tileColumns;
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
		recordTileStart(capture);
		try {
			Screenshot.takeScreenshot(renderer.mainRenderTarget(), image ->
					capture.client.execute(() -> completeTile(capture, image))
			);
		} catch (OutOfMemoryError error) {
			HDScreenshot.LOGGER.error("Insufficient memory while reading an HD screenshot tile.", error);
			cancel(capture, "HD screenshot cancelled: insufficient memory to read a tile.");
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

			long tileColumn = capture.tileIndex % capture.tileColumns;
			long tileRow = capture.tileIndex / capture.tileColumns;
			int destinationX = Math.toIntExact(tileColumn * capture.tileWidth);
			int destinationY = Math.toIntExact(tileRow * capture.tileHeight);
			int copyWidth = Math.min(capture.tileWidth, capture.width - destinationX);
			int copyHeight = Math.min(capture.tileHeight, capture.height - destinationY);
			tile.copyRect(capture.image, 0, 0,
					destinationX, destinationY, copyWidth, copyHeight, false, false);
			capture.tileIndex++;
			capture.awaitingReadback = false;

			if (capture.tileIndex == capture.tileCount) {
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
		try {
			Thread.startVirtualThread(() -> {
				long startedAt = System.nanoTime();
				try {
					Files.createDirectories(capture.outputPath.getParent());
					capture.image.writeToFile(capture.outputPath);
					recordWriteSpeed(capture.outputBytes, System.nanoTime() - startedAt);
					HDScreenshot.LOGGER.info("Saved HD screenshot to {}", capture.outputPath);
					capture.client.execute(() ->
							capture.feedback.accept(Component.literal("HD screenshot saved to " + capture.outputPath))
					);
				} catch (OutOfMemoryError error) {
					HDScreenshot.LOGGER.error("Insufficient memory while encoding HD screenshot {}.", capture.outputPath, error);
					capture.client.execute(() ->
							capture.feedback.accept(Component.literal("Could not encode HD screenshot: insufficient memory."))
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
		} catch (OutOfMemoryError error) {
			capture.image.close();
			HDScreenshot.LOGGER.error("Could not start the HD screenshot encoder.", error);
			feedback(capture, "Could not encode HD screenshot: insufficient memory to start the encoder.");
		}
	}

	private static void recordWriteSpeed(long outputBytes, long elapsedNanos) {
		if (elapsedNanos <= 0) {
			return;
		}
		double sampleBytesPerSecond = outputBytes * 1_000_000_000.0 / elapsedNanos;
		averageWriteBytesPerSecond = averageWriteBytesPerSecond == 0
				? sampleBytesPerSecond
				: averageWriteBytesPerSecond * 0.75 + sampleBytesPerSecond * 0.25;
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
		private final long tileColumns;
		private final long tileCount;
		private final NativeImage image;
		private final Path outputPath;
		private final Consumer<Component> feedback;
		private final long outputBytes;
		private long tileIndex;
		private long lastTileStartNanos;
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
						NativeImage image, Path outputPath, Consumer<Component> feedback, CaptureEstimate estimate) {
			this.client = client;
			this.level = level;
			this.width = width;
			this.height = height;
			this.tileWidth = tileWidth;
			this.tileHeight = tileHeight;
			this.tileColumns = ((long) width + tileWidth - 1) / tileWidth;
			long tileRows = ((long) height + tileHeight - 1) / tileHeight;
			this.tileCount = Math.multiplyExact(tileColumns, tileRows);
			this.image = image;
			this.outputPath = outputPath;
			this.feedback = feedback;
			this.outputBytes = estimate.outputBytes;
		}
	}

	private record CaptureEstimate(long peakBytes, long outputBytes, long availableSystemBytes,
								   long systemReserveBytes, long availableHeapBytes, long tileCount,
								   double estimatedMillis, boolean safeToStart) {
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
