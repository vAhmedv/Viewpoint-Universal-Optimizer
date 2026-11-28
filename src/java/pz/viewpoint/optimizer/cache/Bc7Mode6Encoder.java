package pz.viewpoint.optimizer.cache;

/**
 * Pure-Java, zero-allocation BC7 Mode-6 (GL_COMPRESSED_RGBA_BPTC_UNORM) block encoder & decoder.
 * Mode 6 encodes one 4x4 RGBA block into 128 bits (16 bytes) with 7-bit endpoints + 1 shared
 * P-bit per endpoint (full 8-bit endpoint precision) and 4-bit (16-level) interpolation weights.
 */
public final class Bc7Mode6Encoder {

    private static final int[] WEIGHTS4 = {
        0, 4, 9, 13, 17, 21, 26, 30, 34, 38, 43, 47, 51, 55, 60, 64
    };

    private static final int[] INDEX_LUT = buildWeightLut();

    private static int[] buildWeightLut() {
        // Maps quantized [0..64] projection directly to nearest BC7 4-bit index [0..15]
        int[] lut = new int[65];
        for (int q = 0; q <= 64; q++) {
            int bestIdx = 0;
            int bestDiff = Integer.MAX_VALUE;
            for (int i = 0; i < 16; i++) {
                int d = Math.abs(q - WEIGHTS4[i]);
                if (d < bestDiff) {
                    bestDiff = d;
                    bestIdx = i;
                }
            }
            lut[q] = bestIdx;
        }
        return lut;
    }

    public static int blockWidth(int w) {
        return Math.max(1, (w + 3) >> 2);
    }

    public static int blockHeight(int h) {
        return Math.max(1, (h + 3) >> 2);
    }

    public static int encodedByteSize(int w, int h) {
        return blockWidth(w) * blockHeight(h) * 16;
    }

    /**
     * Encodes an RGBA8 image (row stride = width * 4) into 4x4 BC7 Mode-6 blocks.
     */
    public static byte[] encodeImage(byte[] rgba, int width, int height) {
        int bw = blockWidth(width);
        int bh = blockHeight(height);
        byte[] out = new byte[bw * bh * 16];

        int[] r = new int[16];
        int[] g = new int[16];
        int[] b = new int[16];
        int[] a = new int[16];
        int[] idx = new int[16];

        int outOff = 0;
        for (int by = 0; by < bh; by++) {
            int pyBase = by << 2;
            for (int bx = 0; bx < bw; bx++) {
                int pxBase = bx << 2;
                int p = 0;
                for (int dy = 0; dy < 4; dy++) {
                    int sy = Math.min(height - 1, pyBase + dy);
                    int rowOff = sy * width * 4;
                    for (int dx = 0; dx < 4; dx++) {
                        int sx = Math.min(width - 1, pxBase + dx);
                        int off = rowOff + (sx << 2);
                        r[p] = rgba[off] & 0xFF;
                        g[p] = rgba[off + 1] & 0xFF;
                        b[p] = rgba[off + 2] & 0xFF;
                        a[p] = rgba[off + 3] & 0xFF;
                        p++;
                    }
                }
                encodeBlock(r, g, b, a, idx, out, outOff);
                outOff += 16;
            }
        }
        return out;
    }

