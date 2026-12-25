package io.github.jmlambo.vframegen.mixin;

import io.github.jmlambo.vframegen.Compat;
import io.github.jmlambo.vframegen.DeferredSolidAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import io.github.jmlambo.vframegen.FrameGenerator;
import io.github.jmlambo.vframegen.TemporalUpscaler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.RenderPassLayouts;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Keeps the depth of the opaque world, from before water and other translucents are drawn, for
 * generated frames (FrameGenerator.captureOpaqueDepth).
 *
 * <p>Improved Transparency draws translucents in executeOit, after the opaque pass is closed: the
 * depth is copied at its start. Classic transparency draws them in the same render pass as the
 * opaque world, where nothing can be copied: they are moved into a pass of their own, right after
 * it, with the same targets and state, and the depth is copied in between.
 */
// Priority below the default (1000): applied first, so our wrappers sit inside other mods' wrappers
// of the same calls. The deferred calls below keep the Operation they get and call it after the
// handler returned; outside Iris's beginTranslucents wrapper that Operation was Iris's, whose
// @Local reference is gone by then ("Use of a disposed LocalRef", crash on joining a world with the
// official Iris and shaders off). Inside it, the Operation is the plain vanilla call.
@Mixin(value = LevelRenderer.class, priority = 500)
public abstract class LevelRendererMixin implements DeferredSolidAccess {
    @Shadow
    @Final
    private LevelTargetBundle targets;

    @Unique
    private ChunkSectionsToRender vframegen$deferredSections;
    @Unique
    private FeatureRenderDispatcher.PreparedFrame vframegen$deferredFeatures;
    @Unique
    private ChunkSectionsToRender.ImprovedFogTextures vframegen$deferredFog;
    @Unique
    private boolean vframegen$deferredWaterMask;
    // The call itself, so other mods' wrappers around it still run (once, with the new pass).
    @Unique
    private Operation<Void> vframegen$deferredCall;

    @Shadow
    private com.mojang.renderpearl.api.textures.GpuSampler chunkLayerSampler;

