package com.lirxowo.nbtexporter.exporter.export;

import com.lirxowo.nbtexporter.NBTExporter;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.Minecraft;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class ExportUtils {

    private ExportUtils() {}

    public static TextureTarget createExportFbo(int width, int height) {
        return new TextureTarget("nbtexporter_export", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
    }

    public static void captureTransparent(TextureTarget fbo, int width, int height, Path outputPath, Minecraft mc, Consumer<Path> onSuccess, Consumer<Exception> onError) {
        GpuTexture colorTexture = fbo.getColorTexture();
        if (colorTexture == null) {
            fbo.destroyBuffers();
            onError.accept(new IllegalStateException("Export framebuffer has no color texture"));
            return;
        }

        try {
            int pixelSize = colorTexture.getFormat().blockSize();
            GpuBuffer buffer = RenderSystem.getDevice().createBuffer(
                    () -> "nbtexporter screenshot", 9, (long) width * height * pixelSize);
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            encoder.copyTextureToBuffer(colorTexture, buffer, 0L, () -> {
                NativeImage image = new NativeImage(width, height, false);
                try (GpuBufferSlice.MappedView read = buffer.map(true, false)) {
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            int argb = read.data().getInt((x + y * width) * pixelSize);
                            image.setPixelABGR(x, height - y - 1, argb);
                        }
                    }
                }
                buffer.close();
                fbo.destroyBuffers();
                saveImage(image, outputPath, mc, onSuccess, onError);
            }, 0);
        } catch (Exception | OutOfMemoryError error) {
            NBTExporter.LOGGER.error("Export readback failed", error);
            fbo.destroyBuffers();
            onError.accept(new RuntimeException("Export failed: " + error.getMessage()));
        }
    }

    static void saveImage(NativeImage image, Path outputPath, Minecraft mc, Consumer<Path> onSuccess, Consumer<Exception> onError) {
        CompletableFuture.runAsync(() -> {
            try {
                if (outputPath.getParent() != null) {
                    Files.createDirectories(outputPath.getParent());
                }
                image.writeToFile(outputPath);
                image.close();
                mc.execute(() -> onSuccess.accept(outputPath));
            } catch (Exception exception) {
                NBTExporter.LOGGER.error("Export failed", exception);
                image.close();
                mc.execute(() -> onError.accept(exception));
            }
        });
    }
}