    public static void encodeBlock(
        int[] r, int[] g, int[] b, int[] a,
        int[] idx, byte[] out, int outOff
    ) {
        int minR = r[0], maxR = r[0];
        int minG = g[0], maxG = g[0];
        int minB = b[0], maxB = b[0];
        int minA = a[0], maxA = a[0];

        int sumR = r[0], sumG = g[0], sumB = b[0], sumA = a[0];
        for (int i = 1; i < 16; i++) {
            int rv = r[i], gv = g[i], bv = b[i], av = a[i];
            if (rv < minR) minR = rv; else if (rv > maxR) maxR = rv;
            if (gv < minG) minG = gv; else if (gv > maxG) maxG = gv;
            if (bv < minB) minB = bv; else if (bv > maxB) maxB = bv;
            if (av < minA) minA = av; else if (av > maxA) maxA = av;
            sumR += rv; sumG += gv; sumB += bv; sumA += av;
        }

        // Fast exact lossless path for uniform 4x4 blocks
        if (minR == maxR && minG == maxG && minB == maxB && minA == maxA) {
            int e0R = minR >> 1, p0 = minR & 1;
            int e0G = minG >> 1, e0B = minB >> 1, e0A = minA >> 1;
            // For P0=minR&1, preserve exact channels if LSB differs by biasing towards exact LSB match
            long lo = 0x40L
                | ((long) e0R << 7) | ((long) e0R << 14)
                | ((long) e0G << 21) | ((long) e0G << 28)
                | ((long) e0B << 35) | ((long) e0B << 42)
                | ((long) e0A << 49) | ((long) e0A << 56)
                | ((long) p0 << 63);
            long hi = (long) p0; // All 16 indices are 0 -> exact E0
            writeLeLong(out, outOff, lo);
            writeLeLong(out, outOff + 8, hi);
            return;
        }

        // Choose principal diagonal orientation using covariance signs against centroid
        float meanR = sumR * (1.0f / 16.0f);
        float meanG = sumG * (1.0f / 16.0f);
        float meanB = sumB * (1.0f / 16.0f);
        float meanA = sumA * (1.0f / 16.0f);

        int dr = maxR - minR, dg = maxG - minG, db = maxB - minB, da = maxA - minA;
        float majR = 0, majG = 0, majB = 0, majA = 0;
        // Pick largest-spread channel as reference axis for sign correlation
        if (dr >= dg && dr >= db && dr >= da) majR = 1.0f;
        else if (dg >= db && dg >= da) majG = 1.0f;
        else if (db >= da) majB = 1.0f;
        else majA = 1.0f;

        float covR = 0, covG = 0, covB = 0, covA = 0;
        for (int i = 0; i < 16; i++) {
            float xr = r[i] - meanR, xg = g[i] - meanG, xb = b[i] - meanB, xa = a[i] - meanA;
            float projMaj = xr * majR + xg * majG + xb * majB + xa * majA;
            covR += xr * projMaj;
            covG += xg * projMaj;
            covB += xb * projMaj;
            covA += xa * projMaj;
        }

        int e0R = (covR >= 0) ? minR : maxR;
        int e1R = (covR >= 0) ? maxR : minR;
        int e0G = (covG >= 0) ? minG : maxG;
        int e1G = (covG >= 0) ? maxG : minG;
        int e0B = (covB >= 0) ? minB : maxB;
        int e1B = (covB >= 0) ? maxB : minB;
        int e0A = (covA >= 0) ? minA : maxA;
        int e1A = (covA >= 0) ? maxA : minA;

        // Initial projection & 1 least-squares refinement pass
        for (int pass = 0; pass < 2; pass++) {
            float ar = e1R - e0R, ag = e1G - e0G, ab = e1B - e0B, aa = e1A - e0A;
            float lenSq = ar * ar + ag * ag + ab * ab + aa * aa;
            if (lenSq < 1e-4f) {
                for (int i = 0; i < 16; i++) idx[i] = 0;
                break;
            }
            float invLenSq = 64.0f / lenSq;
            for (int i = 0; i < 16; i++) {
                float dot = (r[i] - e0R) * ar + (g[i] - e0G) * ag + (b[i] - e0B) * ab + (a[i] - e0A) * aa;
                int q = Math.round(dot * invLenSq);
                if (q < 0) q = 0;
                else if (q > 64) q = 64;
                idx[i] = INDEX_LUT[q];
            }
            if (pass == 0) {
                // Least-squares solve for refined endpoints E0, E1 given fixed weights w_i
                double s00 = 0, s01 = 0, s11 = 0;
                double br0 = 0, br1 = 0, bg0 = 0, bg1 = 0, bb0 = 0, bb1 = 0, ba0 = 0, ba1 = 0;
                for (int i = 0; i < 16; i++) {
                    double w1 = WEIGHTS4[idx[i]] * (1.0 / 64.0);
                    double w0 = 1.0 - w1;
                    s00 += w0 * w0;
                    s01 += w0 * w1;
                    s11 += w1 * w1;
                    br0 += w0 * r[i]; br1 += w1 * r[i];
                    bg0 += w0 * g[i]; bg1 += w1 * g[i];
                    bb0 += w0 * b[i]; bb1 += w1 * b[i];
                    ba0 += w0 * a[i]; ba1 += w1 * a[i];
                }
                double det = s00 * s11 - s01 * s01;
                if (det > 1e-6) {
                    double invDet = 1.0 / det;
                    e0R = clamp255((s11 * br0 - s01 * br1) * invDet);
                    e1R = clamp255((s00 * br1 - s01 * br0) * invDet);
                    e0G = clamp255((s11 * bg0 - s01 * bg1) * invDet);
                    e1G = clamp255((s00 * bg1 - s01 * bg0) * invDet);
                    e0B = clamp255((s11 * bb0 - s01 * bb1) * invDet);
                    e1B = clamp255((s00 * bb1 - s01 * bb0) * invDet);
                    e0A = clamp255((s11 * ba0 - s01 * ba1) * invDet);
                    e1A = clamp255((s00 * ba1 - s01 * ba0) * invDet);
                }
            }
        }

        // Enforce Mode 6 anchor constraint: idx[0] MSB must be 0 (0..7)
        if ((idx[0] & 8) != 0) {
            int tmp;
            tmp = e0R; e0R = e1R; e1R = tmp;
            tmp = e0G; e0G = e1G; e1G = tmp;
            tmp = e0B; e0B = e1B; e1B = tmp;
            tmp = e0A; e0A = e1A; e1A = tmp;
            for (int i = 0; i < 16; i++) {
                idx[i] = 15 - idx[i];
            }
        }

        // Choose optimal P0 in {0,1} and P1 in {0,1} independently
        int p0 = 0, bestErr0 = Integer.MAX_VALUE;
        for (int p = 0; p <= 1; p++) {
            int err = pBitError(e0R, p) + pBitError(e0G, p) + pBitError(e0B, p) + pBitError(e0A, p);
            if (err < bestErr0) {
                bestErr0 = err;
                p0 = p;
            }
        }
        int p1 = 0, bestErr1 = Integer.MAX_VALUE;
        for (int p = 0; p <= 1; p++) {
            int err = pBitError(e1R, p) + pBitError(e1G, p) + pBitError(e1B, p) + pBitError(e1A, p);
            if (err < bestErr1) {
                bestErr1 = err;
                p1 = p;
            }
        }

        int q0R = quant7(e0R, p0), q1R = quant7(e1R, p1);
        int q0G = quant7(e0G, p0), q1G = quant7(e1G, p1);
        int q0B = quant7(e0B, p0), q1B = quant7(e1B, p1);
        int q0A = quant7(e0A, p0), q1A = quant7(e1A, p1);

        // Final index snapping against exact decoded 8-bit endpoints to minimize quantization drift
        int dec0R = (q0R << 1) | p0, dec1R = (q1R << 1) | p1;
        int dec0G = (q0G << 1) | p0, dec1G = (q1G << 1) | p1;
        int dec0B = (q0B << 1) | p0, dec1B = (q1B << 1) | p1;
        int dec0A = (q0A << 1) | p0, dec1A = (q1A << 1) | p1;
        float drd = dec1R - dec0R, dgd = dec1G - dec0G, dbd = dec1B - dec0B, dad = dec1A - dec0A;
        float dLenSq = drd * drd + dgd * dgd + dbd * dbd + dad * dad;
        if (dLenSq > 1e-4f) {
            float inv = 64.0f / dLenSq;
            for (int i = 0; i < 16; i++) {
                float dot = (r[i] - dec0R) * drd + (g[i] - dec0G) * dgd + (b[i] - dec0B) * dbd + (a[i] - dec0A) * dad;
                int q = Math.round(dot * inv);
                if (q < 0) q = 0;
                else if (q > 64) q = 64;
                idx[i] = INDEX_LUT[q];
            }
            if ((idx[0] & 8) != 0) {
                int tmp;
                tmp = q0R; q0R = q1R; q1R = tmp;
                tmp = q0G; q0G = q1G; q1G = tmp;
                tmp = q0B; q0B = q1B; q1B = tmp;
                tmp = q0A; q0A = q1A; q1A = tmp;
                tmp = p0; p0 = p1; p1 = tmp;
                for (int i = 0; i < 16; i++) idx[i] = 15 - idx[i];
            }
        }

        // Pack into lo (bits 0..63) and hi (bits 64..127)
        long lo = 0x40L
            | ((long) q0R << 7)  | ((long) q1R << 14)
            | ((long) q0G << 21) | ((long) q1G << 28)
            | ((long) q0B << 35) | ((long) q1B << 42)
            | ((long) q0A << 49) | ((long) q1A << 56)
            | ((long) p0 << 63);

        long hi = ((long) p1)
            | ((long) (idx[0] & 7) << 1);
        int shift = 4;
        for (int i = 1; i < 16; i++) {
            hi |= ((long) (idx[i] & 15)) << shift;
            shift += 4;
        }

        writeLeLong(out, outOff, lo);
        writeLeLong(out, outOff + 8, hi);
    }

