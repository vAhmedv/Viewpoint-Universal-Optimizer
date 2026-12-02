package pz.viewpoint.optimizer.gpu;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GL45;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

/**
 * Unified OpenGL 4.5 Direct State Access backend with automatic OpenGL 4.3/4.4 safe fallback
 * (restoring previous buffer/texture bindings cleanly) plus GPU extension capability detection.
 */
public final class GlBackend {

    public static final int FMT_BC7 = 1;
    public static final int FMT_BC3 = 2;
    public static final int FMT_RGBA8 = 3;

    public static final int GL_COMPRESSED_RGBA_BPTC_UNORM = 0x8E8C;
    public static final int GL_COMPRESSED_RGBA_S3TC_DXT5_EXT = 0x83F3;
    public static final int GL_RGBA8 = 0x8058;
    private static final int GL_COPY_READ_BUFFER_BINDING = 0x8F36;
    private static final int GL_COPY_WRITE_BUFFER_BINDING = 0x8F37;

    public static volatile boolean initialized = false;
    public static volatile boolean dsaSupported = false;
    public static volatile boolean bufferStorageSupported = false;
    public static volatile boolean texStorageSupported = false;
    public static volatile boolean bptcSupported = false;
    public static volatile boolean s3tcSupported = false;
    public static volatile boolean computeSupported = true;
    public static volatile boolean amdGpu = false;
    public static volatile String glRenderer = "Unknown";
    public static volatile String glVendor = "Unknown";
    public static volatile String glVersion = "Unknown";

    public static boolean detectAmd(String vendor, String renderer) {
        String v = (vendor != null) ? vendor.toLowerCase(java.util.Locale.ROOT) : "";
        String r = (renderer != null) ? renderer.toLowerCase(java.util.Locale.ROOT) : "";
        return v.contains("amd")
            || v.contains("ati ")
            || v.contains("ati technologies")
            || v.equals("ati")
            || r.contains("radeon")
            || r.contains("amd ")
            || r.contains("radv")
            || r.contains("vangogh")
            || r.contains("custom gpu 0405")
            || r.contains("custom gpu 0932");
    }

    public static boolean isAmdGpu() {
        return amdGpu;
    }

