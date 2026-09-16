package com.lirxowo.nbtexporter.exporter.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.EnumMap;
import java.util.Iterator;
import java.util.Map;

class MeshBuildJob {
    private final ModelBlockRenderer modelRenderer;
    private final FluidRenderer fluidRenderer;
    private final RenderBlockGetter blockGetter;
    private final Map<ChunkSectionLayer, ByteBufferBuilder> byteBuffers = new EnumMap<>(ChunkSectionLayer.class);
    private final Map<ChunkSectionLayer, BufferBuilder> builders = new EnumMap<>(ChunkSectionLayer.class);
    private final BlockQuadOutput quadOutput;
    private final FluidRenderer.Output fluidOutput;
    private final Iterator<Map.Entry<BlockPos, BlockState>> iterator;
    private final int total;
    private int processed;
    private boolean cachingEnabled;

    MeshBuildJob(Minecraft mc, RenderBlockGetter blockGetter, Map<BlockPos, BlockState> blocks) {
        this.blockGetter = blockGetter;
        this.modelRenderer = new ModelBlockRenderer(true, true, mc.getBlockColors());
        this.fluidRenderer = new FluidRenderer(mc.getModelManager().getFluidStateModelSet());
        this.quadOutput = (x, y, z, quad, instance) ->
                getOrBeginLayer(byteBuffers, builders, quad.materialInfo().layer()).putBlockBakedQuad(x, y, z, quad, instance);
        this.fluidOutput = layer -> getOrBeginLayer(byteBuffers, builders, layer);
        this.iterator = blocks.entrySet().iterator();
        this.total = blocks.size();
        BlockModelLighter.enableCaching();
        this.cachingEnabled = true;
    }

    boolean step(int budget) {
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

    void upload(Map<ChunkSectionLayer, LayerMesh> output) {
        stopCaching();
        GpuDevice device = RenderSystem.getDevice();
        for (Map.Entry<ChunkSectionLayer, BufferBuilder> entry : builders.entrySet()) {
            try (MeshData mesh = entry.getValue().build()) {
                if (mesh != null) {
                    GpuBuffer vertices = device.createBuffer(
                            () -> "nbtexporter-vbo",
                            GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                            mesh.vertexBuffer());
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

    void abort() {
        stopCaching();
        byteBuffers.values().forEach(ByteBufferBuilder::close);
    }

    float progress() {
        return total == 0 ? 1f : (float) processed / total;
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

    private void stopCaching() {
        if (cachingEnabled) {
            BlockModelLighter.clearCache();
            cachingEnabled = false;
        }
    }

    static BufferBuilder getOrBeginLayer(Map<ChunkSectionLayer, ByteBufferBuilder> byteBuffers, Map<ChunkSectionLayer, BufferBuilder> builders, ChunkSectionLayer layer) {
        BufferBuilder builder = builders.get(layer);
        if (builder == null) {
            ByteBufferBuilder byteBuffer = new ByteBufferBuilder(layer.bufferSize());
            builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, layer.vertexFormat());
            byteBuffers.put(layer, byteBuffer);
            builders.put(layer, builder);
        }
        return builder;
    }
}