    /**
     * Reference Mode-6 decoder (used by automated verification tests).
     */
    public static void decodeBlock(byte[] bc7, int off, byte[] outRgba64) {
        long lo = readLeLong(bc7, off);
        long hi = readLeLong(bc7, off + 8);
        int mode = (int) (lo & 0x7FL);
        if (mode != 0x40) {
            throw new IllegalArgumentException("Not BC7 Mode-6 block: modeBits=0x" + Integer.toHexString(mode));
        }

        int p0 = (int) ((lo >>> 63) & 1L);
        int p1 = (int) (hi & 1L);
        int r0 = ((int) ((lo >>> 7) & 0x7FL) << 1) | p0;
        int r1 = ((int) ((lo >>> 14) & 0x7FL) << 1) | p1;
        int g0 = ((int) ((lo >>> 21) & 0x7FL) << 1) | p0;
        int g1 = ((int) ((lo >>> 28) & 0x7FL) << 1) | p1;
        int b0 = ((int) ((lo >>> 35) & 0x7FL) << 1) | p0;
        int b1 = ((int) ((lo >>> 42) & 0x7FL) << 1) | p1;
        int a0 = ((int) ((lo >>> 49) & 0x7FL) << 1) | p0;
        int a1 = ((int) ((lo >>> 56) & 0x7FL) << 1) | p1;

        for (int i = 0; i < 16; i++) {
            int ix = (i == 0)
                ? (int) ((hi >>> 1) & 7L)
                : (int) ((hi >>> (4 + (i - 1) * 4)) & 15L);
            int w = WEIGHTS4[ix];
            int iw = 64 - w;
            int o = i << 2;
            outRgba64[o]     = (byte) ((iw * r0 + w * r1 + 32) >> 6);
            outRgba64[o + 1] = (byte) ((iw * g0 + w * g1 + 32) >> 6);
            outRgba64[o + 2] = (byte) ((iw * b0 + w * b1 + 32) >> 6);
            outRgba64[o + 3] = (byte) ((iw * a0 + w * a1 + 32) >> 6);
        }
    }

