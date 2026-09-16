package com.lirxowo.nbtexporter.exporter.render;

import com.lirxowo.nbtexporter.exporter.core.StructureScene;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.math.Axis;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.util.Mth;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

final class RenderUtils {
    static final float ORTHO_NEAR = 0.01f;
    static final float ORTHO_FAR = 400f;
    static final float CAMERA_DISTANCE = 200f;
    static final float ORTHO_FACTOR = 0.7f;

    private RenderUtils() {}

    static void setupCamera(
            ProjectionMatrixBuffer projectionBuffer,
            StructureScene scene,
            float rotX, float rotY, float zoom, float panX, float panY, float aspect,
            CamState camState
    ) {
        float dim = Math.max(scene.getMaxDimension(), 1f);
        float orthoRange = dim / zoom * ORTHO_FACTOR;

        boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        Matrix4f ortho = new Matrix4f().ortho(
                -orthoRange * aspect, orthoRange * aspect,
                -orthoRange, orthoRange,
                ORTHO_FAR, ORTHO_NEAR, zZeroToOne);
        GpuBufferSlice slice = projectionBuffer.getBuffer(ortho);
        RenderSystem.setProjectionMatrix(slice, ProjectionType.ORTHOGRAPHIC);

        Vec3 camPos = Minecraft.getInstance().gameRenderer.mainCamera().position();
        camState.blockX = Mth.floor(camPos.x);
        camState.blockY = Mth.floor(camPos.y);
        camState.blockZ = Mth.floor(camPos.z);
        camState.offX = (float) (camState.blockX - camPos.x);
        camState.offY = (float) (camState.blockY - camPos.y);
        camState.offZ = (float) (camState.blockZ - camPos.z);

        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix();
        modelView.identity();
        modelView.translate(panX, panY, -CAMERA_DISTANCE);
        modelView.rotate(Axis.XP.rotationDegrees(rotX));
        modelView.rotate(Axis.YP.rotationDegrees(rotY));
        modelView.translate(
                -(scene.getCenterX() + camState.offX),
                -(scene.getCenterY() + camState.offY),
                -(scene.getCenterZ() + camState.offZ));
    }

    static void teardownCamera() {
        RenderSystem.getModelViewStack().popMatrix();
    }

    static CameraRenderState buildCameraState(StructureScene scene) {
        CameraRenderState state = new CameraRenderState();
        state.pos = new Vec3(scene.getCenterX(), scene.getCenterY(), scene.getCenterZ());
        state.blockPos = new BlockPos(Mth.floor(state.pos.x), Mth.floor(state.pos.y), Mth.floor(state.pos.z));
        return state;
    }

    static final class CamState {
        int blockX, blockY, blockZ;
        float offX, offY, offZ;
    }
}