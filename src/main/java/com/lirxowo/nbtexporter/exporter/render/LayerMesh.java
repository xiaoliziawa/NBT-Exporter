package com.lirxowo.nbtexporter.exporter.render;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.vertex.MeshData;

record LayerMesh(GpuBuffer vertices, int indexCount, PrimitiveTopology mode, MeshData.SortState sortState) {
    void close() {
        vertices.close();
    }
}