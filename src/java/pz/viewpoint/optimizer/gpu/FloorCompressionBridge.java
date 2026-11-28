package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL42;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * Bridges Viewpoint's FloorSlices & FloorBaker to GPU Compute BC7/BC3 compression.
 * Allocates GL_TEXTURE_2D_ARRAY storage as BC7 (GL_COMPRESSED_RGBA_BPTC_UNORM) or BC3 (DXT5),
 * and compresses baked 2D RGBA8 floor pages directly into compressed array layers on the GPU
 * with zero CPU readback (~4x lower FloorPages VRAM).
 */
public final class FloorCompressionBridge {

    private static final int GL_EXT_TEXTURE_MAX_ANISOTROPY = 0x84FE;
    private static final int GL_EXT_MAX_ANISOTROPY = 0x84FF;

    private static final Map<Object, Integer> SLICE_FMT = Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<Integer> TLS_PENDING_ARRAY_TEX = new ThreadLocal<>();

    private static volatile boolean refReady = false;
    private static Field fSize, fMips, fPerArray, fSurfaces;

    private static void ensureReflection(Object slicesObj) throws Exception {
        if (refReady) {
            return;
        }
        synchronized (FloorCompressionBridge.class) {
            if (refReady) {
                return;
            }
            Class<?> cls = slicesObj.getClass();
            fSize = cls.getDeclaredField("size"); fSize.setAccessible(true);
            fMips = cls.getDeclaredField("mips"); fMips.setAccessible(true);
            fPerArray = cls.getDeclaredField("perArray"); fPerArray.setAccessible(true);
            fSurfaces = cls.getDeclaredField("surfaces"); fSurfaces.setAccessible(true);
            refReady = true;
        }
    }

    public static boolean tryEnterMake(Object floorSlicesObj) {
        if (floorSlicesObj == null || !OptimizerConfig.floorCompressionEnabled || !GpuBcCompressor.isReady()) {
            return false;
        }
        int prevArrayTex = -1;
        int newTex = 0;
        try {
            ensureReflection(floorSlicesObj);
            int size = fSize.getInt(floorSlicesObj);
            int mips = fMips.getInt(floorSlicesObj);
            int perArray = fPerArray.getInt(floorSlicesObj);
            boolean surfaces = fSurfaces.getBoolean(floorSlicesObj);

            int mode = GpuBcCompressor.activeMode();
            // In BC3 fallback mode, keep PBR surface arrays RGBA8 so multi-channel roughness/relief stay exact
            if (surfaces && mode == GpuBcCompressor.MODE_BC3) {
                return false;
            }
            if (size < 64 || (size & 3) != 0) {
                return false;
            }

            int glFmt = GpuBcCompressor.activeGlFormat();
            prevArrayTex = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
            newTex = GL11.glGenTextures();
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, newTex);
            GL42.glTexStorage3D(GL30.GL_TEXTURE_2D_ARRAY, mips, glFmt, size, size, perArray);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL12.GL_TEXTURE_MAX_LEVEL, mips - 1);
            if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic) {
                float maxAniso = GL11.glGetFloat(GL_EXT_MAX_ANISOTROPY);
                GL11.glTexParameterf(GL30.GL_TEXTURE_2D_ARRAY, GL_EXT_TEXTURE_MAX_ANISOTROPY, Math.min(16.0F, maxAniso));
            }
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArrayTex);
            prevArrayTex = -1;

            SLICE_FMT.put(floorSlicesObj, glFmt);
            TLS_PENDING_ARRAY_TEX.set(newTex);
            return true;
        } catch (Throwable t) {
            if (newTex != 0) {
                try { GL11.glDeleteTextures(newTex); } catch (Throwable ignored) {}
            }
            if (prevArrayTex != -1) {
                try { GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArrayTex); } catch (Throwable ignored) {}
            }
            return false;
        }
    }

    public static int exitMake(int vanillaTex) {
        Integer pending = TLS_PENDING_ARRAY_TEX.get();
        if (pending != null) {
            TLS_PENDING_ARRAY_TEX.remove();
            return pending;
        }
        return vanillaTex;
    }

    public static long adjustSliceBytes(Object floorSlicesObj, long vanillaBytes) {
        if (floorSlicesObj == null) {
            return vanillaBytes;
        }
        boolean active = SLICE_FMT.containsKey(floorSlicesObj)
            || (OptimizerConfig.floorCompressionEnabled && OptimizerConfig.getEffectiveTexFormat() != GlBackend.FMT_RGBA8);
        if (!active) {
            return vanillaBytes;
        }
        try {
            ensureReflection(floorSlicesObj);
            int size = fSize.getInt(floorSlicesObj);
            int mips = fMips.getInt(floorSlicesObj);
            boolean surfaces = fSurfaces.getBoolean(floorSlicesObj);
            if (surfaces && GpuBcCompressor.activeMode() == GpuBcCompressor.MODE_BC3 && !SLICE_FMT.containsKey(floorSlicesObj)) {
                return vanillaBytes;
            }
            if (size < 64 || (size & 3) != 0) {
                return vanillaBytes;
            }
            long compressed = GpuBcCompressor.computeCompressedMipChainBytes(size, size, mips);
            return surfaces ? (compressed * 2L) : compressed;
        } catch (Throwable ignored) {
            return vanillaBytes;
        }
    }

    public static boolean copyCompressed(int srcTex2D, int dstArrayTex, Object floorSlicesObj, int sliceIdx) {
        if (floorSlicesObj == null || srcTex2D == 0 || dstArrayTex == 0) {
            return false;
        }
        Integer glFmt = SLICE_FMT.get(floorSlicesObj);
        if (glFmt == null) {
            return false; // Allocated as vanilla RGBA8; let vanilla glCopyImageSubData run
        }
        try {
            ensureReflection(floorSlicesObj);
            int size = fSize.getInt(floorSlicesObj);
            int mips = fMips.getInt(floorSlicesObj);
            int layer = sliceIdx % 32;
            int mode = (glFmt == GlBackend.GL_COMPRESSED_RGBA_BPTC_UNORM)
                ? GpuBcCompressor.MODE_BC7
                : GpuBcCompressor.MODE_BC3;

            long compBytes = GpuBcCompressor.compress2DToArrayLayer(
                srcTex2D, dstArrayTex, layer, size, size, mips, glFmt, mode
            );
            if (compBytes > 0L) {
                long rawBytes = 0L;
                for (int m = 0; m < mips; m++) {
                    long d = Math.max(1, size >> m);
                    rawBytes += d * d * 4L;
                }
                GpuBcCompressor.recordFloorCompressed(rawBytes, compBytes);
                return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private FloorCompressionBridge() {}
}
