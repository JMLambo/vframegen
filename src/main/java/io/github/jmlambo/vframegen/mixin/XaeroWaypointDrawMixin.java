package io.github.jmlambo.vframegen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.github.jmlambo.vframegen.XaeroWaypoints;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Coerce;

/**
 * Where Xaero's Minimap draws a waypoint label (icon and name backing), in GUI units: the exact rectangles of
 * the label's own pixels, taken from its draw calls, so nothing around the label is ever touched.
 */
@Pseudo
@Mixin(targets = "xaero.hud.minimap.waypoint.render.world.WaypointWorldRenderer", remap = false)
public abstract class XaeroWaypointDrawMixin {
    private static final String ADD_VERTEX = "Lcom/mojang/blaze3d/vertex/VertexConsumer;addVertex(Lorg/joml/Matrix4fc;FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;";

    @Inject(method = "renderIconWithLabels(Lxaero/common/minimap/waypoints/Waypoint;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;FIILnet/minecraft/client/gui/Font;ILcom/mojang/blaze3d/vertex/PoseStack;Lxaero/lib/client/graphics/XaeroBufferProvider;)V",
            at = @At("HEAD"), require = 0)
    private void vframegen$labelStart(@Coerce Object waypoint, boolean hovered, String a, String b, String c, float scale,
                                      int i1, int i2, @Coerce Object font, int i3, @Coerce Object pose, @Coerce Object buffers, CallbackInfo ci) {
        XaeroWaypoints.labelStart(waypoint);
    }

    @Inject(method = "renderIconWithLabels(Lxaero/common/minimap/waypoints/Waypoint;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;FIILnet/minecraft/client/gui/Font;ILcom/mojang/blaze3d/vertex/PoseStack;Lxaero/lib/client/graphics/XaeroBufferProvider;)V",
            at = @At("RETURN"), require = 0)
    private void vframegen$labelEnd(@Coerce Object waypoint, boolean hovered, String a, String b, String c, float scale,
                                    int i1, int i2, @Coerce Object font, int i3, @Coerce Object pose, @Coerce Object buffers, CallbackInfo ci) {
        XaeroWaypoints.labelEnd();
    }

    @WrapOperation(method = "renderColorBackground(Lcom/mojang/blaze3d/vertex/PoseStack;IFFFFLcom/mojang/blaze3d/vertex/VertexConsumer;)V",
            at = @At(value = "INVOKE", target = ADD_VERTEX), require = 0)
    private VertexConsumer vframegen$bgVertex(VertexConsumer vc, Matrix4fc m, float x, float y, float z, Operation<VertexConsumer> op) {
        Vector3f p = m.transformPosition(x, y, z, new Vector3f());
        XaeroWaypoints.labelPoint(p.x, p.y);
        return op.call(vc, m, x, y, z);
    }

    @WrapOperation(method = "renderTexturedIcon(Lcom/mojang/blaze3d/vertex/PoseStack;IIIFFFFLcom/mojang/blaze3d/vertex/VertexConsumer;)V",
            at = @At(value = "INVOKE", target = ADD_VERTEX), require = 0)
    private VertexConsumer vframegen$iconVertex(VertexConsumer vc, Matrix4fc m, float x, float y, float z, Operation<VertexConsumer> op) {
        Vector3f p = m.transformPosition(x, y, z, new Vector3f());
        XaeroWaypoints.labelPoint(p.x, p.y);
        return op.call(vc, m, x, y, z);
    }

    @WrapOperation(method = "renderWaypointLabel(Ljava/lang/String;Lcom/mojang/blaze3d/vertex/PoseStack;Lxaero/common/minimap/render/MinimapRendererHelper;Lnet/minecraft/client/gui/Font;IF)V",
            at = @At(value = "INVOKE", target = "Lxaero/hud/render/util/RenderBufferUtil;addColoredRect(Lorg/joml/Matrix4f;Lcom/mojang/blaze3d/vertex/VertexConsumer;FFIIFFFF)V"), require = 0)
    private void vframegen$textRect(Matrix4f m, VertexConsumer vc, float x, float y, int w, int h, float r, float g, float b, float a, Operation<Void> op) {
        Vector3f p0 = m.transformPosition(x, y, 0f, new Vector3f());
        Vector3f p1 = m.transformPosition(x + w, y + h, 0f, new Vector3f());
        XaeroWaypoints.labelPoint(p0.x, p0.y);
        XaeroWaypoints.labelPoint(p1.x, p1.y);
        op.call(m, vc, x, y, w, h, r, g, b, a);
    }
}
