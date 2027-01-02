package io.github.jmlambo.vframegen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import io.github.jmlambo.vframegen.HeldGlow;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Mixin;

/** What is submitted in here belongs to the hands (HeldGlow), also what other mods add at its start and end. */
@Mixin(FirstPersonHandsAndItemsRenderer.class)
public abstract class HandsRendererMixin {
    @WrapMethod(method = "submitHandsWithItems", require = 0)
    private void vframegen$hands(float partialTicks, PoseStack poseStack, SubmitNodeCollector collector, PlayerRenderState player,
                                 FirstPersonHandsAndItemsRenderState state, Operation<Void> original) {
        HeldGlow.begin();
        try {
            original.call(partialTicks, poseStack, collector, player, state);
        } finally {
            HeldGlow.end();
        }
    }
}
