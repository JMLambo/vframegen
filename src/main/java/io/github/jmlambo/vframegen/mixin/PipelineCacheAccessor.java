package io.github.jmlambo.vframegen.mixin;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** What ShaderPrep needs to compile into the game's own cache. */
@Mixin(PipelineCache.class)
public interface PipelineCacheAccessor {
    @Accessor("cache")
    Map<PipelineCache.Key, CompiledRenderPipeline> vframegen$cache();

    @Accessor("pipelineBuilder")
    PipelineBuilder vframegen$builder();

    @Accessor("shaderSource")
    ShaderSource vframegen$source();
}
