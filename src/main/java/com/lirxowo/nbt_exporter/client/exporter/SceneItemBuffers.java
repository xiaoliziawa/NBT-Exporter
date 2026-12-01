package com.lirxowo.nbt_exporter.client.exporter;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraftforge.client.model.pipeline.VertexConsumerWrapper;

import java.util.IdentityHashMap;
import java.util.Map;

final class SceneItemBuffers implements MultiBufferSource {
    private final MultiBufferSource source;
    private final int sceneLight;
    private final Map<RenderType, LitVertices> layers = new IdentityHashMap<>();

    SceneItemBuffers(MultiBufferSource source, int sceneLight) {
        this.source = source;
        this.sceneLight = sceneLight;
    }

    @Override
    public VertexConsumer getBuffer(RenderType layer) {
        VertexConsumer vertices = source.getBuffer(layer);
        if (layer.format() != DefaultVertexFormat.NEW_ENTITY) return vertices;

        LitVertices lit = layers.get(layer);
        if (lit == null || !lit.wraps(vertices)) {
            lit = new LitVertices(vertices);
            layers.put(layer, lit);
        }
        return lit;
    }

    private final class LitVertices extends VertexConsumerWrapper {
        LitVertices(VertexConsumer vertices) {
            super(vertices);
        }

        boolean wraps(VertexConsumer vertices) {
            return parent == vertices;
        }

        private int resolveLight(int light) {
            return light == 0 ? sceneLight : light;
        }

        @Override
        public VertexConsumer uv2(int blockLight, int skyLight) {
            if ((blockLight | skyLight) == 0) {
                parent.uv2(sceneLight);
            } else {
                parent.uv2(blockLight, skyLight);
            }
            return this;
        }

        @Override
        public void vertex(float x, float y, float z, float red, float green, float blue, float alpha,
                           float u, float v, int overlay, int light, float normalX, float normalY, float normalZ) {
            parent.vertex(x, y, z, red, green, blue, alpha, u, v, overlay, resolveLight(light), normalX, normalY, normalZ);
        }

        @Override
        public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha,
                                int light, int overlay, boolean readExistingColor) {
            parent.putBulkData(pose, quad, red, green, blue, alpha, resolveLight(light), overlay, readExistingColor);
        }
    }
}
