package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.github.jmlambo.vframegen.CubeBox;
import io.github.jmlambo.vframegen.EntityParts;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Records the game's own cubes before their part draws them: Polydium hands those straight to Sodium, and
 * ModelPartMixin never saw them (a mob without a model pack had no parts, and broke up). Without Polydium they are
 * recorded there a second time, which changes nothing.
 */
@Mixin(value = ModelPart.class, priority = 500)
public abstract class ModelPartCubesMixin {
    @Shadow
    @Final
    private List<ModelPart.Cube> cubes;

    @Inject(method = "compile", at = @At("HEAD"), require = 0)
    private void vframegen$cubes(PoseStack.Pose pose, VertexConsumer buffer, int light, int overlay, int color, CallbackInfo ci) {
        if (!EntityParts.wanted()) return;
        for (int i = 0; i < cubes.size(); i++) {
            ModelPart.Cube cube = cubes.get(i);
            // (Another mod's kind of cube goes the usual way, and may draw itself somewhere else.)
            if (cube.getClass() == ModelPart.Cube.class) EntityParts.cube(cube, pose.pose(), ((CubeBox) (Object) cube).vframegen$box());
        }
    }
}
