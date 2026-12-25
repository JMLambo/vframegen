package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.github.jmlambo.vframegen.EntityParts;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Entity Model Features draws its own cubes without calling the game's (it replaces the draw), so they
 * are recorded here the same way (ModelPartMixin). Does nothing when that mod is not installed.
 */
@Pseudo
@Mixin(targets = "traben.entity_model_features.models.parts.EMFModelPartCustom$EMFCube", priority = 500, remap = false)
public abstract class EmfCubeMixin {
    @Inject(method = "compile", at = @At("HEAD"), require = 0, remap = false)
    private void vframegen$cube(PoseStack.Pose pose, VertexConsumer buffer, int light, int overlay, int color, CallbackInfo ci) {
        ModelPart.Cube c = (ModelPart.Cube) (Object) this;
        EntityParts.cube(c, pose.pose(), c.minX, c.minY, c.minZ, c.maxX, c.maxY, c.maxZ);
    }
}
