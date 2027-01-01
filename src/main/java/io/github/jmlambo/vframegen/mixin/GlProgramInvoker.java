package io.github.jmlambo.vframegen.mixin;

import com.mojang.renderpearl.backend.opengl.GlProgram;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(GlProgram.class)
public interface GlProgramInvoker {
    @Invoker("<init>")
    static GlProgram vframegen$create(int program, String label) {
        throw new AssertionError();
    }
}
