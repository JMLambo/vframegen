package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.github.jmlambo.vframegen.CubeBox;
import io.github.jmlambo.vframegen.EntityParts;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Where each part of a mob's model is drawn (EntityParts): the pose it draws a cube with, and the cube's
 * box. Cubes go through here whether the game's own ModelPart, Entity Model Features or anything else drew them,
 * except where a mod draws them itself (ModelPartCubesMixin). Early (low priority), so it runs before Sodium's replacement of the draw.
 */
@Mixin(value = ModelPart.Cube.class, priority = 500)
public abstract class ModelPartMixin implements CubeBox {
    @Shadow
    @Final
    public ModelPart.Polygon[] polygons;

    @Unique
    private float[] vframegen$box;

    @Override
    public float[] vframegen$box() {
        if (vframegen$box == null) {
            float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
            for (ModelPart.Polygon side : polygons) {
                for (ModelPart.Vertex v : side.vertices()) {
                    b[0] = Math.min(b[0], v.x());
                    b[1] = Math.min(b[1], v.y());
                    b[2] = Math.min(b[2], v.z());
                    b[3] = Math.max(b[3], v.x());
                    b[4] = Math.max(b[4], v.y());
                    b[5] = Math.max(b[5], v.z());
                }
            }
            vframegen$box = b;
        }
        return vframegen$box;
    }

    @Inject(method = "compile", at = @At("HEAD"), require = 0)
    private void vframegen$cube(PoseStack.Pose pose, VertexConsumer buffer, int light, int overlay, int color, CallbackInfo ci) {
        EntityParts.cube(this, pose.pose(), vframegen$box());
    }
}
