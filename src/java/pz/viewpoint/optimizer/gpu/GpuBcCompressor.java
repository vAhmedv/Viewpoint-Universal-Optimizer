package pz.viewpoint.optimizer.gpu;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * Shared OpenGL 4.3 Compute Shader BC7 Mode-6 / BC3 (DXT5) GPU compressor.
 * Compresses large 2D sprite/tileset atlases and Viewpoint baked floor slices directly on the GPU
 * (zero CPU encoding overhead and zero GPU-to-CPU readbacks), preserving exact GL state bindings.
 */
public final class GpuBcCompressor {

    private static final int GL_COMPUTE_SHADER = 0x91B9;
    private static final int GL_COMPILE_STATUS = 0x8B81;
    private static final int GL_LINK_STATUS = 0x8B82;
    private static final int GL_PIXEL_BUFFER_BARRIER_BIT = 0x00000080;
    private static final int GL_SHADER_STORAGE_BARRIER_BIT = 0x00002000;

    public static final int MODE_BC7 = 0;
    public static final int MODE_BC3 = 1;

    private static boolean compileAttempted = false;
    private static boolean computeReady = false;
    private static int programId = 0;

    private static boolean mipCompileAttempted = false;
    private static boolean mipComputeReady = false;
    private static int mipProgramId = 0;
    private static int uMipPassLoc = -1;
    private static int uMipDstWLoc = -1;
    private static int uMipDstHLoc = -1;
    private static int uMipSrcWLoc = -1;
    private static int uMipSrcHLoc = -1;
    private static final AtomicInteger gpuMipsGenerated = new AtomicInteger();

    private static int uSrcTexLoc = -1;
    private static int uMipLevelLoc = -1;
    private static int uWidthLoc = -1;
    private static int uHeightLoc = -1;
    private static int uBlocksXLoc = -1;
    private static int uBlocksYLoc = -1;
    private static int uModeLoc = -1;

    private static int scratchSsbo = 0;
    private static long scratchSsboBytes = 0L;
    private static int scratchTex2D = 0;
    private static int scratchTexW = 0;
    private static int scratchTexH = 0;
    private static int scratchTexMips = 0;

    // Telemetry counters
    private static final AtomicInteger atlasCount = new AtomicInteger();
    private static final AtomicLong atlasRawBytes = new AtomicLong();
    private static final AtomicLong atlasCompBytes = new AtomicLong();
    private static final AtomicInteger floorBakesCompressed = new AtomicInteger();
    private static final AtomicLong floorRawBytes = new AtomicLong();
    private static final AtomicLong floorCompBytes = new AtomicLong();

    public static boolean isReady() {
        GlBackend.probeOnGlThread();
        if (!GlBackend.computeSupported) {
            return false;
        }
        if (OptimizerConfig.getEffectiveTexFormat() == GlBackend.FMT_RGBA8) {
            return false;
        }
        return ensureProgram();
    }

    public static boolean isMipComputeReady() {
        GlBackend.probeOnGlThread();
        if (!GlBackend.computeSupported) {
            return false;
        }
        return ensureMipProgram();
    }

    public static int getGpuMipsGenerated() {
        return gpuMipsGenerated.get();
    }

    public static int activeGlFormat() {
        return GlBackend.glInternalFormat(OptimizerConfig.getEffectiveTexFormat());
    }

    public static int activeMode() {
        return (OptimizerConfig.getEffectiveTexFormat() == GlBackend.FMT_BC3) ? MODE_BC3 : MODE_BC7;
    }

    public static long computeCompressedMipChainBytes(int w, int h, int mipLevels) {
        long total = 0L;
        for (int m = 0; m < mipLevels; m++) {
            int mw = Math.max(1, w >> m);
            int mh = Math.max(1, h >> m);
            int bx = Math.max(1, (mw + 3) >> 2);
            int by = Math.max(1, (mh + 3) >> 2);
            total += (long) bx * (long) by * 16L;
        }
        return total;
    }

    public static void recordAtlasCompressed(long rawBytes, long compBytes) {
        atlasCount.incrementAndGet();
        atlasRawBytes.addAndGet(Math.max(0L, rawBytes));
        atlasCompBytes.addAndGet(Math.max(0L, compBytes));
    }

