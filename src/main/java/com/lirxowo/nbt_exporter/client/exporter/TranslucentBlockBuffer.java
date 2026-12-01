package com.lirxowo.nbt_exporter.client.exporter;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;
import org.joml.Vector3f;

final class TranslucentBlockBuffer implements AutoCloseable {
    private final VertexBuffer buffer = new VertexBuffer(VertexBuffer.Usage.DYNAMIC);
    private final BufferBuilder indices = new BufferBuilder(RenderType.TRANSIENT_BUFFER_SIZE);
    private final BufferBuilder.SortState sortState;
    private final Vector3f depthAxis = new Vector3f();
    private final VertexSorting sorting = VertexSorting.byDistance(depthAxis::dot);

    TranslucentBlockBuffer(BufferBuilder vertices) {
        updateDepthAxis();
        vertices.setQuadSorting(sorting);
        sortState = vertices.getSortState();
        upload(vertices.end());
    }

    VertexBuffer sortedBuffer() {
        if (updateDepthAxis()) {
            indices.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
            indices.restoreSortState(sortState);
            indices.setQuadSorting(sorting);
            upload(indices.end());
        }
        return buffer;
    }

    private boolean updateDepthAxis() {
        Matrix4f view = RenderSystem.getModelViewMatrix();
        if (depthAxis.equals(-view.m02(), -view.m12(), -view.m22())) return false;
        depthAxis.set(-view.m02(), -view.m12(), -view.m22());
        return true;
    }

    private void upload(BufferBuilder.RenderedBuffer data) {
        buffer.bind();
        buffer.upload(data);
        VertexBuffer.unbind();
    }

    @Override
    public void close() {
        buffer.close();
    }
}
