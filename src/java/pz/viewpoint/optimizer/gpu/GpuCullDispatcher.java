package pz.viewpoint.optimizer.gpu;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.FrameTimeTelemetry;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.UniversalHooks;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import viewpoint.core.View;
import viewpoint.platform.GlProgram;

/**
 * Zero-stall OpenGL 4.3 Compute Culling, Shadow Frustum Culling, Sub-Pixel Micro-Prop Culling,
 * and 3-Tier Solid LOD dispatcher covering ALL Viewpoint 3D model packs.
 */
public final class GpuCullDispatcher {

    private static final int GL_COMPUTE_SHADER = 0x91B9;
    private static final int GL_COMPILE_STATUS = 0x8B81;
    private static final int GL_LINK_STATUS = 0x8B82;
    private static final int VALIDATE_PASSES = 3;

    private static final byte PASS_CAMERA = 0;
    private static final byte PASS_SHADOW = 1;
    private static final byte PASS_OUTLINE = 2;

    private static boolean compileAttempted = false;
    private static boolean computeReady = false;
    private static int computeProgram = 0;
    private static int verifiedDispatches = 0;
    private static final AtomicBoolean loggedFirstDispatch = new AtomicBoolean(false);
    private static final AtomicBoolean glReadyNotified = new AtomicBoolean(false);

    // Cached uniform locations
    private static int uPlantSlotsLoc = -1;
    private static int uMeshRecordsLoc = -1;
    private static int uRunsIntOffsetLoc = -1;
    private static int uCmdsIntOffsetLoc = -1;
    private static int uTotalCommandsLoc = -1;
    private static int uLodTableSizeLoc = -1;
    private static int uFrustumLoc = -1;
    private static int uEyeLoc = -1;
    private static int uLod0DistLoc = -1;
    private static int uLod1DistLoc = -1;
    private static int uIsShadowPassLoc = -1;
    private static int uShadowCullEnabledLoc = -1;
    private static int uShadowMinSizeLoc = -1;
    private static int uShadowMaxDistLoc = -1;
    private static int uHasFrustumLoc = -1;
    private static int uIsOutlinePassLoc = -1;
    private static int uSubPixelCullRatioLoc = -1;

    private static final IdentityHashMap<Object, Matrix4f> VP_BY_PROGRAM = new IdentityHashMap<>(16);
    private static final IdentityHashMap<Object, Byte> PASS_KIND = new IdentityHashMap<>(16);
    private static final float[] CAMERA_EYE = new float[3];
    private static boolean hasCameraEye = false;
    private static FloatBuffer frustumUploadBuf = null;

    // Smooth per-frame uniform lerp pacing
    private static long lastSmoothStepNanos = 0L;

    // Cached MethodHandles for zero-boxing hot-path access
    private static boolean reflectionReady = false;
    private static MethodHandle mhProgName;
    private static MethodHandle mhBucketCount, mhBuckets, mhBucketMeshCount;
    private static MethodHandle mhFrameStreamBuffer, mhArenaBindForModels;

    public static void onUniformMatrix(Object progObj, String name, Matrix4f mat) {
        if (progObj == null || mat == null || !"uViewProjection".equals(name)) {
            return;
        }
        Matrix4f cached = VP_BY_PROGRAM.get(progObj);
        if (cached == null) {
            cached = new Matrix4f();
            VP_BY_PROGRAM.put(progObj, cached);
        }
        cached.set(mat);
    }

    public static void onUniformVec3(Object progObj, String name, float x, float y, float z) {
        if (progObj == null || !"uEye".equals(name)) {
            return;
        }
        if (getProgramPassKind(progObj) == PASS_SHADOW) {
            return;
        }
        CAMERA_EYE[0] = x;
        CAMERA_EYE[1] = y;
        CAMERA_EYE[2] = z;
        hasCameraEye = true;
    }

    private static byte getProgramPassKind(Object progObj) {
        if (progObj == null) return PASS_CAMERA;
        Byte cached = PASS_KIND.get(progObj);
        if (cached != null) {
            return cached;
        }
        byte kind = PASS_CAMERA;
        try {
            ensureReflection();
            String name = (String) mhProgName.invokeExact((Object) progObj);
            if (name != null) {
                if (name.contains("shadow")) {
                    kind = PASS_SHADOW;
                } else if (name.contains("outline") || name.contains("mask")) {
                    kind = PASS_OUTLINE;
                }
            }
        } catch (Throwable ignored) {}
        PASS_KIND.put(progObj, kind);
        return kind;
    }

    public static boolean isShadowProgram(Object progObj) {
        return getProgramPassKind(progObj) == PASS_SHADOW;
    }