    public static void recordFloorCompressed(long rawBytes, long compBytes) {
        floorBakesCompressed.incrementAndGet();
        floorRawBytes.addAndGet(Math.max(0L, rawBytes));
        floorCompBytes.addAndGet(Math.max(0L, compBytes));
    }

    public static String telemetrySummary() {
        int aCnt = atlasCount.get();
        long aSavedMiB = Math.max(0L, atlasRawBytes.get() - atlasCompBytes.get()) >> 20;
        int fCnt = floorBakesCompressed.get();
        long fSavedMiB = Math.max(0L, floorRawBytes.get() - floorCompBytes.get()) >> 20;
        return "atlasBC=" + aCnt + "/-" + aSavedMiB + "M,floorBC=" + fCnt + "/-" + fSavedMiB + "M";
    }

    /**
     * Ensures scratchTex2D holds an RGBA8 texture >= (w x h) with desired mip count,
     * uploads mip0 (and optional pre-built mipmaps) cleanly, and generates mipmaps if requested.
     * Must be called on the OpenGL render thread. Restores GL texture/unpack/PBO state.
     */
    public static int uploadToScratchTex2D(
        int w, int h, int mipCount, ByteBuffer mip0, ByteBuffer[] extraMips, boolean generateMips
    ) {
        return uploadToScratchTex2D(w, h, mipCount, mip0, extraMips, generateMips, generateMips);
    }

    /**
     * Ensures scratchTex2D holds an RGBA8 immutable texture >= (w x h) with desired mip count,
     * uploads mip0 (and optional pre-built mipmaps) cleanly, and generates premul/max-alpha mipmaps on GPU if requested.
     * Must be called on the OpenGL render thread. Restores GL texture/unpack/PBO state.
     */
    public static int uploadToScratchTex2D(
        int w, int h, int mipCount, ByteBuffer mip0, ByteBuffer[] extraMips, boolean generateMips, boolean premulMip0
    ) {
        if (w <= 0 || h <= 0 || mip0 == null) {
            return 0;
        }
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);

        try {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);