    public static void probeOnGlThread() {
        if (initialized) {
            return;
        }
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps == null) {
                return;
            }
            dsaSupported = caps.OpenGL45 || caps.GL_ARB_direct_state_access;
            bufferStorageSupported = caps.OpenGL44 || caps.GL_ARB_buffer_storage || dsaSupported;
            texStorageSupported = caps.OpenGL42 || caps.GL_ARB_texture_storage || dsaSupported;
            bptcSupported = caps.GL_ARB_texture_compression_bptc || caps.OpenGL42;
            s3tcSupported = caps.GL_EXT_texture_compression_s3tc;
            computeSupported = caps.OpenGL43 || caps.GL_ARB_compute_shader;
            String r = GL11.glGetString(GL11.GL_RENDERER);
            String v = GL11.glGetString(GL11.GL_VENDOR);
            String ver = GL11.glGetString(GL11.GL_VERSION);
            if (r != null && !r.isEmpty()) glRenderer = r;
            if (v != null && !v.isEmpty()) glVendor = v;
            if (ver != null && !ver.isEmpty()) glVersion = ver;
            amdGpu = detectAmd(glVendor, glRenderer);
            initialized = true;
        } catch (Throwable t) {
            // No current OpenGL context yet; leave initialized = false so GL thread retries cleanly.
        }
    }

    /**
     * Resolves active texture storage/encode format from user preference + detected GL capabilities.
     * userMode: 0 = Auto (BC7->BC3->RGBA8), 1 = Fast BC3 (BC3->RGBA8), 2 = Off (RGBA8)
     */
    public static int resolveEffectiveTexFormat(int userMode) {
        if (userMode == 2) {
            return FMT_RGBA8;
        }
        if (!initialized) {
            // Before GL probe, prefer BC7 unless explicitly Fast BC3
            return (userMode == 1) ? FMT_BC3 : FMT_BC7;
        }
        if (userMode == 1) {
            return s3tcSupported ? FMT_BC3 : FMT_RGBA8;
        }
        if (bptcSupported) {
            return FMT_BC7;
        }
        if (s3tcSupported) {
            return FMT_BC3;
        }
        return FMT_RGBA8;
    }

    public static int glInternalFormat(int fmt) {
        return switch (fmt) {
            case FMT_BC7 -> GL_COMPRESSED_RGBA_BPTC_UNORM;
            case FMT_BC3 -> GL_COMPRESSED_RGBA_S3TC_DXT5_EXT;
            default -> GL_RGBA8;
        };
    }

    public static String formatName(int fmt) {
        return switch (fmt) {
            case FMT_BC7 -> "BC7";
            case FMT_BC3 -> "BC3";
            default -> "RGBA8";
        };
    }

    public static int createBufferStorage(long byteSize, int flags) {
        if (dsaSupported) {
            int buf = GL45.glCreateBuffers();
            GL45.glNamedBufferStorage(buf, byteSize, flags);
            return buf;
        }
        int prev = GL11.glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);
        int buf = GL15.glGenBuffers();
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, buf);
        if (bufferStorageSupported) {
            GL44.glBufferStorage(GL31.GL_COPY_WRITE_BUFFER, byteSize, flags);
        } else {
            GL15.glBufferData(GL31.GL_COPY_WRITE_BUFFER, byteSize, GL15.GL_STATIC_DRAW);
        }
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, prev);
        return buf;
    }

    public static void bufferSubData(int bufferId, long byteOffset, long byteLen, long dataAddr) {
        if (byteLen <= 0L) return;
        if (dsaSupported) {
            GL45C.nglNamedBufferSubData(bufferId, byteOffset, byteLen, dataAddr);
            return;
        }
        int prev = GL11.glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, bufferId);
        GL15.nglBufferSubData(GL31.GL_COPY_WRITE_BUFFER, byteOffset, byteLen, dataAddr);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, prev);
    }

    public static void copyBufferSubData(int srcBuf, int dstBuf, long srcOff, long dstOff, long byteLen) {
        if (byteLen <= 0L) return;
        if (dsaSupported) {
            GL45.glCopyNamedBufferSubData(srcBuf, dstBuf, srcOff, dstOff, byteLen);
            return;
        }
        int prevR = GL11.glGetInteger(GL_COPY_READ_BUFFER_BINDING);
        int prevW = GL11.glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, srcBuf);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, dstBuf);
        GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, srcOff, dstOff, byteLen);
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, prevR);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, prevW);
    }

    public static int createTexture2DStorage(int levels, int internalFormat, int width, int height) {
        if (dsaSupported) {
            int tex = GL45.glCreateTextures(GL11.GL_TEXTURE_2D);
            GL45.glTextureStorage2D(tex, levels, internalFormat, width, height);
            GL45.glTextureParameteri(tex, GL12.GL_TEXTURE_MAX_LEVEL, levels - 1);
            return tex;
        }
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        if (texStorageSupported) {
            GL42.glTexStorage2D(GL11.GL_TEXTURE_2D, levels, internalFormat, width, height);
        } else {
            for (int m = 0; m < levels; m++) {
                int mw = Math.max(1, width >> m);
                int mh = Math.max(1, height >> m);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, m, internalFormat, mw, mh, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            }
        }
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, levels - 1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
        return tex;
    }

    public static void compressedTexSubImage2D(
        int texId, int level, int x, int y, int w, int h,
        int internalFormat, int byteLen, long dataAddr
    ) {
        if (dsaSupported) {
            GL45C.nglCompressedTextureSubImage2D(texId, level, x, y, w, h, internalFormat, byteLen, dataAddr);
            return;
        }
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL13.nglCompressedTexSubImage2D(GL11.GL_TEXTURE_2D, level, x, y, w, h, internalFormat, byteLen, dataAddr);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
    }

    public static void texSubImage2DRgba(
        int texId, int level, int x, int y, int w, int h, ByteBuffer data
    ) {
        if (dsaSupported) {
            GL45.glTextureSubImage2D(texId, level, x, y, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, data);
            return;
        }
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, level, x, y, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, data);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
    }

    public static int queryDriverTotalVramMiB() {
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps != null && caps.GL_NVX_gpu_memory_info) {
                int kib = GL11.glGetInteger(0x9047); // GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX
                if (kib > 0) return kib / 1024;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    public static int queryDriverFreeVramMiB() {
        try {
            GLCapabilities caps = GL.getCapabilities();
            if (caps != null) {
                if (caps.GL_NVX_gpu_memory_info) {
                    int kib = GL11.glGetInteger(0x9049); // GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX
                    if (kib > 0) return kib / 1024;
                } else if (caps.GL_ATI_meminfo) {
                    IntBuffer ib = NativeScratchPool.int4();
                    GL11.glGetIntegerv(0x87FC, ib); // TEXTURE_FREE_MEMORY_ATI
                    int kib = ib.get(0);
                    if (kib > 0) return kib / 1024;
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private GlBackend() {}
}
