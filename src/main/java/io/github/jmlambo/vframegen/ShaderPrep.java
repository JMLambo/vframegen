package io.github.jmlambo.vframegen;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import io.github.jmlambo.vframegen.mixin.PipelineCacheAccessor;
import io.github.jmlambo.vframegen.mixin.RenderSystemAccessor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.KHRParallelShaderCompile;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Gets the big shaders of generated frames ready in the background. A graphics driver takes up to half a minute for all of
 * them, and the game stood still for that long at the first start and whenever other ones were needed (another render scale).
 *
 * Vulkan: the game's own way of compiling, on a thread of ours, does all of it. OpenGL: only the thread with the game's
 * context may finish one there, and that is the slow part. So it is linked in a second context, and the finished program is
 * handed over as the driver's own binary (GlPipelineRecompilerMixin), which loads in some 20 ms. NVIDIA's driver holds up the
 * whole process near the end of each link: a hitch of a few seconds is left of it. (Twice as long with a context that
 * shares its programs with the game's.)
 */
public final class ShaderPrep {
    /** Off with -Dvframegen.asyncShaders=false: compiled when first used, as any other. */
    private static final boolean ON = !"false".equals(System.getProperty("vframegen.asyncShaders"));

    private static final class Job {
        final PipelineCache cache;
        final String name;
        volatile CompiledRenderPipeline.Pending pending;
        volatile boolean done;
        /** Somebody asked for it to draw with, rather than to have it in case. */
        boolean needed;
        /** OpenGL: the shaders as the driver gets them, and the program made of them. */
        Map<ShaderType, String> sources;
        int linking;
        volatile ByteBuffer binary;
        int binaryFormat;

        Job(PipelineCache cache, String name) {
            this.cache = cache;
            this.name = name;
        }
    }

    private static final Map<PipelineCache.Key, Job> JOBS = new HashMap<>(); // (render thread)
    private static final List<Job> LEFT = new ArrayList<>(); // (the same, of shaders loaded anew since)
    private static final ThreadLocal<Job> COMPILING = new ThreadLocal<>();
    /** Asked for in this frame, not started yet. (Any other shader the frame compiles itself would wait for them in the driver.) */
    private static final List<Runnable> ASKED = new ArrayList<>();
    private static @Nullable ExecutorService threads;
    private static @Nullable Job handOver;
    /** Not tried again in case. */
    private static final java.util.Set<RenderPipeline> failed = new java.util.HashSet<>();

    // Compiles that still read a cache's shader texts, and what to do once the last of them is through.
    private static final Map<PipelineCache, Integer> READING = new HashMap<>();
    private static final Map<PipelineCache, Runnable> AFTER_READING = new HashMap<>();

    private ShaderPrep() {
    }

    /** The pipeline, or null: not ready yet, it is being worked on. Render thread. */
    public static @Nullable CompiledRenderPipeline get(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        return get(pipeline, subpass, true);
    }

    /** Has it made ready without needing it yet, once nothing else is waited for. */
    public static void inCase(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
        if (!ON || failed.contains(pipeline)) return;
        Job job = JOBS.get(new PipelineCache.Key(pipeline, subpass));
        if (job == null ? JOBS.isEmpty() : job.done) get(pipeline, subpass, false);
    }

    private static @Nullable CompiledRenderPipeline get(RenderPipeline pipeline, RenderPassLayout.Subpass subpass, boolean needed) {
        PipelineCache cache = ON ? RenderSystemAccessor.vframegen$getCurrentPipelineCache() : null;
        if (cache == null) return needed ? RenderSystem.getCompiledPipeline(pipeline, subpass) : null;
        PipelineCache.Key key = new PipelineCache.Key(pipeline, subpass);
        PipelineCacheAccessor in = (PipelineCacheAccessor) cache;
        CompiledRenderPipeline ready = in.vframegen$cache().get(key);
        if (ready != null) return ready;
        Job job = JOBS.get(key);
        if (job != null && job.cache != cache) {
            LEFT.add(job);
            job = null;
        }
        if (job == null) {
            job = new Job(cache, pipeline.getLocation().toString());
            job.needed = needed;
            JOBS.put(key, job);
            start(job, pipeline, subpass, in);
            return null;
        }
        job.needed |= needed;
        if (!job.done) return null;
        JOBS.remove(key);
        ready = finish(job);
        if (ready != null) {
            cache.insert(key, ready);
            return ready;
        }
        failed.add(pipeline);
        // (It failed. Once more as the game does it, which says what is wrong.)
        return needed ? RenderSystem.getCompiledPipeline(pipeline, subpass) : null;
    }

    /** Whether something that is needed is not ready yet. Starts what was asked for. Render thread, every frame, before anything is drawn for it. */
    public static boolean busy() {
        if (JOBS.isEmpty() && LEFT.isEmpty()) return false;
        for (Runnable job : ASKED) threads.execute(job);
        ASKED.clear();
        PipelineCache cache = RenderSystemAccessor.vframegen$getCurrentPipelineCache();
        for (Iterator<Job> i = JOBS.values().iterator(); i.hasNext(); ) {
            Job job = i.next();
            if (job.cache == cache) continue;
            LEFT.add(job);
            i.remove();
        }
        for (Iterator<Job> i = LEFT.iterator(); i.hasNext(); ) {
            Job job = i.next();
            if (!job.done) continue;
            i.remove();
            CompiledRenderPipeline old = finish(job);
            if (old != null) old.close();
        }
        for (Job job : JOBS.values()) if (job.needed && !job.done) return true;
        return false;
    }

    private static @Nullable CompiledRenderPipeline finish(Job job) {
        handOver = job;
        try {
            return job.pending == null ? null : job.pending.finishCompile();
        } catch (RuntimeException e) {
            VFrameGen.LOGGER.warn("Could not get {} ready in the background", job.name, e);
            return null;
        } finally {
            handOver = null;
            MemoryUtil.memFree(job.binary);
            job.binary = null;
        }
    }

    private static void start(Job job, RenderPipeline pipeline, RenderPassLayout.Subpass subpass, PipelineCacheAccessor in) {
        if (threads == null) {
            // (Two: each takes a processor core all the while, and the game goes on beside them.)
            threads = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "VFrameGen shaders");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
            if ("OpenGL".equalsIgnoreCase(RenderSystem.getDevice().getDeviceInfo().backendName())) Linker.open();
        }
        synchronized (READING) {
            READING.merge(job.cache, 1, Integer::sum);
        }
        ASKED.add(() -> {
            COMPILING.set(job);
            try {
                job.pending = in.vframegen$builder().compilePipeline(pipeline, subpass, in.vframegen$source());
            } catch (RuntimeException | LinkageError e) {
                VFrameGen.LOGGER.warn("Could not compile {} in the background", job.name, e);
            } finally {
                COMPILING.remove();
                read(job.cache);
                if (job.sources == null || job.pending == null || !Linker.add(job)) job.done = true;
            }
        });
    }

    private static void read(PipelineCache cache) {
        Runnable after = null;
        synchronized (READING) {
            if (READING.merge(cache, -1, Integer::sum) == 0) {
                READING.remove(cache);
                after = AFTER_READING.remove(cache);
            }
        }
        if (after != null) after.run();
    }

    /** The game is done with a cache's shader texts: closed right away, or when no compile reads them any more. */
    public static void closeWhenRead(PipelineCache cache, Runnable close) {
        synchronized (READING) {
            if (READING.containsKey(cache)) {
                AFTER_READING.put(cache, close);
                return;
            }
        }
        close.run();
    }

    /** Before the graphics device goes: nothing may be compiling on it. */
    public static void shutdown() {
        if (threads == null) return;
        threads.shutdownNow();
        Linker.stop = true;
        try {
            if (!threads.awaitTermination(40, TimeUnit.SECONDS)) VFrameGen.LOGGER.warn("Shaders still compiling at shutdown");
            if (Linker.thread != null) Linker.thread.join(40_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** GlDeviceMixin: the shaders of the pipeline this thread is compiling, in the words the driver gets. */
    public static void sources(ShaderType type, String source) {
        Job job = COMPILING.get();
        if (job == null) return;
        if (job.sources == null) job.sources = new HashMap<>();
        job.sources.put(type, source);
    }

    /** GlPipelineRecompilerMixin: the finished program of the pipeline that is being finished, or 0. */
    public static int takeProgram() {
        Job job = handOver;
        if (job == null || job.binary == null) return 0;
        int program = GL20C.glCreateProgram();
        GL41C.glProgramBinary(program, job.binaryFormat, job.binary);
        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) != 0) return program;
        GL20C.glDeleteProgram(program);
        return 0;
    }

    /** OpenGL: the thread with the second context. */
    private static final class Linker {
        static volatile boolean stop;
        static @Nullable Thread thread;
        private static final LinkedBlockingQueue<Job> QUEUE = new LinkedBlockingQueue<>();

        /** Render thread. Without the second context all is as it was: the last part when it is first used. */
        static void open() {
            // (macOS lets only the main thread use a window's context.)
            if (org.lwjgl.system.Platform.get() == org.lwjgl.system.Platform.MACOSX) return;
            GLCapabilities can = GL.getCapabilities();
            if (can.glProgramBinary == 0L || can.glGetProgramBinary == 0L || can.glProgramParameteri == 0L
                    || GL20C.glGetInteger(GL41C.GL_NUM_PROGRAM_BINARY_FORMATS) < 1) return;
            long gameWindow = SDLVideo.SDL_GL_GetCurrentWindow(), gameContext = SDLVideo.SDL_GL_GetCurrentContext();
            if (gameWindow == 0L || gameContext == 0L) return;
            long window = 0L, context = 0L;
            try {
                SDLVideo.SDL_GL_SetAttribute(SDLVideo.SDL_GL_SHARE_WITH_CURRENT_CONTEXT, 0);
                window = SDLVideo.SDL_CreateWindow("VFrameGen shaders", 16, 16,
                        SDLVideo.SDL_WINDOW_OPENGL | SDLVideo.SDL_WINDOW_HIDDEN | SDLVideo.SDL_WINDOW_NOT_FOCUSABLE);
                if (window != 0L) context = SDLVideo.SDL_GL_CreateContext(window);
            } finally {
                SDLVideo.SDL_GL_MakeCurrent(gameWindow, gameContext);
            }
            if (context == 0L) {
                if (window != 0L) SDLVideo.SDL_DestroyWindow(window);
                VFrameGen.LOGGER.warn("No second OpenGL context: the game stands still while shaders get ready");
                return;
            }
            long w = window, c = context;
            thread = new Thread(() -> run(w, c), "VFrameGen shader linker");
            thread.setDaemon(true);
            thread.start();
        }

        static boolean add(Job job) {
            if (thread == null || !thread.isAlive() || stop) return false;
            QUEUE.add(job);
            return !(stop && QUEUE.remove(job)); // (it gave up in between)
        }

        private static void run(long window, long context) {
            List<Job> linking = new ArrayList<>();
            try {
                if (!SDLVideo.SDL_GL_MakeCurrent(window, context)) throw new IllegalStateException("could not use the second context");
                GLCapabilities can = GL.createCapabilities();
                boolean parallel = can.GL_KHR_parallel_shader_compile || can.GL_ARB_parallel_shader_compile;
                // (At the same time, as many as there are big ones. More would take the cores the game needs.)
                if (can.glMaxShaderCompilerThreadsKHR != 0L) KHRParallelShaderCompile.glMaxShaderCompilerThreadsKHR(3);
                while (!stop) {
                    Job next = linking.isEmpty() ? QUEUE.poll(1, TimeUnit.SECONDS) : QUEUE.poll(10, TimeUnit.MILLISECONDS);
                    if (next != null) {
                        next.linking = link(next);
                        linking.add(next);
                    }
                    for (Iterator<Job> i = linking.iterator(); i.hasNext(); ) {
                        Job job = i.next();
                        // (Asking for the result waits for it: not while others could be started.)
                        if (parallel && GL20C.glGetProgrami(job.linking, KHRParallelShaderCompile.GL_COMPLETION_STATUS_KHR) == 0) continue;
                        job.binary = binary(job);
                        GL20C.glDeleteProgram(job.linking);
                        i.remove();
                        job.done = true;
                    }
                }
            } catch (InterruptedException | RuntimeException | LinkageError e) {
                VFrameGen.LOGGER.warn("Could not get shaders ready in the second OpenGL context", e);
            } finally {
                stop = true;
                SDLVideo.SDL_GL_MakeCurrent(0L, 0L);
                GL.setCapabilities(null);
                // (Finished on the render thread then.)
                for (Job job : linking) job.done = true;
                for (Job job; (job = QUEUE.poll()) != null; ) job.done = true;
            }
        }

        private static @Nullable ByteBuffer binary(Job job) {
            if (GL20C.glGetProgrami(job.linking, GL20C.GL_LINK_STATUS) == 0) return null;
            int size = GL20C.glGetProgrami(job.linking, GL41C.GL_PROGRAM_BINARY_LENGTH);
            if (size <= 0) return null;
            ByteBuffer to = MemoryUtil.memAlloc(size);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer length = stack.callocInt(1), format = stack.callocInt(1);
                GL41C.glGetProgramBinary(job.linking, length, format, to);
                job.binaryFormat = format.get(0);
                return to.limit(length.get(0));
            }
        }

        private static int link(Job job) {
            int program = GL20C.glCreateProgram();
            GL41C.glProgramParameteri(program, GL41C.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL20C.GL_TRUE);
            for (Map.Entry<ShaderType, String> e : job.sources.entrySet()) {
                int shader = GL20C.glCreateShader(e.getKey() == ShaderType.VERTEX ? GL20C.GL_VERTEX_SHADER : GL20C.GL_FRAGMENT_SHADER);
                // (Ended by a zero instead of with a length, as the game does it: some AMD drivers read past it.)
                ByteBuffer text = MemoryUtil.memUTF8(e.getValue(), true);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    PointerBuffer pointer = stack.pointers(text);
                    GL20C.nglShaderSource(shader, 1, pointer.address0(), 0L);
                } finally {
                    MemoryUtil.memFree(text);
                }
                GL20C.glCompileShader(shader);
                GL20C.glAttachShader(program, shader);
                GL20C.glDeleteShader(shader); // (once the program is gone)
            }
            GL20C.glLinkProgram(program);
            return program;
        }
    }
}
