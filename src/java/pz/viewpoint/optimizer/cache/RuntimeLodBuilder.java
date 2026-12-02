package pz.viewpoint.optimizer.cache;

import java.util.Arrays;
import java.util.HashMap;

/**
 * Pure-Java runtime 3-tier LOD builder for ALL Viewpoint 3D packs.
 * - Preserves Viewpoint partBits ([lit], [!lit], glowing) and silhouette boundary seams in LOD1.
 * - Uses automatic alpha-cutout & thin-geometry classification so fences, railings, windows,
 *   curtains, and vines NEVER become solid brick boxes at LOD2; solid opaque furniture gets an
 *   ultra-lightweight 12-triangle textured AABB proxy at LOD2.
 */
public final class RuntimeLodBuilder {

    public static final int FLAG_NONE = 0;
    public static final int FLAG_ALPHA_CUTOUT = 1;
    public static final int FLAG_THIN_ARCH = 2;
    public static final int FLAG_HAS_EMISSIVE = 4;
    public static final int FLAG_FOLIAGE = 8;

    private static final String[] FOLIAGE_KEYWORDS = {
        "bush", "shrub", "shrubbery", "hedge", "tree", "leaf", "leaves", "foliage", "plant", "fern",
        "vine", "ivy", "moss", "weed", "bracken", "grass", "flower", "flora", "greenery", "undergrowth",
        "branch", "twig", "vegetation", "sapling", "bough", "canopy", "briar", "bramble", "thicket",
        "pine", "fir", "spruce", "oak", "maple", "birch", "willow", "cypress", "f_bushes"
    };

    public static final class Result {
        public final float[] bounds6;
        public final int flags;
        public final float[] l0Verts;
        public final int[] l0Indices;
        public final float[] l1Verts; // null -> aliased to LOD0
        public final int[] l1Indices; // null -> aliased to LOD0
        public final float[] l2Verts; // null -> aliased to LOD1
        public final int[] l2Indices; // null -> aliased to LOD1

        Result(
            float[] bounds6, int flags,
            float[] l0Verts, int[] l0Indices,
            float[] l1Verts, int[] l1Indices,
            float[] l2Verts, int[] l2Indices
        ) {
            this.bounds6 = bounds6;
            this.flags = flags;
            this.l0Verts = l0Verts;
            this.l0Indices = l0Indices;
            this.l1Verts = l1Verts;
            this.l1Indices = l1Indices;
            this.l2Verts = l2Verts;
            this.l2Indices = l2Indices;
        }
    }

