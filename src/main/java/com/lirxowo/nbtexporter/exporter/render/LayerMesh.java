package com.lirxowo.nbtexporter.exporter.render;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;

record LayerMesh(GpuBuffer vertices, int indexCount, PrimitiveTopology mode, MeshData.SortState sortState) {
    void close() {
        vertices.close();
    }
}