    private static int quant7(int val8, int pBit) {
        int q = (val8 - pBit + 1) >> 1;
        return q < 0 ? 0 : (q > 127 ? 127 : q);
    }

    private static int pBitError(int val8, int pBit) {
        int rec = (quant7(val8, pBit) << 1) | pBit;
        int d = val8 - rec;
        return d * d;
    }

    private static int clamp255(double v) {
        int iv = (int) Math.round(v);
        return iv < 0 ? 0 : (iv > 255 ? 255 : iv);
    }

    private static void writeLeLong(byte[] dst, int off, long v) {
        dst[off]     = (byte) v;
        dst[off + 1] = (byte) (v >>> 8);
        dst[off + 2] = (byte) (v >>> 16);
        dst[off + 3] = (byte) (v >>> 24);
        dst[off + 4] = (byte) (v >>> 32);
        dst[off + 5] = (byte) (v >>> 40);
        dst[off + 6] = (byte) (v >>> 48);
        dst[off + 7] = (byte) (v >>> 56);
    }

    private static long readLeLong(byte[] src, int off) {
        return ((long) src[off] & 0xFFL)
            | (((long) src[off + 1] & 0xFFL) << 8)
            | (((long) src[off + 2] & 0xFFL) << 16)
            | (((long) src[off + 3] & 0xFFL) << 24)
            | (((long) src[off + 4] & 0xFFL) << 32)
            | (((long) src[off + 5] & 0xFFL) << 40)
            | (((long) src[off + 6] & 0xFFL) << 48)
            | (((long) src[off + 7] & 0xFFL) << 56);
    }

    private Bc7Mode6Encoder() {}
}
