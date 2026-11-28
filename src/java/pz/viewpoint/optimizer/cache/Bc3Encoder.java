package pz.viewpoint.optimizer.cache;

/**
 * Pure-Java BC3 / DXT5 (GL_COMPRESSED_RGBA_S3TC_DXT5_EXT) fallback encoder & decoder
 * for GPUs/drivers lacking ARB_texture_compression_bptc (4x VRAM savings matching BC7 byte size).
 */
public final class Bc3Encoder {

    public static int encodedByteSize(int w, int h) {
        return Math.max(1, (w + 3) >> 2) * Math.max(1, (h + 3) >> 2) * 16;
    }

    public static byte[] encodeImage(byte[] rgba, int width, int height) {
        int bw = Math.max(1, (width + 3) >> 2);
        int bh = Math.max(1, (height + 3) >> 2);
        byte[] out = new byte[bw * bh * 16];

        int[] r = new int[16];
        int[] g = new int[16];
        int[] b = new int[16];
        int[] a = new int[16];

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
                encodeBlock(r, g, b, a, out, outOff);
                outOff += 16;
            }
        }
        return out;
    }

    public static void encodeBlock(int[] r, int[] g, int[] b, int[] a, byte[] out, int outOff) {
        // 1. Alpha block (8 bytes): 8-level interpolated mode (a0 > a1) or uniform
        int minA = a[0], maxA = a[0];
        int minR = r[0], maxR = r[0], minG = g[0], maxG = g[0], minB = b[0], maxB = b[0];
        for (int i = 1; i < 16; i++) {
            if (a[i] < minA) minA = a[i]; else if (a[i] > maxA) maxA = a[i];
            if (r[i] < minR) minR = r[i]; else if (r[i] > maxR) maxR = r[i];
            if (g[i] < minG) minG = g[i]; else if (g[i] > maxG) maxG = g[i];
            if (b[i] < minB) minB = b[i]; else if (b[i] > maxB) maxB = b[i];
        }

        out[outOff] = (byte) maxA;
        out[outOff + 1] = (byte) minA;
        long aBits = 0L;
        if (maxA > minA) {
            int[] pal = new int[8];
            pal[0] = maxA;
            pal[1] = minA;
            for (int k = 1; k <= 6; k++) {
                pal[1 + k] = ((7 - k) * maxA + k * minA) / 7;
            }
            for (int i = 0; i < 16; i++) {
                int bestIdx = 0;
                int bestD = Integer.MAX_VALUE;
                for (int k = 0; k < 8; k++) {
                    int d = Math.abs(a[i] - pal[k]);
                    if (d < bestD) {
                        bestD = d;
                        bestIdx = k;
                    }
                }
                aBits |= ((long) bestIdx) << (i * 3);
            }
        }
        for (int i = 0; i < 6; i++) {
            out[outOff + 2 + i] = (byte) ((aBits >>> (i * 8)) & 0xFFL);
        }

        // 2. Color block (8 bytes): RGB565 endpoints
        int c0 = rgb565(maxR, maxG, maxB);
        int c1 = rgb565(minR, minG, minB);
        if (c0 < c1) {
            int t = c0; c0 = c1; c1 = t;
        }
        out[outOff + 8] = (byte) (c0 & 0xFF);
        out[outOff + 9] = (byte) ((c0 >>> 8) & 0xFF);
        out[outOff + 10] = (byte) (c1 & 0xFF);
        out[outOff + 11] = (byte) ((c1 >>> 8) & 0xFF);

        int[] cr = new int[4], cg = new int[4], cb = new int[4];
        decodeRgb565(c0, cr, cg, cb, 0);
        decodeRgb565(c1, cr, cg, cb, 1);
        if (c0 > c1) {
            cr[2] = (2 * cr[0] + cr[1]) / 3; cg[2] = (2 * cg[0] + cg[1]) / 3; cb[2] = (2 * cb[0] + cb[1]) / 3;
            cr[3] = (cr[0] + 2 * cr[1]) / 3; cg[3] = (cg[0] + 2 * cg[1]) / 3; cb[3] = (cb[0] + 2 * cb[1]) / 3;
        } else {
            cr[2] = (cr[0] + cr[1]) / 2; cg[2] = (cg[0] + cg[1]) / 2; cb[2] = (cb[0] + cb[1]) / 2;
            cr[3] = 0; cg[3] = 0; cb[3] = 0;
        }

        int cBits = 0;
        if (c0 != c1) {
            int maxCnt = (c0 > c1) ? 4 : 3;
            for (int i = 0; i < 16; i++) {
                int best = 0;
                int bestD = Integer.MAX_VALUE;
                for (int k = 0; k < maxCnt; k++) {
                    int dr = r[i] - cr[k], dg = g[i] - cg[k], db = b[i] - cb[k];
                    int d = dr * dr + dg * dg + db * db;
                    if (d < bestD) {
                        bestD = d;
                        best = k;
                    }
                }
                cBits |= (best << (i * 2));
            }
        }
        out[outOff + 12] = (byte) (cBits & 0xFF);
        out[outOff + 13] = (byte) ((cBits >>> 8) & 0xFF);
        out[outOff + 14] = (byte) ((cBits >>> 16) & 0xFF);
        out[outOff + 15] = (byte) ((cBits >>> 24) & 0xFF);
    }

    public static void decodeBlock(byte[] bc3, int off, byte[] outRgba64) {
        int a0 = bc3[off] & 0xFF;
        int a1 = bc3[off + 1] & 0xFF;
        int[] ap = new int[8];
        ap[0] = a0; ap[1] = a1;
        if (a0 > a1) {
            for (int k = 1; k <= 6; k++) ap[1 + k] = ((7 - k) * a0 + k * a1) / 7;
        } else {
            for (int k = 1; k <= 4; k++) ap[1 + k] = ((5 - k) * a0 + k * a1) / 5;
            ap[6] = 0; ap[7] = 255;
        }
        long aBits = 0L;
        for (int i = 0; i < 6; i++) {
            aBits |= ((long) bc3[off + 2 + i] & 0xFFL) << (i * 8);
        }

        int c0 = (bc3[off + 8] & 0xFF) | ((bc3[off + 9] & 0xFF) << 8);
        int c1 = (bc3[off + 10] & 0xFF) | ((bc3[off + 11] & 0xFF) << 8);
        int[] cr = new int[4], cg = new int[4], cb = new int[4];
        decodeRgb565(c0, cr, cg, cb, 0);
        decodeRgb565(c1, cr, cg, cb, 1);
        if (c0 > c1) {
            cr[2] = (2 * cr[0] + cr[1]) / 3; cg[2] = (2 * cg[0] + cg[1]) / 3; cb[2] = (2 * cb[0] + cb[1]) / 3;
            cr[3] = (cr[0] + 2 * cr[1]) / 3; cg[3] = (cg[0] + 2 * cg[1]) / 3; cb[3] = (cb[0] + 2 * cb[1]) / 3;
        } else {
            cr[2] = (cr[0] + cr[1]) / 2; cg[2] = (cg[0] + cg[1]) / 2; cb[2] = (cb[0] + cb[1]) / 2;
            cr[3] = 0; cg[3] = 0; cb[3] = 0;
        }
        int cBits = (bc3[off + 12] & 0xFF)
            | ((bc3[off + 13] & 0xFF) << 8)
            | ((bc3[off + 14] & 0xFF) << 16)
            | ((bc3[off + 15] & 0xFF) << 24);

        for (int i = 0; i < 16; i++) {
            int ci = (cBits >>> (i * 2)) & 3;
            int ai = (int) ((aBits >>> (i * 3)) & 7L);
            int o = i << 2;
            outRgba64[o] = (byte) cr[ci];
            outRgba64[o + 1] = (byte) cg[ci];
            outRgba64[o + 2] = (byte) cb[ci];
            outRgba64[o + 3] = (byte) ap[ai];
        }
    }

    private static int rgb565(int r, int g, int b) {
        return ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
    }

    private static void decodeRgb565(int c, int[] r, int[] g, int[] b, int idx) {
        int r5 = (c >>> 11) & 0x1F;
        int g6 = (c >>> 5) & 0x3F;
        int b5 = c & 0x1F;
        r[idx] = (r5 << 3) | (r5 >>> 2);
        g[idx] = (g6 << 2) | (g6 >>> 4);
        b[idx] = (b5 << 3) | (b5 >>> 2);
    }

    private Bc3Encoder() {}
}