    // The terrain sampler: made with temporal upscaling's mip bias (lower-resolution rendering
    // would otherwise pick blurrier mip levels, and the history could not get the detail back).
    @WrapOperation(method = "lambda$addMainPass$0", require = 0, at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createSampler(Lcom/mojang/renderpearl/api/textures/AddressMode;Lcom/mojang/renderpearl/api/textures/AddressMode;Lcom/mojang/renderpearl/api/textures/FilterMode;Lcom/mojang/renderpearl/api/textures/FilterMode;ILjava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/textures/GpuSampler;"))
    private com.mojang.renderpearl.api.textures.GpuSampler vframegen$biasedTerrainSampler(
            com.mojang.renderpearl.api.device.GpuDevice device, com.mojang.renderpearl.api.textures.AddressMode u,
            com.mojang.renderpearl.api.textures.AddressMode v, com.mojang.renderpearl.api.textures.FilterMode min,
            com.mojang.renderpearl.api.textures.FilterMode mag, int anisotropy, java.util.OptionalDouble maxLod,
            Operation<com.mojang.renderpearl.api.textures.GpuSampler> original) {
        TemporalUpscaler.beginTerrainSampler();
        try {
            return original.call(device, u, v, min, mag, anisotropy, maxLod);
        } finally {
            TemporalUpscaler.endTerrainSampler();
        }
    }

    @Inject(method = "lambda$addMainPass$0", at = @At("HEAD"), require = 0)
    private void vframegen$resetTerrainSampler(CallbackInfo ci) {
        if (TemporalUpscaler.terrainSamplerStale() && chunkLayerSampler != null) {
            chunkLayerSampler.close();
            chunkLayerSampler = null;
        }
    }

    @Shadow
    @Final
    private RenderTarget entityOutlineTarget;
    @Shadow
    private boolean currentFrameRendersEntityOutline;

    // The glowing outline is blended onto the finished world after the image without the held item
    // was kept: draw it into that one as well, or generated frames at a render scale (which are
    // built from it) lose the outline and it flickers.
    @Inject(method = "blitEntityOutline", at = @At("TAIL"), require = 0)
    private void vframegen$outlineIntoNoHand(CallbackInfo ci) {
        if (currentFrameRendersEntityOutline) {
            FrameGenerator.INSTANCE.blitOutlineIntoNoHand(entityOutlineTarget, Minecraft.getInstance().gameRenderer.mainRenderTarget());
        }
    }

    @Unique
    private FeatureRenderDispatcher.PreparedFrame vframegen$deferredSolid;
    @Unique
    private Operation<Void> vframegen$deferredSolidCall;

    // Entities and other solid features are drawn in a pass of their own, after the terrain's, so
    // the depth of the terrain alone can be kept in between (FrameGenerator.captureTerrainDepth).
    @WrapOperation(method = "executeSolid", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;executeSolid(Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void vframegen$deferSolidFeatures(FeatureRenderDispatcher.PreparedFrame features, RenderPass pass,
            Operation<Void> original) {
        if (!FrameGenerator.INSTANCE.wantsTerrainDepth()) {
            original.call(features, pass);
            return;
        }
        if (Compat.vitrailShadersActive()) {
            // Vitrail serves entities through the level's own pass; a pass of ours makes them
            // disappear. Its command encoder closes the level pass for a copy and opens it again
            // on the next draw, so the terrain depth can be taken here without moving anything.
            FrameGenerator.INSTANCE.captureTerrainDepth(Minecraft.getInstance().gameRenderer);
            original.call(features, pass);
            return;
        }
        vframegen$deferredSolid = features;
        vframegen$deferredSolidCall = original;
    }

    @Override
    public void vframegen$runDeferredSolid() {
        FeatureRenderDispatcher.PreparedFrame features = vframegen$deferredSolid;
        Operation<Void> call = vframegen$deferredSolidCall;
        if (features == null) return;
        vframegen$deferredSolid = null;
        vframegen$deferredSolidCall = null;
        FrameGenerator.INSTANCE.captureTerrainDepth(Minecraft.getInstance().gameRenderer);
        RenderTarget main = targets.main.get();
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Solid features", RenderPassLayouts.COLOR_DEPTH, main.getColorTextureView(), Optional.empty(),
                main.getDepthTextureView(), OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            vframegen$bindWaterMask(pass);
            // Aetherium draws the translucent entity phases with these (see Compat.aetheriumLevelSolid).
            boolean aetherium = Compat.aetheriumShadersActive();
            if (aetherium) Compat.aetheriumLevelSolid(features);
            try {
                call.call(features, pass);
            } finally {
                if (aetherium) Compat.aetheriumLevelSolid(null);
            }
        }
    }

    @Inject(method = "executeOit", at = @At("HEAD"), require = 0)
    private void vframegen$depthBeforeOit(CallbackInfo ci) {
        vframegen$runDeferredSolid();
        if (FrameGenerator.INSTANCE.wantsOpaqueDepth()) {
            FrameGenerator.INSTANCE.captureOpaqueDepth(Minecraft.getInstance().gameRenderer);
            FrameGenerator.INSTANCE.captureBeforeBlocks(Minecraft.getInstance().gameRenderer);
        }
    }

    @Unique
    private boolean vframegen$featuresDrawn;
    // The wrapper below is in place: without it, drawing them early would draw them twice.
    @Unique
    private boolean vframegen$featuresWrapped;

    // Translucent entities (players among them) come before translucent blocks: drawn in a pass of their own by
    // vframegen$runDeferredTransparency, so the world can be kept in between (FrameGenerator.captureBeforeBlocks).
    @WrapOperation(method = "executeClassicTransparency", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;executeTranslucent(Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void vframegen$translucentFeatures(FeatureRenderDispatcher.PreparedFrame features, RenderPass pass, Operation<Void> original) {
        vframegen$featuresWrapped = true;
        if (!vframegen$featuresDrawn) original.call(features, pass);
    }

    @WrapOperation(method = "lambda$addMainPass$0", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender$ImprovedFogTextures;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;Z)V"))
    private void vframegen$deferClassicTransparency(LevelRenderer self, ChunkSectionsToRender sections,
            ChunkSectionsToRender.ImprovedFogTextures fog, FeatureRenderDispatcher.PreparedFrame features, RenderPass pass,
            boolean hasWaterMask, Operation<Void> original) {
        if (!FrameGenerator.INSTANCE.wantsOpaqueDepth() || Compat.aetheriumShadersActive()) {
            original.call(self, sections, fog, features, pass, hasWaterMask);
            return;
        }
        if (Compat.vitrailShadersActive()) {
            // Vitrail can close its level pass for a copy (its command encoder does that for every
            // copy and clear), so the depth can be taken right here and the translucents stay in
            // the game's own pass. Deferring them into a pass of ours would make Vitrail open its
            // pack pass inside that one and crash.
            FrameGenerator.INSTANCE.captureOpaqueDepth(Minecraft.getInstance().gameRenderer);
            original.call(self, sections, fog, features, pass, hasWaterMask);
            return;
        }
        vframegen$deferredSections = sections;
        vframegen$deferredFeatures = features;
        vframegen$deferredFog = fog;
        vframegen$deferredWaterMask = hasWaterMask;
        vframegen$deferredCall = original;
    }

    // The opaque pass is closed by here; executeOit (skipped in classic mode) would come next.
    @Inject(method = "lambda$addMainPass$0", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;executeOutline(Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;)V"))
    private void vframegen$runDeferredTransparency(CallbackInfo ci) {
        vframegen$runDeferredSolid();
        ChunkSectionsToRender sections = vframegen$deferredSections;
        FeatureRenderDispatcher.PreparedFrame features = vframegen$deferredFeatures;
        ChunkSectionsToRender.ImprovedFogTextures fog = vframegen$deferredFog;
        boolean hasWaterMask = vframegen$deferredWaterMask;
        Operation<Void> call = vframegen$deferredCall;
        if (sections == null) return;
        vframegen$deferredSections = null;
        vframegen$deferredFeatures = null;
        vframegen$deferredFog = null;
        vframegen$deferredCall = null;
        FrameGenerator.INSTANCE.captureOpaqueDepth(Minecraft.getInstance().gameRenderer);
        RenderTarget main = targets.main.get();
        if (vframegen$featuresWrapped && FrameGenerator.INSTANCE.wantsLayers()) {
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "Translucent features", RenderPassLayouts.COLOR_DEPTH, main.getColorTextureView(), Optional.empty(),
                    main.getDepthTextureView(), OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                vframegen$bindWaterMask(pass);
                features.executeTranslucent(pass);
            }
            vframegen$featuresDrawn = true;
            FrameGenerator.INSTANCE.captureBeforeBlocks(Minecraft.getInstance().gameRenderer);
        }
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "Main (translucent)", RenderPassLayouts.COLOR_DEPTH, main.getColorTextureView(), Optional.empty(),
                main.getDepthTextureView(), OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            vframegen$bindWaterMask(pass);
            call.call((LevelRenderer) (Object) this, sections, fog, features, pass, hasWaterMask);
        } finally {
            vframegen$featuresDrawn = false;
        }
    }

    // 26.4: the chunk shaders read the water mask; vanilla binds it on the main pass, so the passes
    // the solid features and translucents are moved into need it too.
    @Unique
    private void vframegen$bindWaterMask(RenderPass pass) {
        RenderTarget waterMask = targets.waterMask == null ? null : targets.waterMask.get();
        if (waterMask != null && waterMask.getColorTextureView() != null) {
            pass.setUniform("WaterMaskSampler", waterMask.getColorTextureView(),
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
        }
    }
}
