package com.lirxowo.nbtexporter.exporter.render;

import com.lirxowo.nbtexporter.NBTExporter;
import com.lirxowo.nbtexporter.exporter.core.StructureScene;
import com.lirxowo.nbtexporter.exporter.export.ExportUtils;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

public class StructureRenderer implements AutoCloseable {

    private final StructureScene scene;
    private final VirtualBlockLevel virtualLevel;
    private final RenderBlockGetter blockGetter;

    private static final int MESH_BUILD_BUDGET_PER_FRAME = 4096;
    private static final float CHUNK_VISIBILITY = 1.0f;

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
    private final GpuBuffer terrainTransformBuffer;
    private final GpuBuffer chunkSectionBuffer;

    private TextureTarget previewTarget;
    private int previewTexWidth;
    private int previewTexHeight;

    private final RenderUtils.CamState camState = new RenderUtils.CamState();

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

        int uniformUsage = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
        this.terrainTransformBuffer = RenderSystem.getDevice().createBuffer(
                () -> "nbtexporter-terrain", uniformUsage, DynamicGpuData.TERRAIN_TRANSFORM_UBO_SIZE);
        this.chunkSectionBuffer = RenderSystem.getDevice().createBuffer(
                () -> "nbtexporter-chunk-section", uniformUsage, DynamicGpuData.CHUNK_SECTION_UBO_SIZE);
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
        RenderUtils.setupCamera(projectionBuffer, scene, rotX, rotY, zoom, panX, panY, aspect, camState);

        renderScene(mc, previewTarget);

        RenderUtils.teardownCamera();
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
            previewTarget = new TextureTarget("nbtexporter_preview", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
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
            fbo = ExportUtils.createExportFbo(exportWidth, exportHeight);
        } catch (Exception | OutOfMemoryError error) {
            NBTExporter.LOGGER.error("Export failed: resolution {}x{} is too large", exportWidth, exportHeight, error);
            export.onError().accept(new RuntimeException("Resolution too large. Try a smaller value."));
            return;
        }

        GpuTextureView colorView = Objects.requireNonNull(fbo.getColorTextureView());
        GpuTextureView depthView = Objects.requireNonNull(fbo.getDepthTextureView());
        RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                fbo.getColorTexture(), new Vector4f(0f, 0f, 0f, 0f), fbo.getDepthTexture(), 0.0);

        RenderSystem.backupProjectionMatrix();
        RenderUtils.setupCamera(projectionBuffer, scene, export.rotX(), export.rotY(), export.zoom(), export.panX(), export.panY(), aspect, camState);

        renderScene(mc, fbo);

        RenderUtils.teardownCamera();
        RenderSystem.restoreProjectionMatrix();

        ExportUtils.captureTransparent(fbo, exportWidth, exportHeight, export.outputPath(), mc, export.onSuccess(), export.onError());
    }

    private void renderScene(Minecraft mc, RenderTarget target) {
        stepMeshBuild(mc, false);

        TextureAtlas atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        GpuTextureView atlasView = atlas.getTextureView();
        GpuSampler atlasSampler = RenderSystem.getSamplerCache().getSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, true);
        int atlasWidth = atlas.getTexture().getWidth(0);
        int atlasHeight = atlas.getTexture().getHeight(0);

        uploadTerrainUniforms(atlasWidth, atlasHeight);

        for (Map.Entry<ChunkSectionLayer, LayerMesh> entry : blockMeshes.entrySet()) {
            drawLayer(mc, target, entry.getKey(), entry.getValue(), atlasView, atlasSampler);
        }

        renderFeatures(mc, target);
    }

    private void stepMeshBuild(Minecraft mc, boolean finishNow) {
        if (meshesReady) {
            return;
        }
        if (meshBuildJob == null) {
            meshBuildJob = new MeshBuildJob(mc, blockGetter, scene.getBlocks());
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

    private void uploadTerrainUniforms(int atlasWidth, int atlasHeight) {
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            encoder.writeToBuffer(terrainTransformBuffer.slice(),
                    Std140Builder.onStack(stack, DynamicGpuData.TERRAIN_TRANSFORM_UBO_SIZE)
                            .putMat4f(RenderSystem.getModelViewMatrixCopy())
                            .putIVec2(atlasWidth, atlasHeight)
                            .get());
            encoder.writeToBuffer(chunkSectionBuffer.slice(),
                    Std140Builder.onStack(stack, DynamicGpuData.CHUNK_SECTION_UBO_SIZE)
                            .putIVec3(camState.blockX, camState.blockY, camState.blockZ)
                            .putFloat(CHUNK_VISIBILITY)
                            .get());
        }
    }

    private void drawLayer(Minecraft mc, RenderTarget target, ChunkSectionLayer layer, LayerMesh mesh, GpuTextureView atlasView, GpuSampler atlasSampler) {
        RenderPipeline pipeline = layer.pipeline(false);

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

        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "nbtexporter",
                Objects.requireNonNull(target.getColorTextureView()), Optional.empty(),
                target.getDepthTextureView(), OptionalDouble.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("TerrainUniform", terrainTransformBuffer);
            pass.setUniform("ChunkSection", chunkSectionBuffer);
            pass.setUniform("Sampler0", atlasView, atlasSampler);
            pass.setUniform("Sampler2", mc.gameRenderer.lightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.setVertexBuffer(0, mesh.vertices().slice());
            pass.setIndexBuffer(indices, indexType);
            pass.drawIndexed(mesh.indexCount(), 1, 0, 0, 0);
        }
    }

    private void renderFeatures(Minecraft mc, RenderTarget target) {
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
        CameraRenderState cameraState = RenderUtils.buildCameraState(scene);

        for (CachedBlockEntityState cached : cachedBlockEntityStates) {
            BlockPos pos = cached.pos();
            PoseStack pose = new PoseStack();
            pose.translate(pos.getX() + camState.offX, pos.getY() + camState.offY, pos.getZ() + camState.offZ);
            beDispatcher.submit(cached.state(), pose, submitNodeStorage, cameraState);
        }

        for (CachedEntityState cached : cachedEntityStates) {
            PoseStack pose = new PoseStack();
            entityDispatcher.submit(cached.state(), cameraState, cached.x() + camState.offX, cached.y() + camState.offY, cached.z() + camState.offZ, pose, submitNodeStorage);
        }

        try (FeatureRenderDispatcher.PreparedFrame frame = featureDispatcher.prepareFrame(submitNodeStorage)) {
            if (frame.isEmpty()) {
                return;
            }
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "nbtexporter-features",
                    Objects.requireNonNull(target.getColorTextureView()), Optional.empty(),
                    target.getDepthTextureView(), OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                FeatureRenderDispatcher.renderAllFeatures(pass, frame);
            }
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
        terrainTransformBuffer.close();
        chunkSectionBuffer.close();
    }

    private record CachedBlockEntityState(BlockEntityRenderState state, BlockPos pos) {}

    private record CachedEntityState(EntityRenderState state, double x, double y, double z) {}
}