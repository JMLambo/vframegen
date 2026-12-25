package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.github.jmlambo.vframegen.EntityParts;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Where each part of a mob's model is drawn (EntityParts): the pose it draws a cube with, and the cube's
 * box. Every cube of every model goes through here, whether the game's own ModelPart, Entity Model Features
 * or anything else drew it. Early (low priority), so it runs before Sodium's replacement of the draw.
 */
@Mixin(value = ModelPart.Cube.class, priority = 500)
public abstract class ModelPartMixin {
    @Shadow
    @Final
    public float minX, minY, minZ, maxX, maxY, maxZ;

    @Inject(method = "compile", at = @At("HEAD"), require = 0)
    private void vframegen$cube(PoseStack.Pose pose, VertexConsumer buffer, int light, int overlay, int color, CallbackInfo ci) {
        EntityParts.cube(this, pose.pose(), minX, minY, minZ, maxX, maxY, maxZ);
    }
}