            if (scratchTex2D != 0 && (scratchTexW != w || scratchTexH != h || scratchTexMips != mipCount)) {
                GL11.glDeleteTextures(scratchTex2D);
                scratchTex2D = 0;
            }
            if (scratchTex2D == 0) {
                scratchTex2D = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, scratchTex2D);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, Math.max(0, mipCount - 1));
                GL42.glTexStorage2D(GL11.GL_TEXTURE_2D, Math.max(1, mipCount), GL11.GL_RGBA8, w, h);
                scratchTexW = w;
                scratchTexH = h;
                scratchTexMips = mipCount;
            } else {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, scratchTex2D);
            }

            ByteBuffer m0Dup = mip0.duplicate();
            m0Dup.rewind();
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, m0Dup);

            if (extraMips != null && extraMips.length >= mipCount && mipCount > 1) {
                for (int m = 1; m < mipCount; m++) {
                    ByteBuffer mb = extraMips[m];
                    if (mb != null) {
                        int mw = Math.max(1, w >> m);
                        int mh = Math.max(1, h >> m);
                        ByteBuffer dup = mb.duplicate();
                        dup.rewind();
                        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, m, 0, 0, mw, mh, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, dup);
                    }
                }
            } else if (generateMips) {
                boolean usedCompute = false;
                if (OptimizerConfig.gpuMipmapsEnabled && ensureMipProgram()) {
                    usedCompute = generatePremulMipsOnGpu(scratchTex2D, w, h, mipCount, premulMip0);
                }
                if (!usedCompute && mipCount > 1) {
                    GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                }
            }
            return scratchTex2D;
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
            GL13.glActiveTexture(prevActive);
        }
    }

    /**
     * Compresses mip levels 0..mipLevels-1 of srcRgbaTex on the GPU and uploads them directly
     * via PBO into dstTex2D (which must be a freshly generated GL_TEXTURE_2D with desired parameters).
     * Returns total compressed bytes uploaded, or -1L on failure.
     */
    public static long compress2DTo2D(int srcRgbaTex, int dstTex2D, int baseW, int baseH, int mipLevels, int glFmt, int mode) {
        return compress2DTo2D(srcRgbaTex, dstTex2D, baseW, baseH, mipLevels, glFmt, mode, null);
    }

    /**
     * Compresses mip levels 0..mipLevels-1 of srcRgbaTex on the GPU and uploads them directly
     * via PBO into dstTex2D. When captureMipsOut is non-null (cold disk cache miss), reads back
     * compressed mip blocks from the already-bound PBO for asynchronous disk caching.
     */
    public static long compress2DTo2D(
        int srcRgbaTex, int dstTex2D, int baseW, int baseH, int mipLevels, int glFmt, int mode, byte[][] captureMipsOut
    ) {
        if (!ensureProgram() || srcRgbaTex == 0 || dstTex2D == 0 || baseW <= 0 || baseH <= 0) {
            return -1L;
        }
        int bx0 = Math.max(1, (baseW + 3) >> 2);
        int by0 = Math.max(1, (baseH + 3) >> 2);
        long maxMipBytes = (long) bx0 * (long) by0 * 16L;
        if (!ensureScratchSsbo(maxMipBytes)) {
            return -1L;
        }

        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        long totalBytes = 0L;
        ByteBuffer readbackDirect = null;
        try {
            if (captureMipsOut != null) {
                readbackDirect = MemoryUtil.memAlloc((int) Math.min(Integer.MAX_VALUE, maxMipBytes));
            }
            GL20.glUseProgram(programId);
            GL20.glUniform1i(uSrcTexLoc, 0);
            GL20.glUniform1i(uModeLoc, mode);

            for (int m = 0; m < mipLevels; m++) {
                int mw = Math.max(1, baseW >> m);
                int mh = Math.max(1, baseH >> m);
                int bx = Math.max(1, (mw + 3) >> 2);
                int by = Math.max(1, (mh + 3) >> 2);
                int byteLen = bx * by * 16;

                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcRgbaTex);
                GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, scratchSsbo);

                GL20.glUniform1i(uMipLevelLoc, m);
                GL20.glUniform1i(uWidthLoc, mw);
                GL20.glUniform1i(uHeightLoc, mh);
                GL20.glUniform1i(uBlocksXLoc, bx);
                GL20.glUniform1i(uBlocksYLoc, by);

                GL43C.glDispatchCompute((bx + 7) >> 3, (by + 7) >> 3, 1);
                GL42C.glMemoryBarrier(GL_PIXEL_BUFFER_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);

                GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, scratchSsbo);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, dstTex2D);
                GL13.glCompressedTexImage2D(GL11.GL_TEXTURE_2D, m, glFmt, mw, mh, 0, byteLen, 0L);

                if (captureMipsOut != null && readbackDirect != null && m < captureMipsOut.length) {
                    readbackDirect.clear().limit(byteLen);
                    GL15.glGetBufferSubData(GL21.GL_PIXEL_UNPACK_BUFFER, 0L, readbackDirect);
                    byte[] arr = new byte[byteLen];
                    readbackDirect.position(0).limit(byteLen);
                    readbackDirect.get(arr);
                    captureMipsOut[m] = arr;
                }

                totalBytes += byteLen;
            }
            return totalBytes;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][BC] compress2DTo2D failed: " + t);
            return -1L;
        } finally {
            if (readbackDirect != null) {
                MemoryUtil.memFree(readbackDirect);
            }
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
            GL13.glActiveTexture(prevActive);
            GL20.glUseProgram(prevProg);
        }
    }

    /**
     * Compresses mip levels 0..mipLevels-1 of srcRgbaTex directly into one layer of a GL_TEXTURE_2D_ARRAY
     * allocated with compressed storage (glFmt = GL_COMPRESSED_RGBA_BPTC_UNORM or DXT5). Zero CPU readback.
     */
    public static long compress2DToArrayLayer(
        int srcRgbaTex, int dstArrayTex, int layer, int baseW, int baseH, int mipLevels, int glFmt, int mode
    ) {
        if (!ensureProgram() || srcRgbaTex == 0 || dstArrayTex == 0 || baseW <= 0 || baseH <= 0) {
            return -1L;
        }
        int bx0 = Math.max(1, (baseW + 3) >> 2);
        int by0 = Math.max(1, (baseH + 3) >> 2);
        long maxMipBytes = (long) bx0 * (long) by0 * 16L;
        if (!ensureScratchSsbo(maxMipBytes)) {
            return -1L;
        }

        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevTexArr = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);

        long totalBytes = 0L;
        try {
            GL20.glUseProgram(programId);
            GL20.glUniform1i(uSrcTexLoc, 0);
            GL20.glUniform1i(uModeLoc, mode);

            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, dstArrayTex);

            for (int m = 0; m < mipLevels; m++) {
                int mw = Math.max(1, baseW >> m);
                int mh = Math.max(1, baseH >> m);
                int bx = Math.max(1, (mw + 3) >> 2);
                int by = Math.max(1, (mh + 3) >> 2);
                int byteLen = bx * by * 16;

                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcRgbaTex);
                GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, scratchSsbo);

                GL20.glUniform1i(uMipLevelLoc, m);
                GL20.glUniform1i(uWidthLoc, mw);
                GL20.glUniform1i(uHeightLoc, mh);
                GL20.glUniform1i(uBlocksXLoc, bx);
                GL20.glUniform1i(uBlocksYLoc, by);

                GL43C.glDispatchCompute((bx + 7) >> 3, (by + 7) >> 3, 1);
                GL42C.glMemoryBarrier(GL_PIXEL_BUFFER_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);

                GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, scratchSsbo);
                GL13.glCompressedTexSubImage3D(
                    GL30.GL_TEXTURE_2D_ARRAY, m, 0, 0, layer, mw, mh, 1, glFmt, byteLen, 0L
                );

                totalBytes += byteLen;
            }
            return totalBytes;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][BC] compress2DToArrayLayer failed: " + t);
            return -1L;
        } finally {
            GL30C.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevTexArr);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
            GL13.glActiveTexture(prevActive);
            GL20.glUseProgram(prevProg);
        }
    }

    private static boolean ensureScratchSsbo(long neededBytes) {
        if (scratchSsbo != 0 && scratchSsboBytes >= neededBytes) {
            return true;
        }
        int prevSsbo = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            if (scratchSsbo != 0) {
                GL15.glDeleteBuffers(scratchSsbo);
                scratchSsbo = 0;
            }
            long alloc = Math.max(65_536L, ((neededBytes + 65_535L) & ~65_535L));
            scratchSsbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, scratchSsbo);
            GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, alloc, GL15.GL_DYNAMIC_COPY);
            scratchSsboBytes = alloc;
            return true;
        } catch (Throwable t) {
            scratchSsbo = 0;
            scratchSsboBytes = 0L;
            return false;
        } finally {
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsbo);
        }
    }

    private static boolean ensureProgram() {
        if (compileAttempted) {
            return computeReady;
        }
        compileAttempted = true;
        try {
            String src;
            try (InputStream is = GpuBcCompressor.class.getResourceAsStream("/shaders/bc_compress.comp")) {
                if (is == null) {
                    return false;
                }
                src = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            int cs = GL20.glCreateShader(GL_COMPUTE_SHADER);
            GL20.glShaderSource(cs, src);
            GL20.glCompileShader(cs);
            if (GL20.glGetShaderi(cs, GL_COMPILE_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] bc_compress.comp compile error:\n" + GL20.glGetShaderInfoLog(cs));
                GL20.glDeleteShader(cs);
                return false;
            }

            int prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, cs);
            GL20.glLinkProgram(prog);
            GL20.glDeleteShader(cs);

            if (GL20.glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] bc_compress.comp link error:\n" + GL20.glGetProgramInfoLog(prog));
                GL20.glDeleteProgram(prog);
                return false;
            }

            programId = prog;
            uSrcTexLoc = GL20.glGetUniformLocation(prog, "uSrcTex");
            uMipLevelLoc = GL20.glGetUniformLocation(prog, "uMipLevel");
            uWidthLoc = GL20.glGetUniformLocation(prog, "uWidth");
            uHeightLoc = GL20.glGetUniformLocation(prog, "uHeight");
            uBlocksXLoc = GL20.glGetUniformLocation(prog, "uBlocksX");
            uBlocksYLoc = GL20.glGetUniformLocation(prog, "uBlocksY");
            uModeLoc = GL20.glGetUniformLocation(prog, "uMode");

            computeReady = true;
            System.out.println("[PZViewpointOptimizer] GPU Compute BC7/BC3 compressor linked (program=" + prog + ")");
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed to initialize bc_compress.comp: " + t);
            return false;
        }
    }

    public static boolean generatePremulMipsOnGpu(int texId, int baseW, int baseH, int mipCount, boolean premulMip0) {
        if (!ensureMipProgram() || texId == 0 || baseW <= 0 || baseH <= 0 || mipCount <= 0) {
            return false;
        }
        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        try {
            GL20.glUseProgram(mipProgramId);
            if (premulMip0) {
                GL42.glBindImageTexture(0, texId, 0, false, 0, GL15.GL_READ_ONLY, GL11.GL_RGBA8);
                GL42.glBindImageTexture(1, texId, 0, false, 0, GL15.GL_READ_WRITE, GL11.GL_RGBA8);
                GL20.glUniform1i(uMipPassLoc, 0);
                GL20.glUniform1i(uMipDstWLoc, baseW);
                GL20.glUniform1i(uMipDstHLoc, baseH);
                GL20.glUniform1i(uMipSrcWLoc, baseW);
                GL20.glUniform1i(uMipSrcHLoc, baseH);
                GL43.glDispatchCompute((baseW + 7) >> 3, (baseH + 7) >> 3, 1);
                GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
            }
            for (int m = 1; m < mipCount; m++) {
                int srcW = Math.max(1, baseW >> (m - 1));
                int srcH = Math.max(1, baseH >> (m - 1));
                int dstW = Math.max(1, baseW >> m);
                int dstH = Math.max(1, baseH >> m);
                GL42.glBindImageTexture(0, texId, m - 1, false, 0, GL15.GL_READ_ONLY, GL11.GL_RGBA8);
                GL42.glBindImageTexture(1, texId, m, false, 0, GL15.GL_WRITE_ONLY, GL11.GL_RGBA8);
                GL20.glUniform1i(uMipPassLoc, (m <= 2) ? 1 : 2);
                GL20.glUniform1i(uMipDstWLoc, dstW);
                GL20.glUniform1i(uMipDstHLoc, dstH);
                GL20.glUniform1i(uMipSrcWLoc, srcW);
                GL20.glUniform1i(uMipSrcHLoc, srcH);
                GL43.glDispatchCompute((dstW + 7) >> 3, (dstH + 7) >> 3, 1);
                GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
            }
            gpuMipsGenerated.incrementAndGet();
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][MIP] generatePremulMipsOnGpu failed: " + t);
            return false;
        } finally {
            GL42.glBindImageTexture(0, 0, 0, false, 0, GL15.GL_READ_ONLY, GL11.GL_RGBA8);
            GL42.glBindImageTexture(1, 0, 0, false, 0, GL15.GL_READ_ONLY, GL11.GL_RGBA8);
            GL20.glUseProgram(prevProg);
        }
    }

    private static boolean ensureMipProgram() {
        if (mipCompileAttempted) {
            return mipComputeReady;
        }
        mipCompileAttempted = true;
        try {
            String src;
            try (InputStream is = GpuBcCompressor.class.getResourceAsStream("/shaders/atlas_mip_premul.comp")) {
                if (is == null) {
                    return false;
                }
                src = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            int cs = GL20.glCreateShader(GL_COMPUTE_SHADER);
            GL20.glShaderSource(cs, src);
            GL20.glCompileShader(cs);
            if (GL20.glGetShaderi(cs, GL_COMPILE_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] atlas_mip_premul.comp compile error:\n" + GL20.glGetShaderInfoLog(cs));
                GL20.glDeleteShader(cs);
                return false;
            }

            int prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, cs);
            GL20.glLinkProgram(prog);
            GL20.glDeleteShader(cs);

            if (GL20.glGetProgrami(prog, GL_LINK_STATUS) == 0) {
                System.err.println("[PZViewpointOptimizer] atlas_mip_premul.comp link error:\n" + GL20.glGetProgramInfoLog(prog));
                GL20.glDeleteProgram(prog);
                return false;
            }

            mipProgramId = prog;
            uMipPassLoc = GL20.glGetUniformLocation(prog, "uPass");
            uMipDstWLoc = GL20.glGetUniformLocation(prog, "uDstW");
            uMipDstHLoc = GL20.glGetUniformLocation(prog, "uDstH");
            uMipSrcWLoc = GL20.glGetUniformLocation(prog, "uSrcW");
            uMipSrcHLoc = GL20.glGetUniformLocation(prog, "uSrcH");

            mipComputeReady = true;
            System.out.println("[PZViewpointOptimizer] GPU Compute Premul+MaxAlpha Mipmap shader linked (program=" + prog + ")");
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed to initialize atlas_mip_premul.comp: " + t);
            return false;
        }
    }

    private GpuBcCompressor() {}
}
