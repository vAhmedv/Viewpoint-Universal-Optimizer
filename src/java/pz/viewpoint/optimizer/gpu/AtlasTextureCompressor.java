package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import pz.viewpoint.optimizer.OptimizerConfig;
import zombie.core.SpriteRenderer;
import zombie.core.textures.ImageData;
import zombie.core.textures.MipMapLevel;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.core.utils.DirectBufferAllocator;

/**
 * Intercepts large read-only 2D sprite/tileset TextureID uploads (>= 512x512 RGBA8)
 * and compresses them GPU-side to BC7 Mode-6 / BC3 DXT5 via GpuBcCompressor,
 * shrinking 2D atlas VRAM usage by ~3.5x-4x while keeping FBOs, fonts, masks, and UI sharp.
 */
public final class AtlasTextureCompressor {

    private static final int MIN_ATLAS_DIM = 512;
    private static final int GL_RGBA = 6408;
    private static final int GL_RGBA8 = 32856;
    private static final int GL_TEXTURE_WRAP_S = 10242;
    private static final int GL_TEXTURE_WRAP_T = 10243;
    private static final int GL_CLAMP_TO_EDGE = 33071;
    private static final int GL_REPEAT = 10497;

    private static volatile boolean refReady = false;
    private static Field fId, fWidth, fHeight, fWidthHw, fHeightHw, fData;
    private static Field fInternalFmt, fFormat, fMagFilter, fMinFilter, fAssetParams, fPathFileName;
    private static Field fAssetParamsFlags;
    private static Field fImgMipMaps, fImgPremulDone;
    private static final AtomicInteger atlasCleanCount = new AtomicInteger();

    // Tracks compressed TextureID instances cleanly via weak keys so GC can reclaim unloaded textures
    private static final Set<Object> COMPRESSED_IDS = Collections.synchronizedSet(
        Collections.newSetFromMap(new WeakHashMap<>())
    );

    private static void ensureReflection() throws Exception {
        if (refReady) {
            return;
        }
        synchronized (AtlasTextureCompressor.class) {
            if (refReady) {
                return;
            }
            Class<?> cls = TextureID.class;
            fId = cls.getDeclaredField("id"); fId.setAccessible(true);
            fWidth = cls.getDeclaredField("width"); fWidth.setAccessible(true);
            fHeight = cls.getDeclaredField("height"); fHeight.setAccessible(true);
            fWidthHw = cls.getDeclaredField("widthHw"); fWidthHw.setAccessible(true);
            fHeightHw = cls.getDeclaredField("heightHw"); fHeightHw.setAccessible(true);
            fData = cls.getDeclaredField("data"); fData.setAccessible(true);
            fInternalFmt = cls.getDeclaredField("internalFormat"); fInternalFmt.setAccessible(true);
            fFormat = cls.getDeclaredField("format"); fFormat.setAccessible(true);
            fMagFilter = cls.getDeclaredField("glMagFilter"); fMagFilter.setAccessible(true);
            fMinFilter = cls.getDeclaredField("glMinFilter"); fMinFilter.setAccessible(true);
            fAssetParams = cls.getDeclaredField("assetParams"); fAssetParams.setAccessible(true);
            fPathFileName = cls.getDeclaredField("pathFileName"); fPathFileName.setAccessible(true);

            Class<?> paramsCls = Class.forName("zombie.core.textures.TextureID$TextureIDAssetParams");
            fAssetParamsFlags = paramsCls.getDeclaredField("flags");
            fAssetParamsFlags.setAccessible(true);

            fImgMipMaps = ImageData.class.getDeclaredField("mipMaps");
            fImgMipMaps.setAccessible(true);
            fImgPremulDone = ImageData.class.getDeclaredField("preMultipliedAlphaDone");
            fImgPremulDone.setAccessible(true);
            refReady = true;
        }
    }

    private static volatile java.lang.reflect.Field fAssetParamsSubTex;

