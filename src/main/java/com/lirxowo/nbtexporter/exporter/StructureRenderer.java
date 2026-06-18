package com.lirxowo.nbtexporter.exporter;

import com.lirxowo.nbtexporter.NBTExporter;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public class StructureRenderer implements AutoCloseable {

    private static final float ORTHO_NEAR = 0.01f;
    private static final float ORTHO_FAR = 400f;
    private static final float CAMERA_DISTANCE = 200f;
    private static final float ORTHO_FACTOR = 0.7f;

    private final StructureScene scene;
    private final VirtualBlockLevel virtualLevel;
    private final RenderBlockGetter blockGetter;

    private static final int MESH_BUILD_BUDGET_PER_FRAME = 4096;

    private final Map<ChunkSectionLayer, LayerMesh> blockMeshes = new EnumMap<>(ChunkSectionLayer.class);
    private MeshBuildJob meshBuildJob;
    private boolean meshesReady;

    private final Set<BlockEntity> failedBlockEntities = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Entity> failedEntities = Collections.newSetFromMap(new IdentityHashMap<>());

    private final List<CachedBlockEntityState> cachedBlockEntityStates = new ArrayList<>();
    private final List<CachedEntityState> cachedEntityStates = new ArrayList<>();
    private long lastExtractGameTime = Long.MIN_VALUE;

    private GpuBuffer cachedSortedIndices;
    private IndexType cachedSortType;
    private Vector3f cachedSortEye;

    private final ProjectionMatrixBuffer projectionBuffer = new ProjectionMatrixBuffer("nbtexporter");
    private final GpuBuffer lightsBuffer;

    private TextureTarget previewTarget;
    private int previewTexWidth;
    private int previewTexHeight;

    private int camBlockX;
    private int camBlockY;
    private int camBlockZ;
    private float camOffX;
    private float camOffY;
    private float camOffZ;

    private record PendingExport(Path outputPath, int resolution, float rotX, float rotY, float zoom, float panX, float panY, Consumer<Path> onSuccess, Consumer<Exception> onError) {}
    private PendingExport pendingExport;

    public StructureRenderer(StructureScene scene, Level level) {
        this.scene = scene;
        this.virtualLevel = new VirtualBlockLevel(level, scene.getBlocks(), scene.getBlockEntityNbt());
        this.virtualLevel.initAllBlockEntities();
        this.virtualLevel.initEntities(scene.getEntities());
        this.virtualLevel.refreshTransmitterConnections();
        this.virtualLevel.updateNeighborStates();
        this.blockGetter = new RenderBlockGetter(this.virtualLevel);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer lightData = Std140Builder.onStack(stack, Lighting.UBO_SIZE)
                    .putVec3(new Vector3f(2f, 2f, 2f))
                    .putVec3(new Vector3f(-2f, -2f, -2f))
                    .get();
            this.lightsBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "nbtexporter-lights", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, lightData);
        }
    }

    public void renderPreview(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1, float rotX, float rotY, float zoom, float panX, float panY) {
        Minecraft mc = Minecraft.getInstance();
        int rectWidth = Math.max(1, x1 - x0);
        int rectHeight = Math.max(1, y1 - y0);
        int guiScale = Math.max(1, mc.getWindow().getGuiScale());
        int texWidth = rectWidth * guiScale;
        int texHeight = rectHeight * guiScale;
        ensurePreviewTarget(texWidth, texHeight);
        float aspect = (float) texWidth / texHeight;

        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                Objects.requireNonNull(previewTarget.getColorTexture()), new Vector4f(0f, 0f, 0f, 0f), Objects.requireNonNull(previewTarget.getDepthTexture()), 0.0);

        RenderSystem.backupProjectionMatrix();
        setupCamera(rotX, rotY, zoom, panX, panY, aspect);

        renderScene(mc, previewTarget);

        teardownCamera();
        RenderSystem.restoreProjectionMatrix();

        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        graphics.blit(Objects.requireNonNull(previewTarget.getColorTextureView()), sampler, x0, y0, x1, y1, 0f, 1f, 1f, 0f);

        tickPendingExport(mc);
    }

    private void ensurePreviewTarget(int width, int height) {
        if (previewTarget == null || previewTexWidth != width || previewTexHeight != height) {
            if (previewTarget != null) {
                previewTarget.destroyBuffers();
            }
            previewTarget = new TextureTarget("nbtexporter_preview", width, height, true, GpuFormat.RGBA8_UNORM);
            previewTexWidth = width;
            previewTexHeight = height;
        }
    }

    public void exportToPng(Path outputPath, int resolution, float rotX, float rotY, float zoom, float panX, float panY, Consumer<Path> onSuccess, Consumer<Exception> onError) {
        if (pendingExport != null) {
            onError.accept(new RuntimeException("Export already in progress"));
            return;
        }
        if (meshesReady) {
            doExport(new PendingExport(outputPath, resolution, rotX, rotY, zoom, panX, panY, onSuccess, onError));
        } else {
            pendingExport = new PendingExport(outputPath, resolution, rotX, rotY, zoom, panX, panY, onSuccess, onError);
        }
    }

    private void tickPendingExport(Minecraft mc) {
        if (pendingExport == null || !meshesReady) {
            return;
        }
        PendingExport export = pendingExport;
        pendingExport = null;
        doExport(export);
    }

    private void doExport(PendingExport export) {
        Minecraft mc = Minecraft.getInstance();
        float aspect = (float) mc.getWindow().getGuiScaledWidth() / mc.getWindow().getGuiScaledHeight();

        int maxSize = Math.min(export.resolution(), RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize());
        int exportWidth;
        int exportHeight;
        if (aspect >= 1.0f) {
            exportWidth = maxSize;
            exportHeight = Math.max(1, Math.round(maxSize / aspect));
        } else {
            exportWidth = Math.max(1, Math.round(maxSize * aspect));
            exportHeight = maxSize;
        }

        TextureTarget fbo;
        try {
            fbo = new TextureTarget("nbtexporter_export", exportWidth, exportHeight, true, GpuFormat.RGBA8_UNORM);
        } catch (Exception | OutOfMemoryError error) {
            NBTExporter.LOGGER.error("Export failed: resolution {}x{} is too large", exportWidth, exportHeight, error);
            export.onError().accept(new RuntimeException("Resolution too large. Try a smaller value."));
            return;
        }

        GpuTexture colorTexture = Objects.requireNonNull(fbo.getColorTexture());
        GpuTexture depthTexture = Objects.requireNonNull(fbo.getDepthTexture());
        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(colorTexture, new Vector4f(0f, 0f, 0f, 0f), depthTexture, 0.0);

        RenderSystem.backupProjectionMatrix();
        setupCamera(export.rotX(), export.rotY(), export.zoom(), export.panX(), export.panY(), aspect);

        renderScene(mc, fbo);

        teardownCamera();
        RenderSystem.restoreProjectionMatrix();

        captureTransparent(fbo, exportWidth, exportHeight, export.outputPath(), mc, export.onSuccess(), export.onError());
    }

    private void setupCamera(float rotX, float rotY, float zoom, float panX, float panY, float aspect) {
        float dim = Math.max(scene.getMaxDimension(), 1f);
        float orthoRange = dim / zoom * ORTHO_FACTOR;

        boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        Matrix4f ortho = new Matrix4f().ortho(-orthoRange * aspect, orthoRange * aspect, -orthoRange, orthoRange, ORTHO_FAR, ORTHO_NEAR, zZeroToOne);
        GpuBufferSlice slice = projectionBuffer.getBuffer(ortho);
        RenderSystem.setProjectionMatrix(slice, ProjectionType.ORTHOGRAPHIC);

        Vec3 camPos = Minecraft.getInstance().gameRenderer.mainCamera().position();
        camBlockX = Mth.floor(camPos.x);
        camBlockY = Mth.floor(camPos.y);
        camBlockZ = Mth.floor(camPos.z);
        camOffX = (float) (camBlockX - camPos.x);
        camOffY = (float) (camBlockY - camPos.y);
        camOffZ = (float) (camBlockZ - camPos.z);

        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.identity();
        modelView.translate(panX, panY, -CAMERA_DISTANCE);
        modelView.rotate(Axis.XP.rotationDegrees(rotX));
        modelView.rotate(Axis.YP.rotationDegrees(rotY));
        modelView.translate(-(scene.getCenterX() + camOffX), -(scene.getCenterY() + camOffY), -(scene.getCenterZ() + camOffZ));
    }

    private static void teardownCamera() {
        RenderSystem.getModelViewStack().popMatrix();
    }

    private void renderScene(Minecraft mc, RenderTarget target) {
        stepMeshBuild(mc, false);

        TextureAtlas atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        GpuTextureView atlasView = atlas.getTextureView();
        GpuSampler atlasSampler = RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, true);
        int atlasWidth = atlas.getTexture().getWidth(0);
        int atlasHeight = atlas.getTexture().getHeight(0);

        GpuTextureView prevColorOverride = RenderSystem.outputColorTextureOverride;
        GpuTextureView prevDepthOverride = RenderSystem.outputDepthTextureOverride;
        RenderSystem.outputColorTextureOverride = target.getColorTextureView();
        RenderSystem.outputDepthTextureOverride = target.getDepthTextureView();
        try {
            for (Map.Entry<ChunkSectionLayer, LayerMesh> entry : blockMeshes.entrySet()) {
                drawLayer(mc, target, entry.getKey(), entry.getValue(), atlasView, atlasSampler, atlasWidth, atlasHeight);
            }

            renderFeatures(mc);
        } finally {
            RenderSystem.outputColorTextureOverride = prevColorOverride;
            RenderSystem.outputDepthTextureOverride = prevDepthOverride;
        }
    }

    private void stepMeshBuild(Minecraft mc, boolean finishNow) {
        if (meshesReady) {
            return;
        }
        if (meshBuildJob == null) {
            meshBuildJob = new MeshBuildJob(mc);
        }
        boolean done = meshBuildJob.step(finishNow ? Integer.MAX_VALUE : MESH_BUILD_BUDGET_PER_FRAME);
        if (done) {
            meshBuildJob.upload(blockMeshes);
            meshBuildJob = null;
            meshesReady = true;
        }
    }

    public float buildProgress() {
        if (meshesReady) {
            return 1f;
        }
        return meshBuildJob == null ? 0f : meshBuildJob.progress();
    }

    private BufferBuilder getOrBeginLayer(Map<ChunkSectionLayer, ByteBufferBuilder> byteBuffers, Map<ChunkSectionLayer, BufferBuilder> builders, ChunkSectionLayer layer) {
        BufferBuilder builder = builders.get(layer);
        if (builder == null) {
            ByteBufferBuilder byteBuffer = new ByteBufferBuilder(layer.bufferSize());
            builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, layer.vertexFormat());
            byteBuffers.put(layer, byteBuffer);
            builders.put(layer, builder);
        }
        return builder;
    }

    private void drawLayer(Minecraft mc, RenderTarget target, ChunkSectionLayer layer, LayerMesh mesh, GpuTextureView atlasView, GpuSampler atlasSampler, int atlasWidth, int atlasHeight) {
        RenderPipeline pipeline = layer.pipeline();

        GpuBuffer indices;
        IndexType indexType;
        MeshData.SortState sortState = mesh.sortState();
        if (sortState != null) {
            Vector3f eye = new Matrix4f(RenderSystem.getModelViewMatrixCopy()).invert().transformPosition(new Vector3f());
            if (cachedSortedIndices == null || !eye.equals(cachedSortEye)) {
                try (ByteBufferBuilder sortScratch = ByteBufferBuilder.exactlySized(mesh.indexCount() * Integer.BYTES)) {
                    ByteBufferBuilder.Result sortedIndices = sortState.buildSortedIndexBuffer(sortScratch, VertexSorting.byDistance(eye));
                    if (sortedIndices != null) {
                        if (cachedSortedIndices != null) {
                            cachedSortedIndices.close();
                        }
                        cachedSortedIndices = RenderSystem.getDevice().createBuffer(() -> "nbtexporter-indices",
                                GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, sortedIndices.byteBuffer());
                        cachedSortType = sortState.indexType();
                        cachedSortEye = eye;
                        sortedIndices.close();
                    }
                }
            }
        }
        if (sortState != null && cachedSortedIndices != null) {
            indices = cachedSortedIndices;
            indexType = cachedSortType;
        } else {
            RenderSystem.AutoStorageIndexBuffer auto = RenderSystem.getSequentialBuffer(mesh.mode());
            indices = auto.getBuffer(mesh.indexCount());
            indexType = auto.type();
        }

        GpuBufferSlice chunkSection = RenderSystem.getDynamicUniforms().writeChunkSections(
                new DynamicUniforms.ChunkSectionInfo(RenderSystem.getModelViewMatrixCopy(), camBlockX, camBlockY, camBlockZ, 1.0f, atlasWidth, atlasHeight))[0];

        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "nbtexporter",
                Objects.requireNonNull(target.getColorTextureView()), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty())) {
            pass.setPipeline(pipeline);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("ChunkSection", chunkSection);
            pass.bindTexture("Sampler0", atlasView, atlasSampler);
            pass.bindTexture("Sampler2", mc.gameRenderer.lightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setVertexBuffer(0, mesh.vertices().slice());
            pass.setIndexBuffer(indices, indexType);
            pass.drawIndexed(mesh.indexCount(), 1, 0, 0, 0);
        }
    }

    private void renderFeatures(Minecraft mc) {
        List<BlockEntity> blockEntities = virtualLevel.getRenderedBlockEntities();
        List<Entity> entities = virtualLevel.getRenderedEntities();
        if (blockEntities.isEmpty() && entities.isEmpty()) {
            return;
        }

        BlockEntityRenderDispatcher beDispatcher = mc.getBlockEntityRenderDispatcher();
        EntityRenderDispatcher entityDispatcher = mc.getEntityRenderDispatcher();
        beDispatcher.prepare(Vec3.ZERO);
        //noinspection DataFlowIssue
        entityDispatcher.prepare(mc.gameRenderer.mainCamera(), null);

        long gameTime = mc.level != null ? mc.level.getGameTime() : 0L;
        if (gameTime != lastExtractGameTime) {
            lastExtractGameTime = gameTime;
            extractFeatureStates(beDispatcher, entityDispatcher, blockEntities, entities);
        }

        if (cachedBlockEntityStates.isEmpty() && cachedEntityStates.isEmpty()) {
            return;
        }

        RenderSystem.setShaderLights(lightsBuffer.slice(0, Lighting.UBO_SIZE));
        FeatureRenderDispatcher featureDispatcher = mc.gameRenderer.featureRenderDispatcher();
        SubmitNodeStorage submitNodeStorage = new SubmitNodeStorage();
        CameraRenderState cameraState = buildCameraState();

        for (CachedBlockEntityState cached : cachedBlockEntityStates) {
            BlockPos pos = cached.pos();
            PoseStack pose = new PoseStack();
            pose.translate(pos.getX() + camOffX, pos.getY() + camOffY, pos.getZ() + camOffZ);
            beDispatcher.submit(cached.state(), pose, submitNodeStorage, cameraState);
        }

        for (CachedEntityState cached : cachedEntityStates) {
            PoseStack pose = new PoseStack();
            entityDispatcher.submit(cached.state(), cameraState, cached.x() + camOffX, cached.y() + camOffY, cached.z() + camOffZ, pose, submitNodeStorage);
        }

        try {
            featureDispatcher.renderAllFeatures(submitNodeStorage);
        } catch (Exception exception) {
            NBTExporter.LOGGER.warn("BlockEntity/Entity feature rendering failed", exception);
        }
    }

    private void extractFeatureStates(BlockEntityRenderDispatcher beDispatcher, EntityRenderDispatcher entityDispatcher,
                                      List<BlockEntity> blockEntities, List<Entity> entities) {
        cachedBlockEntityStates.clear();
        cachedEntityStates.clear();

        for (BlockEntity blockEntity : blockEntities) {
            if (failedBlockEntities.contains(blockEntity)) {
                continue;
            }
            try {
                BlockEntityRenderState state = beDispatcher.tryExtractRenderState(blockEntity, 0f, null, false);
                if (state == null) {
                    continue;
                }
                state.lightCoords = LightCoordsUtil.FULL_BRIGHT;
                cachedBlockEntityStates.add(new CachedBlockEntityState(state, blockEntity.getBlockPos()));
            } catch (Exception exception) {
                failedBlockEntities.add(blockEntity);
            }
        }

        for (Entity entity : entities) {
            if (failedEntities.contains(entity)) {
                continue;
            }
            try {
                EntityRenderState state = entityDispatcher.extractEntity(entity, 0f);
                state.lightCoords = LightCoordsUtil.FULL_BRIGHT;
                cachedEntityStates.add(new CachedEntityState(state, entity.getX(), entity.getY(), entity.getZ()));
            } catch (Exception exception) {
                failedEntities.add(entity);
            }
        }
    }

    private CameraRenderState buildCameraState() {
        CameraRenderState state = new CameraRenderState();
        state.pos = new Vec3(scene.getCenterX(), scene.getCenterY(), scene.getCenterZ());
        state.blockPos = new BlockPos(Mth.floor(state.pos.x), Mth.floor(state.pos.y), Mth.floor(state.pos.z));
        return state;
    }

    private void captureTransparent(TextureTarget fbo, int width, int height, Path outputPath, Minecraft mc, Consumer<Path> onSuccess, Consumer<Exception> onError) {
        GpuTexture colorTexture = fbo.getColorTexture();
        if (colorTexture == null) {
            fbo.destroyBuffers();
            onError.accept(new IllegalStateException("Export framebuffer has no color texture"));
            return;
        }

        try {
            int pixelSize = colorTexture.getFormat().blockSize();
            GpuBuffer buffer = RenderSystem.getDevice().createBuffer(() -> "nbtexporter screenshot", 9, (long) width * height * pixelSize);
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

    private void saveImage(NativeImage image, Path outputPath, Minecraft mc, Consumer<Path> onSuccess, Consumer<Exception> onError) {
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

    private void releaseMeshes() {
        pendingExport = null;
        if (meshBuildJob != null) {
            meshBuildJob.abort();
            meshBuildJob = null;
        }
        blockMeshes.values().forEach(LayerMesh::close);
        blockMeshes.clear();
        meshesReady = false;
        if (cachedSortedIndices != null) {
            cachedSortedIndices.close();
            cachedSortedIndices = null;
            cachedSortType = null;
            cachedSortEye = null;
        }
    }

    @Override
    public void close() {
        releaseMeshes();
        if (previewTarget != null) {
            previewTarget.destroyBuffers();
            previewTarget = null;
        }
        projectionBuffer.close();
        lightsBuffer.close();
    }

    private record LayerMesh(GpuBuffer vertices, int indexCount, PrimitiveTopology mode, MeshData.SortState sortState) {
        void close() {
            vertices.close();
        }
    }

    private record CachedBlockEntityState(BlockEntityRenderState state, BlockPos pos) {
    }

    private record CachedEntityState(EntityRenderState state, double x, double y, double z) {
    }

    private final class MeshBuildJob {
        private final ModelBlockRenderer modelRenderer;
        private final FluidRenderer fluidRenderer;
        private final Map<ChunkSectionLayer, ByteBufferBuilder> byteBuffers = new EnumMap<>(ChunkSectionLayer.class);
        private final Map<ChunkSectionLayer, BufferBuilder> builders = new EnumMap<>(ChunkSectionLayer.class);
        private final BlockQuadOutput quadOutput;
        private final FluidRenderer.Output fluidOutput;
        private final Iterator<Map.Entry<BlockPos, BlockState>> iterator;
        private final int total;
        private int processed;
        private boolean cachingEnabled;

        private MeshBuildJob(Minecraft mc) {
            this.modelRenderer = new ModelBlockRenderer(true, true, mc.getBlockColors());
            this.fluidRenderer = new FluidRenderer(mc.getModelManager().getFluidStateModelSet());
            this.quadOutput = (x, y, z, quad, instance) ->
                    getOrBeginLayer(byteBuffers, builders, quad.materialInfo().layer()).putBlockBakedQuad(x, y, z, quad, instance);
            this.fluidOutput = layer -> getOrBeginLayer(byteBuffers, builders, layer);
            this.iterator = scene.getBlocks().entrySet().iterator();
            this.total = scene.getBlocks().size();
            BlockModelLighter.enableCaching();
            this.cachingEnabled = true;
        }

        private boolean step(int budget) {
            Minecraft mc = Minecraft.getInstance();
            int count = 0;
            while (count < budget && iterator.hasNext()) {
                Map.Entry<BlockPos, BlockState> entry = iterator.next();
                tesselate(mc, entry.getKey(), entry.getValue());
                count++;
                processed++;
            }
            return !iterator.hasNext();
        }

        private void tesselate(Minecraft mc, BlockPos pos, BlockState state) {
            FluidState fluidState = state.getFluidState();
            if (!fluidState.isEmpty()) {
                fluidRenderer.tesselate(blockGetter, pos, fluidOutput, state, fluidState);
            }
            if (state.getRenderShape() == RenderShape.MODEL) {
                BlockStateModel model = mc.getModelManager().getBlockStateModelSet().get(state);
                modelRenderer.tesselateBlock(quadOutput, pos.getX(), pos.getY(), pos.getZ(), blockGetter, pos, state, model, state.getSeed(pos));
            }
        }

        private void upload(Map<ChunkSectionLayer, LayerMesh> output) {
            stopCaching();
            GpuDevice device = RenderSystem.getDevice();
            for (Map.Entry<ChunkSectionLayer, BufferBuilder> entry : builders.entrySet()) {
                try (MeshData mesh = entry.getValue().build()) {
                    if (mesh != null) {
                        GpuBuffer vertices = device.createBuffer(() -> "nbtexporter-vbo",
                                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, mesh.vertexBuffer());
                        MeshData.SortState sortState = null;
                        if (entry.getKey() == ChunkSectionLayer.TRANSLUCENT) {
                            try (ByteBufferBuilder sortScratch = ByteBufferBuilder.exactlySized(mesh.drawState().indexCount() * Integer.BYTES)) {
                                sortState = mesh.sortQuads(sortScratch, VertexSorting.DISTANCE_TO_ORIGIN);
                            }
                        }
                        output.put(entry.getKey(), new LayerMesh(vertices, mesh.drawState().indexCount(), mesh.drawState().primitiveTopology(), sortState));
                    }
                }
            }
            byteBuffers.values().forEach(ByteBufferBuilder::close);
        }

        private void abort() {
            stopCaching();
            byteBuffers.values().forEach(ByteBufferBuilder::close);
        }

        private void stopCaching() {
            if (cachingEnabled) {
                BlockModelLighter.clearCache();
                cachingEnabled = false;
            }
        }

        private float progress() {
            return total == 0 ? 1f : (float) processed / total;
        }
    }
}