    public static boolean isOutlineProgram(Object progObj) {
        return getProgramPassKind(progObj) == PASS_OUTLINE;
    }

    public static float resolveEffectiveLod0(float configuredLod0, boolean vpFirstPersonEnabled) {
        return vpFirstPersonEnabled ? configuredLod0 : Math.max(configuredLod0, 160.0f);
    }

    public static float resolveEffectiveLod1(float configuredLod1, boolean vpFirstPersonEnabled) {
        return vpFirstPersonEnabled ? configuredLod1 : Math.max(configuredLod1, 220.0f);
    }

    public static float resolveEffectiveSubPixelRatio(boolean subPixelEnabled, float configuredRatio, boolean vpFirstPersonEnabled) {
        return (subPixelEnabled && vpFirstPersonEnabled) ? configuredRatio : 0.0f;
    }

    public static boolean resolveEffectiveShadowCullEnabled(boolean configuredShadowCull, boolean vpFirstPersonEnabled) {
        return configuredShadowCull && vpFirstPersonEnabled;
    }

    private static boolean isViewFirstPersonEnabled() {
        try {
            return View.enabled;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void onMultiDraw(GlProgram program, int runsBuf, long runsByteOffset, long cmdsByteOffset, boolean isShadowPass) {
        onMultiDraw(program, runsBuf, runsByteOffset, cmdsByteOffset, isShadowPass, false);
    }

    @SuppressWarnings("unchecked")
    public static void onMultiDraw(GlProgram program, int runsBuf, long runsByteOffset, long cmdsByteOffset, boolean isShadowPass, boolean isOutlinePass) {
        if (glReadyNotified.compareAndSet(false, true)) {
            UniversalHooks.onGlContextReady();
        }
        DrsTargetPool.flushPendingEvictOnGlThread();
        long now = System.nanoTime();
        if (now - lastSmoothStepNanos >= 8_000_000L) {
            lastSmoothStepNanos = now;
            BottleneckGovernor.stepSmoothUniforms();
        }

        if (!OptimizerConfig.gpuComputeEnabled || !GlBackend.computeSupported || GpuLodTable.ssbo() == 0) {
            return;
        }
        try {
            ensureReflection();
            int bucketCount = (int) mhBucketCount.invokeExact();
            if (bucketCount <= 0) {
                return;
            }
            ArrayList<Object> buckets = (ArrayList<Object>) (ArrayList<?>) mhBuckets.invokeExact();
            int totalCommands = 0;
            for (int i = 0; i < bucketCount; i++) {
                totalCommands += (int) mhBucketMeshCount.invokeExact(buckets.get(i));
            }
            if (totalCommands <= 0) {
                return;
            }

            Matrix4f vp = VP_BY_PROGRAM.get(program);
            if (!isShadowPass && vp == null) {
                return;
            }
            if (!hasCameraEye) {
                return;
            }

            if (verifiedDispatches < VALIDATE_PASSES) {
                while (GL11.glGetError() != GL11.GL_NO_ERROR) {}
            }

            if (!ensureComputeProgram()) {
                return;
            }

            long cullT0 = System.nanoTime();
            int cmdsBuf = (int) mhFrameStreamBuffer.invokeExact();
            int prevProg = (program != null) ? program.id() : 0;

            mhArenaBindForModels.invokeExact(89, 48);

            GL20.glUseProgram(computeProgram);
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, runsBuf);
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, GpuLodTable.ssbo());
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, cmdsBuf);

            GL43C.glUniform1ui(uRunsIntOffsetLoc, (int) (runsByteOffset >>> 2));
            GL43C.glUniform1ui(uCmdsIntOffsetLoc, (int) (cmdsByteOffset >>> 2));
            GL43C.glUniform1ui(uTotalCommandsLoc, totalCommands);
            GL43C.glUniform1ui(uLodTableSizeLoc, GpuLodTable.capacity());

            if (vp != null) {
                extractFrustumPlanes(vp);
                GL20.glUniform4fv(uFrustumLoc, frustumUploadBuf);
                GL20.glUniform1i(uHasFrustumLoc, 1);
            } else {
                GL20.glUniform1i(uHasFrustumLoc, 0);
            }
            boolean vpFirstPerson = isViewFirstPersonEnabled();
            GL20.glUniform3f(uEyeLoc, CAMERA_EYE[0], CAMERA_EYE[1], CAMERA_EYE[2]);
            GL20.glUniform1f(uLod0DistLoc, resolveEffectiveLod0(OptimizerConfig.lod0Distance, vpFirstPerson));
            GL20.glUniform1f(uLod1DistLoc, resolveEffectiveLod1(OptimizerConfig.lod1Distance, vpFirstPerson));
            GL20.glUniform1i(uIsShadowPassLoc, isShadowPass ? 1 : 0);
            GL20.glUniform1i(uShadowCullEnabledLoc, resolveEffectiveShadowCullEnabled(OptimizerConfig.shadowCullingEnabled, vpFirstPerson) ? 1 : 0);
            GL20.glUniform1f(uShadowMinSizeLoc, OptimizerConfig.shadowMinPropSize);
            GL20.glUniform1f(uShadowMaxDistLoc, OptimizerConfig.shadowMaxDistance);
            GL20.glUniform1i(uIsOutlinePassLoc, (isOutlinePass || getProgramPassKind(program) == PASS_OUTLINE) ? 1 : 0);
            GL20.glUniform1f(
                uSubPixelCullRatioLoc,
                resolveEffectiveSubPixelRatio(OptimizerConfig.subPixelCullingEnabled, OptimizerConfig.subPixelCullRatio, vpFirstPerson)
            );

            int groups = (totalCommands + 63) / 64;
            GL43C.glDispatchCompute(groups, 1, 1);
            GL42C.glMemoryBarrier(GL43.GL_COMMAND_BARRIER_BIT);

            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, 0);
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, 0);
            GL20.glUseProgram(prevProg);
            FrameTimeTelemetry.recordCullCpuNanos(System.nanoTime() - cullT0);

            if (verifiedDispatches < VALIDATE_PASSES) {
                int err = GL11.glGetError();
                if (err != GL11.GL_NO_ERROR) {
                    System.err.println("[PZViewpointOptimizer] GL error 0x" + Integer.toHexString(err) + " in GPU Compute culling; disabling compute fallback.");
                    OptimizerConfig.gpuComputeEnabled = false;
                } else {
                    verifiedDispatches++;
                    if (loggedFirstDispatch.compareAndSet(false, true)) {
                        System.out.println("[PZViewpointOptimizer] Universal GPU Compute Culling active (commands=" + totalCommands + ", groups=" + groups + ")");
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Exception in GPU Compute culling: " + t);
            OptimizerConfig.gpuComputeEnabled = false;
        }
    }

    private static void extractFrustumPlanes(Matrix4f m) {
        if (frustumUploadBuf == null) {
            frustumUploadBuf = MemoryUtil.memAllocFloat(24);
        }
        frustumUploadBuf.clear();

        putNormalizedPlane(m.m03() + m.m00(), m.m13() + m.m10(), m.m23() + m.m20(), m.m33() + m.m30());
        putNormalizedPlane(m.m03() - m.m00(), m.m13() - m.m10(), m.m23() - m.m20(), m.m33() - m.m30());
        putNormalizedPlane(m.m03() + m.m01(), m.m13() + m.m11(), m.m23() + m.m21(), m.m33() + m.m31());
        putNormalizedPlane(m.m03() - m.m01(), m.m13() - m.m11(), m.m23() - m.m21(), m.m33() - m.m31());
        putNormalizedPlane(m.m03() + m.m02(), m.m13() + m.m12(), m.m23() + m.m22(), m.m33() + m.m32());
        putNormalizedPlane(m.m03() - m.m02(), m.m13() - m.m12(), m.m23() - m.m22(), m.m33() - m.m32());

        frustumUploadBuf.flip();
    }

    private static void putNormalizedPlane(float a, float b, float c, float d) {
        float len = (float) Math.sqrt(a * a + b * b + c * c);
        if (len > 1e-6f) {
            float inv = 1.0f / len;
            frustumUploadBuf.put(a * inv).put(b * inv).put(c * inv).put(d * inv);
        } else {
            frustumUploadBuf.put(a).put(b).put(c).put(d);
        }
    }

    private static boolean ensureComputeProgram() {
        if (compileAttempted) {
            return computeReady;
        }
        compileAttempted = true;
        try {
            String src;
            try (InputStream is = GpuCullDispatcher.class.getResourceAsStream("/shaders/pack_cull.comp")) {
                if (is == null) {
                    OptimizerConfig.gpuComputeEnabled = false;
                    return false;
                }
                src = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            int cs = GL20.glCreateShader(GL_COMPUTE_SHADER);
            GL20.glShaderSource(cs, src);
            GL20.glCompileShader(cs);
            if (GL20.glGetShaderi(cs, GL_COMPILE_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] pack_cull.comp compile error:\n" + GL20.glGetShaderInfoLog(cs));
                GL20.glDeleteShader(cs);
                OptimizerConfig.gpuComputeEnabled = false;
                return false;
            }

            int prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, cs);
            GL20.glLinkProgram(prog);
            GL20.glDeleteShader(cs);

            if (GL20.glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] pack_cull.comp link error:\n" + GL20.glGetProgramInfoLog(prog));
                GL20.glDeleteProgram(prog);
                OptimizerConfig.gpuComputeEnabled = false;
                return false;
            }

            computeProgram = prog;
            uPlantSlotsLoc = GL20.glGetUniformLocation(prog, "uPlantSlots");
            uMeshRecordsLoc = GL20.glGetUniformLocation(prog, "uMeshRecords");
            uRunsIntOffsetLoc = GL20.glGetUniformLocation(prog, "uRunsIntOffset");
            uCmdsIntOffsetLoc = GL20.glGetUniformLocation(prog, "uCmdsIntOffset");
            uTotalCommandsLoc = GL20.glGetUniformLocation(prog, "uTotalCommands");
            uLodTableSizeLoc = GL20.glGetUniformLocation(prog, "uLodTableSize");
            uFrustumLoc = GL20.glGetUniformLocation(prog, "uFrustum");
            uEyeLoc = GL20.glGetUniformLocation(prog, "uEye");
            uLod0DistLoc = GL20.glGetUniformLocation(prog, "uLod0Dist");
            uLod1DistLoc = GL20.glGetUniformLocation(prog, "uLod1Dist");
            uIsShadowPassLoc = GL20.glGetUniformLocation(prog, "uIsShadowPass");
            uShadowCullEnabledLoc = GL20.glGetUniformLocation(prog, "uShadowCullEnabled");
            uShadowMinSizeLoc = GL20.glGetUniformLocation(prog, "uShadowMinSize");
            uShadowMaxDistLoc = GL20.glGetUniformLocation(prog, "uShadowMaxDist");
            uHasFrustumLoc = GL20.glGetUniformLocation(prog, "uHasFrustum");
            uIsOutlinePassLoc = GL20.glGetUniformLocation(prog, "uIsOutlinePass");
            uSubPixelCullRatioLoc = GL20.glGetUniformLocation(prog, "uSubPixelCullRatio");

            GL20.glUseProgram(prog);
            GL20.glUniform1i(uPlantSlotsLoc, 48);
            GL20.glUniform1i(uMeshRecordsLoc, 89);
            GL20.glUseProgram(0);

            while (GL11.glGetError() != GL11.GL_NO_ERROR) {}
            computeReady = true;
            System.out.println("[PZViewpointOptimizer] Universal OpenGL 4.3 Compute Culling shader linked (program=" + prog + ")");
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed to initialize compute shader: " + t);
            OptimizerConfig.gpuComputeEnabled = false;
            return false;
        }
    }

    private static void ensureReflection() throws Exception {
        if (reflectionReady) return;
        MethodHandles.Lookup lookup = MethodHandles.lookup();

        Field fProgName = GlProgram.class.getDeclaredField("name");
        fProgName.setAccessible(true);
        mhProgName = lookup.unreflectGetter(fProgName).asType(MethodType.methodType(String.class, Object.class));

        Class<?> packDrawsCls = Class.forName("viewpoint.render.PackDraws");
        Field fBucketCount = packDrawsCls.getDeclaredField("bucketCount");
        fBucketCount.setAccessible(true);
        mhBucketCount = lookup.unreflectGetter(fBucketCount).asType(MethodType.methodType(int.class));

        Field fBuckets = packDrawsCls.getDeclaredField("buckets");
        fBuckets.setAccessible(true);
        mhBuckets = lookup.unreflectGetter(fBuckets).asType(MethodType.methodType(ArrayList.class));

        Class<?> bucketCls = Class.forName("viewpoint.render.PackDraws$Bucket");
        Field fBucketMeshCount = bucketCls.getDeclaredField("count");
        fBucketMeshCount.setAccessible(true);
        mhBucketMeshCount = lookup.unreflectGetter(fBucketMeshCount).asType(MethodType.methodType(int.class, Object.class));

        Class<?> frameStreamCls = Class.forName("viewpoint.render.FrameStream");
        Method mFrameStreamBuffer = frameStreamCls.getDeclaredMethod("buffer");
        mFrameStreamBuffer.setAccessible(true);
        mhFrameStreamBuffer = lookup.unreflect(mFrameStreamBuffer).asType(MethodType.methodType(int.class));

        Class<?> meshArenaCls = Class.forName("viewpoint.render.MeshArena");
        Method mArenaBindForModels = meshArenaCls.getDeclaredMethod("bindForModels", int.class, int.class);
        mArenaBindForModels.setAccessible(true);
        mhArenaBindForModels = lookup.unreflect(mArenaBindForModels).asType(MethodType.methodType(void.class, int.class, int.class));

        reflectionReady = true;
    }

    private GpuCullDispatcher() {}
}