    public static float[] computeBounds6(float[] verts) {
        if (verts == null || verts.length < 9) {
            return new float[] { 0, 0, 0, 0, 0, 0 };
        }
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < verts.length; i += 9) {
            float x = verts[i], y = verts[i + 1], z = verts[i + 2];
            if (x < minX) minX = x; if (x > maxX) maxX = x;
            if (y < minY) minY = y; if (y > maxY) maxY = y;
            if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
        }
        return new float[] { minX, minY, minZ, maxX, maxY, maxZ };
    }

    public static Result build(
        float[] l0Verts,
        int[] l0Indices,
        byte[] mip0Rgba,
        int mip0StridePx,
        int artW,
        int artH,
        boolean generateLods
    ) {
        return build(l0Verts, l0Indices, mip0Rgba, mip0StridePx, artW, artH, generateLods, null, false, false);
    }

    public static Result build(
        float[] l0Verts,
        int[] l0Indices,
        byte[] mip0Rgba,
        int mip0StridePx,
        int artW,
        int artH,
        boolean generateLods,
        String assetHint,
        boolean knownAlphaCutout,
        boolean allowBoxProxies
    ) {
        float[] bounds = computeBounds6(l0Verts);
        int flags = classifyModel(
            l0Verts, l0Indices, bounds, mip0Rgba, mip0StridePx, artW, artH, assetHint, knownAlphaCutout
        );

        if (!generateLods) {
            return new Result(bounds, flags, l0Verts, l0Indices, null, null, null, null);
        }

        boolean isFoliageOrCutout = (flags & (FLAG_FOLIAGE | FLAG_ALPHA_CUTOUT)) != 0;

        // LOD1: UV- & normal-preserving vertex clustering (leaves <=240-tri furniture/cabinets intact at LOD0)
        MeshPair lod1 = isFoliageOrCutout
            ? buildClusteredLod(l0Verts, l0Indices, bounds, 12.0f, 64.0f, 16, 85, 128)
            : buildClusteredLod(l0Verts, l0Indices, bounds, 10.0f, 64.0f, 16, 85, 240);
        float[] l1V = (lod1 != null) ? lod1.verts : null;
        int[] l1I = (lod1 != null) ? lod1.indices : null;

        // LOD2: Solid 12-tri AABB box ONLY when explicitly allowed, never for foliage/alpha/thin/organic shapes
        float[] l2V = null;
        int[] l2I = null;
        boolean eligibleForBox = allowBoxProxies && !isFoliageOrCutout && (flags & FLAG_THIN_ARCH) == 0;
        int baseTriCount = (l1I != null ? l1I.length : l0Indices.length) / 3;

        if (eligibleForBox && baseTriCount > 24 && isBoxySolidMesh(l0Verts, bounds)) {
            MeshPair box = buildSolidLod2Box(l0Verts, l0Indices, bounds, mip0Rgba, mip0StridePx, artW, artH);
            l2V = box.verts;
            l2I = box.indices;
        } else if (!isFoliageOrCutout) {
            // Keep non-foliage coarse LOD gentle & UV-preserving; foliage/cutouts cleanly alias LOD1 to avoid blocky clumps
            float[] srcV = (l1V != null) ? l1V : l0Verts;
            int[] srcI = (l1I != null) ? l1I : l0Indices;
            MeshPair coarse = buildClusteredLod(srcV, srcI, bounds, 6.0f, 64.0f, 12, 85, 240);
            if (coarse != null) {
                l2V = coarse.verts;
                l2I = coarse.indices;
            }
        }

        return new Result(bounds, flags, l0Verts, l0Indices, l1V, l1I, l2V, l2I);
    }

    public static boolean isFoliageHint(String assetHint) {
        if (assetHint == null || assetHint.isEmpty()) {
            return false;
        }
        String low = assetHint.toLowerCase(java.util.Locale.ROOT);
        for (String kw : FOLIAGE_KEYWORDS) {
            if (low.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether a tight rgba texture has meaningful alpha transparency so sibling models
     * reusing the same deduplicated texture never lose alpha-cutout classification.
     */
    public static boolean detectTextureHasAlpha(byte[] tightRgba, int w, int h) {
        if (tightRgba == null || w <= 0 || h <= 0) {
            return false;
        }
        int stepX = Math.max(1, w / 32);
        int stepY = Math.max(1, h / 32);
        int sampled = 0;
        int transparent = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int off = (y * w + x) * 4 + 3;
                if (off < tightRgba.length) {
                    if ((tightRgba[off] & 0xFF) < 230) {
                        transparent++;
                    }
                    sampled++;
                }
            }
        }
        return sampled > 0 && ((double) transparent / sampled) >= 0.04;
    }

    /**
     * Rejects organic/round blobs (bushes, rocks, foliage mounds) so only genuinely flat-sided
     * rectangular furniture (crates, cabinets, fridges) can ever use a 12-tri AABB proxy.
     */
    private static boolean isBoxySolidMesh(float[] verts, float[] bounds) {
        if (verts == null || verts.length < 27) {
            return false;
        }
        float minX = bounds[0], minY = bounds[1], minZ = bounds[2];
        float extX = Math.max(0.01f, bounds[3] - minX);
        float extY = Math.max(0.01f, bounds[4] - minY);
        float extZ = Math.max(0.01f, bounds[5] - minZ);
        int vCount = verts.length / 9;
        int step = Math.max(1, vCount / 64);
        int nearBoundary = 0;
        int checked = 0;
        for (int vi = 0; vi < vCount; vi += step) {
            int o = vi * 9;
            float nx = (verts[o] - minX) / extX;
            float ny = (verts[o + 1] - minY) / extY;
            float nz = (verts[o + 2] - minZ) / extZ;
            boolean onFace = nx < 0.08f || nx > 0.92f
                || ny < 0.08f || ny > 0.92f
                || nz < 0.08f || nz > 0.92f;
            if (onFace) {
                nearBoundary++;
            }
            checked++;
        }
        return checked > 0 && ((double) nearBoundary / checked) >= 0.72;
    }

    private static int classifyModel(
        float[] verts, int[] indices, float[] bounds,
        byte[] mip0Rgba, int stridePx, int artW, int artH,
        String assetHint, boolean knownAlphaCutout
    ) {
        int flags = FLAG_NONE;

        if (isFoliageHint(assetHint)) {
            flags |= FLAG_FOLIAGE | FLAG_ALPHA_CUTOUT;
        }
        if (knownAlphaCutout) {
            flags |= FLAG_ALPHA_CUTOUT;
        }

        for (int i = 8; i < verts.length; i += 9) {
            int pb = Float.floatToRawIntBits(verts[i]);
            if ((pb & 4) != 0) {
                flags |= FLAG_HAS_EMISSIVE;
                break;
            }
        }

        float ex = Math.max(0.01f, bounds[3] - bounds[0]);
        float ey = Math.max(0.01f, bounds[4] - bounds[1]);
        float ez = Math.max(0.01f, bounds[5] - bounds[2]);
        float minAxis = Math.min(ex, Math.min(ey, ez));
        float maxAxis = Math.max(ex, Math.max(ey, ez));
        if ((minAxis / maxAxis) < 0.12f || (minAxis < 0.14f && maxAxis >= 0.70f)) {
            flags |= FLAG_THIN_ARCH;
        }

        if ((flags & FLAG_ALPHA_CUTOUT) == 0 && mip0Rgba != null && artW > 0 && artH > 0 && stridePx >= artW && indices.length >= 3) {
            int opaque = 0;
            int sampled = 0;
            int step = Math.max(3, ((indices.length / 3) / 64) * 3);
            for (int t = 0; t + 2 < indices.length; t += step) {
                int i0 = indices[t] * 9;
                int i1 = indices[t + 1] * 9;
                int i2 = indices[t + 2] * 9;
                float u = (verts[i0 + 6] + verts[i1 + 6] + verts[i2 + 6]) * (1.0f / 3.0f);
                float v = (verts[i0 + 7] + verts[i1 + 7] + verts[i2 + 7]) * (1.0f / 3.0f);
                int aMin = Math.min(
                    Math.min(sampleAlpha(mip0Rgba, stridePx, artW, artH, u, v),
                             sampleAlpha(mip0Rgba, stridePx, artW, artH, verts[i0 + 6], verts[i0 + 7])),
                    Math.min(sampleAlpha(mip0Rgba, stridePx, artW, artH, verts[i1 + 6], verts[i1 + 7]),
                             sampleAlpha(mip0Rgba, stridePx, artW, artH, verts[i2 + 6], verts[i2 + 7]))
                );
                if (aMin >= 230) opaque++;
                sampled++;
            }
            if (sampled > 0 && ((double) opaque / sampled) < 0.90) {
                flags |= FLAG_ALPHA_CUTOUT;
            }
        }

        return flags;
    }

    private static final class MeshPair {
        final float[] verts;
        final int[] indices;
        MeshPair(float[] v, int[] i) { this.verts = v; this.indices = i; }
    }

    private record ClusterKey(int gx, int gy, int gz, int ub, int vb, int bmask, int pb, int normBucket) {}

    private static int normalBucket(float nx, float ny, float nz) {
        int sx = (nx > 0.35f) ? 1 : (nx < -0.35f ? 2 : 0);
        int sy = (ny > 0.35f) ? 1 : (ny < -0.35f ? 2 : 0);
        int sz = (nz > 0.35f) ? 1 : (nz < -0.35f ? 2 : 0);
        return sx + sy * 3 + sz * 9;
    }

    private static MeshPair buildClusteredLod(
        float[] verts, int[] indices, float[] bounds,
        float grid, float uvScale, int minOutTris, int maxPctOfInput, int minInputTris
    ) {
        int triCount = indices.length / 3;
        if (triCount <= Math.max(48, minInputTris)) {
            return null;
        }

        float minX = bounds[0], minY = bounds[1], minZ = bounds[2];
        float maxX = bounds[3], maxY = bounds[4], maxZ = bounds[5];
        float extX = Math.max(0.01f, maxX - minX);
        float extY = Math.max(0.01f, maxY - minY);
        float extZ = Math.max(0.01f, maxZ - minZ);
        float invX = grid / extX, invY = grid / extY, invZ = grid / extZ;
        float eps = 0.015f;

        int vCount = verts.length / 9;
        ClusterKey[] vKeys = new ClusterKey[vCount];
        HashMap<ClusterKey, Integer> cellToOutIdx = new HashMap<>(vCount);

        // Accumulators indexed by cell output index (grown dynamically)
        int cap = Math.max(64, vCount / 2);
        double[] pSum = new double[cap * 3];
        double[] nSum = new double[cap * 3];
        float[] repU = new float[cap];
        float[] repV = new float[cap];
        int[] cnt = new int[cap];
        int[] partBitsArr = new int[cap];
        int uniqueCells = 0;

        for (int vi = 0; vi < vCount; vi++) {
            int o = vi * 9;
            float x = verts[o], y = verts[o + 1], z = verts[o + 2];
            int gx = clampSigned(((int) Math.floor((x - minX) * invX)), 0, 63);
            int gy = clampSigned(((int) Math.floor((y - minY) * invY)), 0, 63);
            int gz = clampSigned(((int) Math.floor((z - minZ) * invZ)), 0, 63);
            int ub = clampSigned(((int) Math.floor(verts[o + 6] * uvScale)), -2048, 2048);
            int vb = clampSigned(((int) Math.floor(verts[o + 7] * uvScale)), -2048, 2048);

            int bmask = (Math.abs(x - minX) < eps ? 1 : 0)
                | (Math.abs(x - maxX) < eps ? 2 : 0)
                | (Math.abs(y - minY) < eps ? 4 : 0)
                | (Math.abs(y - maxY) < eps ? 8 : 0)
                | (Math.abs(z - minZ) < eps ? 16 : 0)
                | (Math.abs(z - maxZ) < eps ? 32 : 0);

            int pb = Float.floatToRawIntBits(verts[o + 8]) & 0xFF;
            int nb = normalBucket(verts[o + 3], verts[o + 4], verts[o + 5]);
            ClusterKey key = new ClusterKey(gx, gy, gz, ub, vb, bmask, pb, nb);
            vKeys[vi] = key;

            Integer cellIdxObj = cellToOutIdx.get(key);
            int cIdx;
            if (cellIdxObj == null) {
                cIdx = uniqueCells++;
                if (cIdx >= cnt.length) {
                    int newCap = cnt.length * 2;
                    pSum = Arrays.copyOf(pSum, newCap * 3);
                    nSum = Arrays.copyOf(nSum, newCap * 3);
                    repU = Arrays.copyOf(repU, newCap);
                    repV = Arrays.copyOf(repV, newCap);
                    cnt = Arrays.copyOf(cnt, newCap);
                    partBitsArr = Arrays.copyOf(partBitsArr, newCap);
                }
                cellToOutIdx.put(key, cIdx);
                partBitsArr[cIdx] = pb;
                repU[cIdx] = verts[o + 6];
                repV[cIdx] = verts[o + 7];
            } else {
                cIdx = cellIdxObj;
            }

            pSum[cIdx * 3]     += x;
            pSum[cIdx * 3 + 1] += y;
            pSum[cIdx * 3 + 2] += z;
            nSum[cIdx * 3]     += verts[o + 3];
            nSum[cIdx * 3 + 1] += verts[o + 4];
            nSum[cIdx * 3 + 2] += verts[o + 5];
            cnt[cIdx]++;
        }

        int[] outIndices = new int[indices.length];
        int outICnt = 0;
        for (int t = 0; t + 2 < indices.length; t += 3) {
            int i0 = cellToOutIdx.get(vKeys[indices[t]]);
            int i1 = cellToOutIdx.get(vKeys[indices[t + 1]]);
            int i2 = cellToOutIdx.get(vKeys[indices[t + 2]]);
            if (i0 != i1 && i1 != i2 && i0 != i2) {
                outIndices[outICnt++] = i0;
                outIndices[outICnt++] = i1;
                outIndices[outICnt++] = i2;
            }
        }

        if (outICnt < minOutTris * 3 || outICnt >= (indices.length * maxPctOfInput) / 100) {
            return null;
        }

        float[] outVerts = new float[uniqueCells * 9];
        for (int c = 0; c < uniqueCells; c++) {
            double invC = 1.0 / cnt[c];
            int vo = c * 9;
            outVerts[vo]     = (float) (pSum[c * 3] * invC);
            outVerts[vo + 1] = (float) (pSum[c * 3 + 1] * invC);
            outVerts[vo + 2] = (float) (pSum[c * 3 + 2] * invC);

            float nx = (float) (nSum[c * 3] * invC);
            float ny = (float) (nSum[c * 3 + 1] * invC);
            float nz = (float) (nSum[c * 3 + 2] * invC);
            float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nl > 1e-6f) {
                outVerts[vo + 3] = nx / nl;
                outVerts[vo + 4] = ny / nl;
                outVerts[vo + 5] = nz / nl;
            } else {
                outVerts[vo + 3] = 0.0f;
                outVerts[vo + 4] = 1.0f;
                outVerts[vo + 5] = 0.0f;
            }
            outVerts[vo + 6] = repU[c];
            outVerts[vo + 7] = repV[c];
            outVerts[vo + 8] = Float.intBitsToFloat(partBitsArr[c]);
        }

        return new MeshPair(outVerts, Arrays.copyOf(outIndices, outICnt));
    }

    private static MeshPair buildSolidLod2Box(
        float[] verts, int[] indices, float[] bounds,
        byte[] mip0Rgba, int stridePx, int artW, int artH
    ) {
        float x0 = bounds[0], y0 = bounds[1], z0 = bounds[2];
        float x1 = bounds[3], y1 = bounds[4], z1 = bounds[5];
        if (x1 - x0 < 0.02f) { float m = 0.5f * (x0 + x1); x0 = m - 0.01f; x1 = m + 0.01f; }
        if (y1 - y0 < 0.02f) { float m = 0.5f * (y0 + y1); y0 = m - 0.01f; y1 = m + 0.01f; }
        if (z1 - z0 < 0.02f) { float m = 0.5f * (z0 + z1); z0 = m - 0.01f; z1 = m + 0.01f; }

        final float[][] dirs = {
            {  1, 0, 0 }, { -1, 0, 0 },
            {  0, 1, 0 }, {  0,-1, 0 },
            {  0, 0, 1 }, {  0, 0,-1 }
        };
        float[] bestScores = { -1, -1, -1, -1, -1, -1 };
        float[] bestU = { 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f };
        float[] bestV = { 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f };
        int[] bestPart = new int[6];
        float fallbackScore = -1f, fallbackU = 0.5f, fallbackV = 0.5f;
        int fallbackPart = 0;

        for (int t = 0; t + 2 < indices.length; t += 3) {
            int o0 = indices[t] * 9, o1 = indices[t + 1] * 9, o2 = indices[t + 2] * 9;
            float u = (verts[o0 + 6] + verts[o1 + 6] + verts[o2 + 6]) * (1.0f / 3.0f);
            float v = (verts[o0 + 7] + verts[o1 + 7] + verts[o2 + 7]) * (1.0f / 3.0f);
            if (mip0Rgba != null && sampleAlpha(mip0Rgba, stridePx, artW, artH, u, v) < 128) {
                continue;
            }
            float e1x = verts[o1] - verts[o0], e1y = verts[o1 + 1] - verts[o0 + 1], e1z = verts[o1 + 2] - verts[o0 + 2];
            float e2x = verts[o2] - verts[o0], e2y = verts[o2 + 1] - verts[o0 + 1], e2z = verts[o2 + 2] - verts[o0 + 2];
            float cx = e1y * e2z - e1z * e2y;
            float cy = e1z * e2x - e1x * e2z;
            float cz = e1x * e2y - e1y * e2x;
            float area = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            int pb = Float.floatToRawIntBits(verts[o0 + 8]) & 0xFF;

            if (area > fallbackScore) {
                fallbackScore = area;
                fallbackU = u;
                fallbackV = v;
                fallbackPart = pb;
            }

            float nx = verts[o0 + 3], ny = verts[o0 + 4], nz = verts[o0 + 5];
            for (int f = 0; f < 6; f++) {
                float align = Math.max(0.0f, nx * dirs[f][0] + ny * dirs[f][1] + nz * dirs[f][2]);
                float sc = area * align;
                if (sc > bestScores[f]) {
                    bestScores[f] = sc;
                    bestU[f] = u;
                    bestV[f] = v;
                    bestPart[f] = pb;
                }
            }
        }

        for (int f = 0; f < 6; f++) {
            if (bestScores[f] <= 0.0f) {
                bestU[f] = fallbackU;
                bestV[f] = fallbackV;
                bestPart[f] = fallbackPart;
            }
        }

        float[][][] quads = {
            { { x1, y0, z0 }, { x1, y1, z0 }, { x1, y1, z1 }, { x1, y0, z1 } }, // +X
            { { x0, y0, z1 }, { x0, y1, z1 }, { x0, y1, z0 }, { x0, y0, z0 } }, // -X
            { { x0, y1, z0 }, { x0, y1, z1 }, { x1, y1, z1 }, { x1, y1, z0 } }, // +Y
            { { x0, y0, z1 }, { x0, y0, z0 }, { x1, y0, z0 }, { x1, y0, z1 } }, // -Y
            { { x0, y0, z1 }, { x1, y0, z1 }, { x1, y1, z1 }, { x0, y1, z1 } }, // +Z
            { { x1, y0, z0 }, { x0, y0, z0 }, { x0, y1, z0 }, { x1, y1, z0 } }  // -Z
        };

        float[] outVerts = new float[24 * 9];
        int[] outIndices = new int[36];
        for (int f = 0; f < 6; f++) {
            int baseV = f * 4;
            float pbF = Float.intBitsToFloat(bestPart[f]);
            for (int c = 0; c < 4; c++) {
                int vo = (baseV + c) * 9;
                outVerts[vo]     = quads[f][c][0];
                outVerts[vo + 1] = quads[f][c][1];
                outVerts[vo + 2] = quads[f][c][2];
                outVerts[vo + 3] = dirs[f][0];
                outVerts[vo + 4] = dirs[f][1];
                outVerts[vo + 5] = dirs[f][2];
                outVerts[vo + 6] = bestU[f];
                outVerts[vo + 7] = bestV[f];
                outVerts[vo + 8] = pbF;
            }
            int io = f * 6;
            outIndices[io]     = baseV;
            outIndices[io + 1] = baseV + 1;
            outIndices[io + 2] = baseV + 2;
            outIndices[io + 3] = baseV;
            outIndices[io + 4] = baseV + 2;
            outIndices[io + 5] = baseV + 3;
        }
        return new MeshPair(outVerts, outIndices);
    }

    private static int sampleAlpha(byte[] rgba, int stridePx, int w, int h, float u, float v) {
        if (rgba == null || w <= 0 || h <= 0) return 255;
        float fu = Math.max(0.0f, Math.min(1.0f, u));
        float fv = Math.max(0.0f, Math.min(1.0f, v));
        int px = Math.min(w - 1, (int) (fu * (w - 1)));
        int py = Math.min(h - 1, (int) (fv * (h - 1)));
        int off = (py * stridePx + px) * 4 + 3;
        if (off < 0 || off >= rgba.length) return 255;
        return rgba[off] & 0xFF;
    }

    private static int clampSigned(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private RuntimeLodBuilder() {}
}
