package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import io.github.jmlambo.vframegen.NameTags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Where a name tag is: the exact corners of its background plate, from the same pose the tag is drawn with
 * (see SubmitNodeCollection.submitNameTag), so a generated frame can keep it where it was drawn.
 */
@Mixin(SubmitNodeCollection.class)
public abstract class NameTagSubmitMixin {
    @Inject(method = "submitNameTag", at = @At("HEAD"), require = 0)
    private void vframegen$tag(PoseStack poseStack, Vec3 attachment, int offset, Component name, boolean seeThrough,
                               int lightCoords, CameraRenderState camera, CallbackInfo ci) {
        if (attachment == null || camera == null) return;
        try {
            Matrix4f base = poseStack.last().pose();
            // Only the camera player's tag is used, and it is near the camera: a crowd's tags must not fill the list.
            if (base.m30() * base.m30() + base.m32() * base.m32() > 144f) return;
            Matrix4f pose = new Matrix4f(base)
                    .translate((float) attachment.x, (float) attachment.y + 0.5f, (float) attachment.z)
                    .rotate(camera.orientation)
                    .scale(0.025f, -0.025f, 0.025f);
            float w = Minecraft.getInstance().font.width(name);
            float x0 = -w / 2.0f - 1.0f, x1 = w / 2.0f + 1.0f, y0 = offset - 1.0f, y1 = offset + 9.0f;
            float[] c = new float[12];
            Vector3f v = new Vector3f();
            float[][] pts = {{x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}};
            for (int i = 0; i < 4; i++) {
                pose.transformPosition(pts[i][0], pts[i][1], 0f, v);
                c[i * 3] = v.x;
                c[i * 3 + 1] = v.y;
                c[i * 3 + 2] = v.z;
            }
            NameTags.add(base.m30(), base.m32(), c);
        } catch (RuntimeException ignored) {
            // The tag is just not pinned.
        }
    }
}