    private static java.lang.reflect.Field ensureSubTexField(Object params) {
        java.lang.reflect.Field f = fAssetParamsSubTex;
        if (f == null && params != null) {
            try {
                f = params.getClass().getDeclaredField("subTexture");
                f.setAccessible(true);
                fAssetParamsSubTex = f;
            } catch (Throwable ignored) {
                return null;
            }
        }
        return f;
    }

    private static String resolveTexturePath(Object texIdObj, Object params) {
        try {
            String path = (String) fPathFileName.get(texIdObj);
            if (path != null && !path.isEmpty()) {
                return path;
            }
        } catch (Throwable ignored) {
        }
        String assetPath = null;
        if (texIdObj instanceof zombie.asset.Asset asset) {
            zombie.asset.AssetPath ap = asset.getPath();
            if (ap != null) {
                assetPath = ap.getPath();
            }
        }
        String subPath = null;
        if (params != null) {
            try {
                java.lang.reflect.Field subF = ensureSubTexField(params);
                Object subObj = (subF != null) ? subF.get(params) : null;
                if (subObj instanceof zombie.fileSystem.FileSystem.SubTexture st) {
                    String pk = st.packName != null ? st.packName : "";
                    String pg = st.pageName != null ? st.pageName : "";
                    if (!pk.isEmpty() || !pg.isEmpty()) {
                        subPath = pk + "/" + pg;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (assetPath != null && !assetPath.isEmpty()) {
            return (subPath != null && !subPath.isEmpty()) ? (assetPath + "|" + subPath) : assetPath;
        }
        return subPath;
    }

    public static boolean isExcludedPath(String path) {
        if (path == null || path.isEmpty()) {
            return true;
        }
        String p = "/" + path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return p.contains("font")
            || p.contains(".fnt")
            || p.contains("cursor")
            || p.contains("mask")
            || p.contains("lut")
            || p.contains("noise")
            || p.contains("fbo")
            || p.contains("steamavatar")
            || p.contains("/ui/")
            || p.contains("/ui2/")
            || p.contains("/ui_")
            || p.contains("icon");
    }

    /**
     * Attempts GPU-side BC7/BC3 compression during TextureID.generateHwId(boolean).
     * Returns true ONLY when fully uploaded and vanilla generateHwId must be skipped.
     */
    public static boolean tryCompressTextureId(Object texIdObj, boolean uploadData) {
        if (!uploadData || texIdObj == null || !OptimizerConfig.atlasCompressionEnabled) {
            return false;
        }
        if (!GpuBcCompressor.isReady()) {
            return false;
        }

        int createdTex = 0;
        int prevActive = -1;
        int prevTex2D = -1;
        try {
            ensureReflection();
            if (fId.getInt(texIdObj) != -1) {
                return false;
            }
            Object dataObj = fData.get(texIdObj);
            if (!(dataObj instanceof ImageData img)) {
                return false;
            }
            int intFmt = fInternalFmt.getInt(texIdObj);
            int fmt = fFormat.getInt(texIdObj);
            if ((intFmt != GL_RGBA && intFmt != GL_RGBA8) || fmt != GL_RGBA) {
                return false;
            }

            Object params = fAssetParams.get(texIdObj);
            int flags = (params != null) ? fAssetParamsFlags.getInt(params) : (TextureID.useCompressionOption ? 4 : 0);
            if ((flags & 512) != 0 || (flags & 16) != 0) {
                return false; // Depth or FBO/dynamic flag
            }

            int wHw = fWidthHw.getInt(texIdObj);
            int hHw = fHeightHw.getInt(texIdObj);
            if (wHw < MIN_ATLAS_DIM || hHw < MIN_ATLAS_DIM || (wHw & 3) != 0 || (hHw & 3) != 0) {
                return false;
            }
            if ((long) wHw * (long) hHw < 262_144L) {
                return false;
            }

            String path = resolveTexturePath(texIdObj, params);
            if (isExcludedPath(path)) {
                return false;
            }

            MipMapLevel m0 = img.getData();
            if (m0 == null) {
                return false;
            }
            ByteBuffer m0Buf = m0.getBuffer();
            if (m0Buf == null || m0Buf.capacity() < wHw * hHw * 4) {
                return false;
            }

            boolean filterNearest = (flags & 1) != 0;
            boolean magNearest = (flags & 2) != 0;
            boolean hasMips = (flags & 64) != 0;
            int magFilter = magNearest ? GL11.GL_NEAREST : GL11.GL_LINEAR;
            int minFilter = resolveMinFilter(hasMips, filterNearest);

            int mipCount = 1;
            ByteBuffer[] extraMips = null;
            boolean premulMip0 = false;
            if (hasMips) {
                int calcMips = 32 - Integer.numberOfLeadingZeros(Math.max(wHw, hHw));
                boolean cpuMipsPresent = false;
                try {
                    cpuMipsPresent = (fImgMipMaps != null)
                        ? (fImgMipMaps.get(img) instanceof MipMapLevel[] arr && arr.length > 0)
                        : (img.getMipMapCount() > 1);
                } catch (Throwable ignored) {
                    cpuMipsPresent = img.getMipMapCount() > 1;
                }
                if (cpuMipsPresent) {
                    int dataMips = img.getMipMapCount();
                    if (dataMips > 1) {
                        mipCount = Math.min(calcMips, dataMips);
                        extraMips = new ByteBuffer[mipCount];
                        for (int m = 1; m < mipCount; m++) {
                            MipMapLevel ml = img.getMipMapData(m);
                            if (ml != null) {
                                extraMips[m] = ml.getBuffer();
                            }
                        }
                    } else {
                        mipCount = Math.min(calcMips, 12);
                    }
                } else {
                    mipCount = Math.min(calcMips, 12);
                    try {
                        premulMip0 = (fImgPremulDone == null) || !fImgPremulDone.getBoolean(img);
                    } catch (Throwable ignored) {
                        premulMip0 = true;
                    }
                }
            }

            int glFmt = GpuBcCompressor.activeGlFormat();
            int mode = GpuBcCompressor.activeMode();
            long fp = AtlasDiskCache.computeFingerprint(glFmt, wHw, hHw, mipCount, premulMip0, path, m0Buf);

            prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

            long compBytes = -1L;
            long[] diskHit = AtlasDiskCache.tryLoadAndUpload(
                fp, glFmt, wHw, hHw, mipCount, minFilter, magFilter, flags
            );
            if (diskHit != null) {
                createdTex = (int) diskHit[0];
                compBytes = diskHit[1];
            } else {
                int srcScratchTex = GpuBcCompressor.uploadToScratchTex2D(
                    wHw, hHw, mipCount, m0Buf, extraMips, hasMips && extraMips == null, premulMip0
                );
                if (srcScratchTex == 0) {
                    return false;
                }

                createdTex = GL11.glGenTextures();
                configureGlTextureParams(createdTex, minFilter, magFilter, flags, mipCount);

                byte[][] captureMips = AtlasDiskCache.isSaveWanted() ? new byte[mipCount][] : null;
                compBytes = GpuBcCompressor.compress2DTo2D(
                    srcScratchTex, createdTex, wHw, hHw, mipCount, glFmt, mode, captureMips
                );
                if (compBytes <= 0L) {
                    GL11.glDeleteTextures(createdTex);
                    return false;
                }
                if (captureMips != null) {
                    AtlasDiskCache.enqueueSave(fp, glFmt, wHw, hHw, captureMips);
                }
            }

            fId.setInt(texIdObj, createdTex);
            fInternalFmt.setInt(texIdObj, glFmt);
            fMagFilter.setInt(texIdObj, magFilter);
            fMinFilter.setInt(texIdObj, minFilter);

            Texture.totalTextureID++;
            Texture.lastTextureID = createdTex;
            if (SpriteRenderer.ringBuffer != null) {
                SpriteRenderer.ringBuffer.restoreBoundTextures = true;
            }

            long rawBytes = (long) wHw * (long) hHw * 4L;
            if (hasMips) {
                rawBytes += rawBytes / 3L;
            }
            TextureID.totalMemUsed += (float) compBytes;
            GpuBcCompressor.recordAtlasCompressed(rawBytes, compBytes);
            COMPRESSED_IDS.add(texIdObj);
            createdTex = 0; // owned by TextureID now

            // Match vanilla TextureID.generateHwId cleanup so direct ImageData buffers don't leak in RAM
            img.dispose();
            fData.set(texIdObj, null);
            if (params != null) {
                java.lang.reflect.Field subF = ensureSubTexField(params);
                if (subF != null) {
                    subF.set(params, null);
                }
                fAssetParams.set(texIdObj, null);
            }
            if ((atlasCleanCount.incrementAndGet() & 7) == 0
                || DirectBufferAllocator.getBytesAllocated() >= (16L << 20)) {
                DirectBufferAllocator.destroyDisposed();
            }
            return true;
        } catch (Throwable t) {
            if (createdTex != 0) {
                try { GL11.glDeleteTextures(createdTex); } catch (Throwable ignored) {}
            }
            return false;
        } finally {
            if (prevActive != -1) {
                if (prevTex2D != -1) {
                    try { GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D); } catch (Throwable ignored) {}
                }
                try { GL13.glActiveTexture(prevActive); } catch (Throwable ignored) {}
            }
        }
    }

    public static int resolveMinFilter(boolean hasMips, boolean filterNearest) {
        if (hasMips) {
            return filterNearest ? GL11.GL_NEAREST_MIPMAP_LINEAR : GL11.GL_LINEAR_MIPMAP_LINEAR;
        }
        return filterNearest ? GL11.GL_NEAREST : GL11.GL_LINEAR;
    }

    static void configureGlTextureParams(int texId, int minFilter, int magFilter, int flags, int mipCount) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, minFilter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, magFilter);
        int wrap = ((flags & 32) != 0) ? GL_CLAMP_TO_EDGE : GL_REPEAT;
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, wrap);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, wrap);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, Math.max(0, mipCount - 1));
    }

    /**
     * Guards TextureID.setData(ByteBuffer): if the target was BC7/BC3 compressed, safely re-allocates
     * vanilla RGBA8 storage before glTexSubImage2D writes uncompressed pixels.
     */
    public static void onSetData(Object texIdObj) {
        if (texIdObj == null || !COMPRESSED_IDS.remove(texIdObj)) {
            return;
        }
        try {
            ensureReflection();
            int id = fId.getInt(texIdObj);
            int wHw = fWidthHw.getInt(texIdObj);
            int hHw = fHeightHw.getInt(texIdObj);
            fInternalFmt.setInt(texIdObj, GL_RGBA8);
            if (id > 0 && wHw > 0 && hHw > 0) {
                int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL_RGBA8, wHw, hHw, 0, GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
                GL13.glActiveTexture(prevActive);
            }
        } catch (Throwable ignored) {}
    }

    public static boolean shouldSkipCpuMipMaps(Object imgObj) {
        if (!(imgObj instanceof ImageData img)) {
            return false;
        }
        if (!OptimizerConfig.gpuMipmapsEnabled || !OptimizerConfig.atlasCompressionEnabled) {
            return false;
        }
        if (!GlBackend.initialized || !GlBackend.computeSupported || OptimizerConfig.getEffectiveTexFormat() == GlBackend.FMT_RGBA8) {
            return false;
        }
        int wHw = img.getWidthHW();
        int hHw = img.getHeightHW();
        return wHw >= MIN_ATLAS_DIM
            && hHw >= MIN_ATLAS_DIM
            && (wHw & 3) == 0
            && (hHw & 3) == 0
            && ((long) wHw * (long) hHw) >= 262_144L;
    }

    private AtlasTextureCompressor() {}
}
