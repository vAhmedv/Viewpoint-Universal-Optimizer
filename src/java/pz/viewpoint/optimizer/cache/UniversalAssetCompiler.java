package pz.viewpoint.optimizer.cache;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.cache.UniversalCacheManager.DecodedTex;
import pz.viewpoint.optimizer.cache.UniversalCacheManager.TexMeta;
import pz.viewpoint.optimizer.cache.UniversalStagingCache.StagedUniversalModel;
import pz.viewpoint.optimizer.gpu.GlBackend;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;
import viewpoint.render.PackData;

/**
 * Cold-build background asset compiler converting ANY Viewpoint model pack's parsed PackData
 * into compressed 4-mip textures (BC7/BC3/RGBA8), content-deduplicated .utex, 3-tier LOD .umesh,
 * and immediate off-heap staging so GL render thread receives optimized buffers on frame 1.
 */
public final class UniversalAssetCompiler {

    public static final byte[][] DUMMY_LEVELS = new byte[4][0];
    public static final int[] EMPTY_INTS = new int[0];

    public static PackData compileCold(File objFile, Path root, PackData raw) {
        if (raw == null || objFile == null) {
            return raw;
        }
        // Do not intercept pre-compressed .dds files, virtual keys, or PVNV external tree packs
        String rawArt = raw.art();
        if (rawArt == null || rawArt.startsWith("ucache://") || rawArt.toLowerCase().endsWith(".dds")
            || pz.viewpoint.optimizer.UniversalHooks.isExternalManagedModel(objFile, rawArt)) {
            return raw;
        }

        long t0 = System.nanoTime();
        try {
            long meshHash = UniversalCacheManager.meshHashForFile(objFile);
            String artKey = "ucache://" + UniversalCacheManager.toHex16(meshHash);
            UniversalCacheManager.ARTKEY_TO_MESHHASH.put(artKey, meshHash);

            int fmt = OptimizerConfig.getEffectiveTexFormat();
            int maxTexDim = Math.min(2016, OptimizerConfig.getEffectiveMaxTexDim());
            boolean lodEnabled = OptimizerConfig.runtimeLodEnabled;

            // Resolve source texture files from canonical paths stored by Viewpoint's PackLoads
            String[] texPaths = rawArt.split("\\|");
            long[] texSizes = new long[texPaths.length];
            long[] texMtimes = new long[texPaths.length];
            for (int i = 0; i < texPaths.length; i++) {
                File tf = new File(texPaths[i]);
                texSizes[i] = tf.exists() ? tf.length() : 0L;
                texMtimes[i] = tf.exists() ? tf.lastModified() : 0L;
            }

            File mtlFile = resolveMtlFile(objFile, root);
            String mtlPath = (mtlFile != null && mtlFile.exists()) ? mtlFile.getCanonicalPath() : "";
            long mtlSize = (mtlFile != null && mtlFile.exists()) ? mtlFile.length() : 0L;
            long mtlMtime = (mtlFile != null && mtlFile.exists()) ? mtlFile.lastModified() : 0L;

            TexMeta meta;
            int[] mipLens = null;
            byte[][] encodedMips = null;
            byte[] mip0RefForLod = null;
            int lodSampleStride = 0;
            int lodSampleW = 0;
            int lodSampleH = 0;
            boolean knownAlphaCutout = false;

            if (raw.levels() != null && raw.levels().length > 0 && raw.levels()[0] != null) {
                int origW = raw.artWidth();
                int origH = raw.artHeight();
                int pad8W = Math.max(origW, raw.width());
                byte[] pad8Mip0 = raw.levels()[0];

                byte[] tight = extractTightRgba(pad8Mip0, pad8W, origW, origH);
                long texHash = UniversalCacheManager.xxh64(tight, 0, tight.length, ((long) origW << 32) ^ origH);
                knownAlphaCutout = RuntimeLodBuilder.detectTextureHasAlpha(tight, origW, origH);
                UniversalCacheManager.TEX_ALPHA_BY_HASH.put(texHash, knownAlphaCutout);
                mip0RefForLod = tight;
                lodSampleStride = origW;
                lodSampleW = origW;
                lodSampleH = origH;

                byte[] curRgba = tight;
                int drawnW = origW;
                int drawnH = origH;
                while (drawnW > maxTexDim || drawnH > maxTexDim) {
                    int nextW = Math.max(1, drawnW >> 1);
                    int nextH = Math.max(1, drawnH >> 1);
                    curRgba = downsampleAlphaWeighted2x2(curRgba, drawnW, drawnH, nextW, nextH);
                    drawnW = nextW;
                    drawnH = nextH;
                }

                boolean compressed = (fmt != GlBackend.FMT_RGBA8);
                int padW = compressed ? padToMultiple(drawnW, 32) : padToMultiple(drawnW, 8);
                int padH = compressed ? padToMultiple(drawnH, 32) : padToMultiple(drawnH, 8);
                padW = Math.min(2016, padW);
                padH = Math.min(2016, padH);

                byte[][] rgbaMips = buildPaddedAlphaWeightedMips(curRgba, drawnW, drawnH, padW, padH);
                mipLens = new int[4];
                encodedMips = new byte[4][];
                for (int m = 0; m < 4; m++) {
                    int mw = Math.max(compressed ? 4 : 1, padW >> m);
                    int mh = Math.max(compressed ? 4 : 1, padH >> m);
                    if (fmt == GlBackend.FMT_BC7) {
                        encodedMips[m] = Bc7Mode6Encoder.encodeImage(rgbaMips[m], mw, mh);
                    } else if (fmt == GlBackend.FMT_BC3) {
                        encodedMips[m] = Bc3Encoder.encodeImage(rgbaMips[m], mw, mh);
                    } else {
                        encodedMips[m] = rgbaMips[m];
                    }
                    mipLens[m] = encodedMips[m].length;
                }

                meta = new TexMeta(texHash, origW, origH, drawnW, drawnH, padW, padH, fmt);
                UniversalCacheManager.ART_KEY_META.put(rawArt, meta);
                UniversalCacheManager.TEX_META_BY_HASH.putIfAbsent(texHash, meta);
                UniversalCacheManager.writeTexAtomic(texHash, fmt, maxTexDim, drawnW, drawnH, padW, padH, mipLens, encodedMips);
            } else {
                // Viewpoint skipped decoding PNG because texture key is already on GPU!
                meta = UniversalCacheManager.ART_KEY_META.get(rawArt);
                if (meta == null) {
                    // Resident in vanilla atlas prior to cache activation; leave raw safely intact
                    return raw;
                }
                UniversalCacheManager.recordTexDedupHit();
                knownAlphaCutout = Boolean.TRUE.equals(UniversalCacheManager.TEX_ALPHA_BY_HASH.get(meta.texHash));
                if (!UniversalGpuUploader.isTextureHashResident(meta.texHash)) {
                    DecodedTex dTex = UniversalCacheManager.readTexFile(
                        UniversalCacheManager.texPath(meta.texHash, meta.format, maxTexDim)
                    );
                    if (dTex == null) {
                        return raw;
                    }
                    mipLens = dTex.mipLens;
                    encodedMips = splitMips(dTex.mipBytes, dTex.mipLens);
                }
            }

            boolean boxProxies = OptimizerConfig.lod2BoxProxiesEnabled;
            RuntimeLodBuilder.Result lod = RuntimeLodBuilder.build(
                raw.vertices(), raw.indices(),
                mip0RefForLod, lodSampleStride, lodSampleW, lodSampleH,
                lodEnabled, objFile.getPath() + "|" + rawArt, knownAlphaCutout, boxProxies
            );

            UniversalCacheManager.writeMeshAtomic(
                meshHash, objFile,
                mtlPath, mtlSize, mtlMtime,
                texPaths, texSizes, texMtimes,
                lodEnabled, boxProxies, lod, meta.texHash, meta.origW, meta.origH
            );

            boolean needTexUpload = !UniversalGpuUploader.isTextureHashResident(meta.texHash) && encodedMips != null;
            StagedUniversalModel staged = stageCompiledInMemory(artKey, meshHash, meta, lod, needTexUpload ? mipLens : null, needTexUpload ? encodedMips : null);
            if (staged != null) {
                UniversalStagingCache.put(staged);
            }

            UniversalCacheManager.recordColdBuildNanos(System.nanoTime() - t0);
            return makeSentinelPackData(lod.bounds6, artKey, meta);
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][Compiler] Fallback to vanilla for " + objFile.getName() + ": " + t.getMessage());
            return raw;
        }
    }

    public static PackData makeSentinelPackData(float[] bounds6, String artKey, TexMeta meta) {
        return new PackData(
            sentinelBounds18(bounds6),
            EMPTY_INTS,
            artKey,
            meta.drawnW,
            meta.drawnH,
            meta.padW,
            meta.padH,
            DUMMY_LEVELS
        );
    }

    public static PackData makeSentinelFromStaged(StagedUniversalModel s) {
        return new PackData(
            sentinelBounds18(s.bounds6),
            EMPTY_INTS,
            s.artKey,
            s.artDrawnW,
            s.artDrawnH,
            s.artPadW,
            s.artPadH,
            DUMMY_LEVELS
        );
    }

    public static float[] sentinelBounds18(float[] b) {
        return new float[] {
            b[0], b[1], b[2], 0f, 0f, 0f, 0f, 0f, 0f,
            b[3], b[4], b[5], 0f, 0f, 0f, 0f, 0f, 0f
        };
    }

    private static StagedUniversalModel stageCompiledInMemory(
        String artKey, long meshHash, TexMeta meta,
        RuntimeLodBuilder.Result lod, int[] mipLens, byte[][] encodedMips
    ) {
        int l0VC = lod.l0Verts.length / 9, l0IC = lod.l0Indices.length;
        int l1VC = (lod.l1Verts != null) ? (lod.l1Verts.length / 9) : 0;
        int l1IC = (lod.l1Indices != null) ? lod.l1Indices.length : 0;
        int l2VC = (lod.l2Verts != null) ? (lod.l2Verts.length / 9) : 0;
        int l2IC = (lod.l2Indices != null) ? lod.l2Indices.length : 0;

        int l0VB = l0VC * 36, l1VB = l1VC * 36, l2VB = l2VC * 36;
        int l0IB = l0IC * 4, l1IB = l1IC * 4, l2IB = l2IC * 4;
        int texB = 0;
        if (encodedMips != null && mipLens != null) {
            for (int len : mipLens) texB += len;
        }

        int off = 0;
        int l0VOff = off; off += l0VB;
        int l1VOff = off; off += l1VB;
        int l2VOff = off; off += l2VB;
        int l0IOff = off; off += l0IB;
        int l1IOff = off; off += l1IB;
        int l2IOff = off; off += l2IB;
        int texOff = off; off += texB;
        int totalBytes = off;
        if (totalBytes <= 0) return null;

        ByteBuffer buf = MemoryUtil.memAlloc(totalBytes);
        var fView = buf.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        putFloatsAt(fView, l0VOff, lod.l0Verts);
        if (l1VB > 0) putFloatsAt(fView, l1VOff, lod.l1Verts);
        if (l2VB > 0) putFloatsAt(fView, l2VOff, lod.l2Verts);
        putIntsAt(fView, l0IOff, lod.l0Indices);
        if (l1IB > 0) putIntsAt(fView, l1IOff, lod.l1Indices);
        if (l2IB > 0) putIntsAt(fView, l2IOff, lod.l2Indices);
        if (texB > 0) {
            int p = texOff;
            for (int i = 0; i < encodedMips.length; i++) {
                if (mipLens[i] > 0) {
                    buf.position(p);
                    buf.put(encodedMips[i], 0, mipLens[i]);
                    p += mipLens[i];
                }
            }
            buf.position(0);
        }

        return new StagedUniversalModel(
            artKey, meshHash, meta.texHash, lod.flags, lod.bounds6,
            meta.format, meta.origW, meta.origH, meta.drawnW, meta.drawnH, meta.padW, meta.padH,
            l0VC, l0IC, l1VC, l1IC, l2VC, l2IC,
            System.nanoTime(), buf, totalBytes,
            l0VOff, l0VB, l1VOff, l1VB, l2VOff, l2VB,
            l0IOff, l0IB, l1IOff, l1IB, l2IOff, l2IB,
            texOff, texB, mipLens
        );
    }

    private static void putFloatsAt(ByteBuffer bb, int byteOff, float[] arr) {
        bb.position(byteOff);
        for (float f : arr) bb.putFloat(f);
        bb.position(0);
    }

    private static void putIntsAt(ByteBuffer bb, int byteOff, int[] arr) {
        bb.position(byteOff);
        for (int v : arr) bb.putInt(v);
        bb.position(0);
    }

    private static byte[][] splitMips(byte[] concat, int[] lens) {
        byte[][] out = new byte[4][];
        int p = 0;
        for (int i = 0; i < 4; i++) {
            out[i] = new byte[lens[i]];
            if (lens[i] > 0) {
                System.arraycopy(concat, p, out[i], 0, lens[i]);
                p += lens[i];
            }
        }
        return out;
    }

    private static byte[] extractTightRgba(byte[] src, int stridePx, int w, int h) {
        byte[] out = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            System.arraycopy(src, y * stridePx * 4, out, y * w * 4, w * 4);
        }
        return out;
    }

    private static byte[] downsampleAlphaWeighted2x2(byte[] src, int sw, int sh, int dw, int dh) {
        byte[] dst = new byte[dw * dh * 4];
        for (int y = 0; y < dh; y++) {
            int sy0 = Math.min(sh - 1, y * 2);
            int sy1 = Math.min(sh - 1, sy0 + 1);
            for (int x = 0; x < dw; x++) {
                int sx0 = Math.min(sw - 1, x * 2);
                int sx1 = Math.min(sw - 1, sx0 + 1);
                blendQuad(src, sw, sx0, sy0, sx1, sy1, dst, (y * dw + x) * 4);
            }
        }
        return dst;
    }

    private static byte[][] buildPaddedAlphaWeightedMips(byte[] tight, int drawnW, int drawnH, int padW, int padH) {
        byte[][] mips = new byte[4][];
        byte[] m0 = new byte[padW * padH * 4];
        // Copy artwork cleanly and extrude 2px clamp gutter on right/bottom edges to prevent bilinear seam bleed
        int extrudeW = Math.min(padW, drawnW + 2);
        int extrudeH = Math.min(padH, drawnH + 2);
        for (int y = 0; y < extrudeH; y++) {
            int sy = Math.min(drawnH - 1, y);
            int srcRow = sy * drawnW * 4;
            int dstRow = y * padW * 4;
            System.arraycopy(tight, srcRow, m0, dstRow, drawnW * 4);
            if (extrudeW > drawnW) {
                int lastOff = srcRow + (drawnW - 1) * 4;
                for (int x = drawnW; x < extrudeW; x++) {
                    System.arraycopy(tight, lastOff, m0, dstRow + x * 4, 4);
                }
            }
        }
        mips[0] = m0;

        for (int lvl = 1; lvl < 4; lvl++) {
            int pw = padW >> (lvl - 1);
            int ph = padH >> (lvl - 1);
            int nw = Math.max(1, pw >> 1);
            int nh = Math.max(1, ph >> 1);
            byte[] prev = mips[lvl - 1];
            byte[] next = new byte[nw * nh * 4];
            for (int y = 0; y < nh; y++) {
                int sy0 = Math.min(ph - 1, y * 2);
                int sy1 = Math.min(ph - 1, sy0 + 1);
                for (int x = 0; x < nw; x++) {
                    int sx0 = Math.min(pw - 1, x * 2);
                    int sx1 = Math.min(pw - 1, sx0 + 1);
                    blendQuad(prev, pw, sx0, sy0, sx1, sy1, next, (y * nw + x) * 4);
                }
            }
            mips[lvl] = next;
        }
        return mips;
    }

    private static void blendQuad(byte[] src, int sw, int x0, int y0, int x1, int y1, byte[] dst, int dstOff) {
        int o0 = (y0 * sw + x0) * 4;
        int o1 = (y0 * sw + x1) * 4;
        int o2 = (y1 * sw + x0) * 4;
        int o3 = (y1 * sw + x1) * 4;

        int a0 = src[o0 + 3] & 0xFF, a1 = src[o1 + 3] & 0xFF, a2 = src[o2 + 3] & 0xFF, a3 = src[o3 + 3] & 0xFF;
        int aSum = a0 + a1 + a2 + a3;
        dst[dstOff + 3] = (byte) ((aSum + 2) >> 2);
        if (aSum == 0) {
            dst[dstOff] = dst[dstOff + 1] = dst[dstOff + 2] = 0;
            return;
        }
        int r = ((src[o0] & 0xFF) * a0 + (src[o1] & 0xFF) * a1 + (src[o2] & 0xFF) * a2 + (src[o3] & 0xFF) * a3 + (aSum >> 1)) / aSum;
        int g = ((src[o0 + 1] & 0xFF) * a0 + (src[o1 + 1] & 0xFF) * a1 + (src[o2 + 1] & 0xFF) * a2 + (src[o3 + 1] & 0xFF) * a3 + (aSum >> 1)) / aSum;
        int b = ((src[o0 + 2] & 0xFF) * a0 + (src[o1 + 2] & 0xFF) * a1 + (src[o2 + 2] & 0xFF) * a2 + (src[o3 + 2] & 0xFF) * a3 + (aSum >> 1)) / aSum;
        dst[dstOff] = (byte) Math.min(255, r);
        dst[dstOff + 1] = (byte) Math.min(255, g);
        dst[dstOff + 2] = (byte) Math.min(255, b);
    }

    private static int padToMultiple(int val, int mult) {
        return ((Math.max(1, val) + mult - 1) / mult) * mult;
    }

    private static File resolveMtlFile(File objFile, Path root) {
        try (BufferedReader br = new BufferedReader(new FileReader(objFile, StandardCharsets.UTF_8))) {
            for (int i = 0; i < 48; i++) {
                String line = br.readLine();
                if (line == null) break;
                String s = line.strip();
                if (s.startsWith("mtllib ")) {
                    String rel = s.substring(7).strip();
                    Path resolved = (objFile.toPath().getParent()).resolve(rel).normalize();
                    if (root == null || resolved.startsWith(root.normalize())) {
                        return resolved.toFile();
                    }
                    return resolved.toFile();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private UniversalAssetCompiler() {}
}
