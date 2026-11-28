package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL43;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;
import viewpoint.platform.Pool;

/**
 * 28-byte quantized ShellArena vertex format (vs vanilla 40 bytes = 30% Shell VRAM reduction).
 * Vertex layout (stride = 28 bytes):
 *   0..5   : aPos    3 x GL_SHORT (unnormalized, fixed-point /256.0 = 3.9mm precision, [-127.99..127.99])
 *   6..7   : aFill   1 x GL_HALF_FLOAT
 *   8..11  : aUv     2 x GL_HALF_FLOAT
 *   12..19 : aRect   4 x GL_UNSIGNED_SHORT (normalized)
 *   20..23 : aNormal 3 x GL_BYTE (normalized) + 1 pad byte
 *   24..27 : aFlags  1 x GL_INT (integer)
 */
public final class ShellQuantizer {

    public static final int VANILLA_STRIDE = 40;
    public static final int QUANTIZED_STRIDE = 28;
    private static final int GL_HALF_FLOAT = 0x140B;
    private static final long PAGE_BYTES_CAP = 67_108_864L;

    private static volatile Boolean latchedActive = null;

    private static final ThreadLocal<ByteBuffer> TLS_PACKED = new ThreadLocal<>();
    private static final ThreadLocal<Integer> TLS_UPLOAD_SLOT = new ThreadLocal<>();

    private static final AtomicLong shellsQuantized = new AtomicLong();
    private static final AtomicLong bytesSaved = new AtomicLong();
    private static final AtomicBoolean loggedShaderPatch = new AtomicBoolean(false);

    // Cached reflection into viewpoint.render.ShellArena, Ranges, Page, QuadIndices
    private static volatile boolean refReady = false;
    private static Field fPageVertices, fPages, fPageSlot, fPageVbo, fPageFree, fPageUsed;
    private static Method mNewPage, mMadeBytes, mRangesTake, mQuadIndicesReaching;

    public static boolean isActive() {
        Boolean b = latchedActive;
        if (b == null) {
            synchronized (ShellQuantizer.class) {
                if (latchedActive == null) {
                    latchedActive = OptimizerConfig.shellQuantizationEnabled;
                }
                b = latchedActive;
            }
        }
        return b;
    }

    public static String telemetrySummary() {
        long n = shellsQuantized.get();
        long savedMiB = bytesSaved.get() >> 20;
        return "shellQ=" + (isActive() ? n + "/-" + savedMiB + "M" : "OFF");
    }

    public static String patchFarShellVertexShader(String name, String src) {
        if (!isActive() || src == null || name == null) {
            return src;
        }
        boolean isIris = name.endsWith("far_shell_vertex.glsl");
        if (!name.endsWith("far_shell.vert") && !isIris) {
            return src;
        }
        if (src.contains("qPos = aPos * 0.00390625")) {
            return src;
        }
        String originExpr = isIris ? "shellOrigin.xyz" : "origin.xyz";
        String target = "  vLocal = vec3(-aPos.x, aPos.y, -aPos.z);\n  vPos = aPos + " + originExpr + ";";
        String targetCr = "  vLocal = vec3(-aPos.x, aPos.y, -aPos.z);\r\n  vPos = aPos + " + originExpr + ";";
        String repl = "  vec3 qPos = aPos * 0.00390625;\n  vLocal = vec3(-qPos.x, qPos.y, -qPos.z);\n  vPos = qPos + " + originExpr + ";";
        String patched = src.contains(targetCr) ? src.replace(targetCr, repl) : src.replace(target, repl);
        if (!patched.equals(src) && loggedShaderPatch.compareAndSet(false, true)) {
            System.out.println("[PZViewpointOptimizer] Patched " + name + ": 28B quantized shell vertices active (30% Shell VRAM saved)");
        }
        return patched;
    }

    /**
     * Pure deterministic quantized vertex packer (tested directly by VerifyAllV4).
     * Expects 14 floats per vertex in src (pos3, uv2, rect4, normal3, fill1, flagsBits1).
     */
    public static ByteBuffer packQuantized(FloatBuffer src) {
        int verts = src.remaining() / 14;
        ByteBuffer out = MemoryUtil.memAlloc(verts * QUANTIZED_STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        int base = src.position();
        for (int i = 0; i < verts; i++) {
            int p = base + i * 14;
            // 0..5: aPos (3 x GL_SHORT, 1/256m fixed point)
            out.putShort(quantPos(src.get(p)));
            out.putShort(quantPos(src.get(p + 1)));
            out.putShort(quantPos(src.get(p + 2)));
            // 6..7: aFill (1 x GL_HALF_FLOAT)
            out.putShort(Float.floatToFloat16(src.get(p + 12)));
            // 8..11: aUv (2 x GL_HALF_FLOAT)
            out.putShort(Float.floatToFloat16(src.get(p + 3)));
            out.putShort(Float.floatToFloat16(src.get(p + 4)));
            // 12..19: aRect (4 x GL_UNSIGNED_SHORT normalized)
            for (int k = 5; k < 9; k++) {
                float cl = Math.max(0.0F, Math.min(1.0F, src.get(p + k)));
                out.putShort((short) Math.round(cl * 65535.0F));
            }
            // 20..23: aNormal (3 x GL_BYTE normalized + 1 pad)
            for (int k = 9; k < 12; k++) {
                float cl = Math.max(-1.0F, Math.min(1.0F, src.get(p + k)));
                out.put((byte) Math.round(cl * 127.0F));
            }
            out.put((byte) 0);
            // 24..27: aFlags (raw int bits)
            out.putInt(Float.floatToRawIntBits(src.get(p + 13)));
        }
        out.flip();
        shellsQuantized.incrementAndGet();
        bytesSaved.addAndGet((long) verts * (VANILLA_STRIDE - QUANTIZED_STRIDE));
        return out;
    }

    private static short quantPos(float v) {
        float cl = Math.max(-127.99F, Math.min(127.99F, v));
        int iv = Math.round(cl * 256.0F);
        if (iv < Short.MIN_VALUE) iv = Short.MIN_VALUE;
        if (iv > Short.MAX_VALUE) iv = Short.MAX_VALUE;
        return (short) iv;
    }

    public static boolean tryEnterPack(FloatBuffer src) {
        if (!isActive() || src == null) {
            return false;
        }
        TLS_PACKED.set(packQuantized(src));
        return true;
    }

    public static ByteBuffer exitPack(ByteBuffer vanillaRet) {
        ByteBuffer q = TLS_PACKED.get();
        if (q != null) {
            TLS_PACKED.remove();
            return q;
        }
        return vanillaRet;
    }

    private static void ensureReflection() throws Exception {
        if (refReady) {
            return;
        }
        synchronized (ShellQuantizer.class) {
            if (refReady) {
                return;
            }
            Class<?> saCls = Class.forName("viewpoint.render.ShellArena");
            fPageVertices = saCls.getDeclaredField("pageVertices"); fPageVertices.setAccessible(true);
            fPages = saCls.getDeclaredField("pages"); fPages.setAccessible(true);
            mNewPage = saCls.getDeclaredMethod("newPage", int.class); mNewPage.setAccessible(true);
            mMadeBytes = saCls.getDeclaredMethod("madeBytes"); mMadeBytes.setAccessible(true);

            Class<?> pageCls = Class.forName("viewpoint.render.ShellArena$Page");
            fPageSlot = pageCls.getDeclaredField("slot"); fPageSlot.setAccessible(true);
            fPageVbo = pageCls.getDeclaredField("vertexBuffer"); fPageVbo.setAccessible(true);
            fPageFree = pageCls.getDeclaredField("free"); fPageFree.setAccessible(true);
            fPageUsed = pageCls.getDeclaredField("used"); fPageUsed.setAccessible(true);

            Class<?> rngCls = Class.forName("viewpoint.render.Ranges");
            mRangesTake = rngCls.getDeclaredMethod("take", int.class); mRangesTake.setAccessible(true);

            Class<?> qiCls = Class.forName("viewpoint.render.QuadIndices");
            mQuadIndicesReaching = qiCls.getDeclaredMethod("reaching", int.class); mQuadIndicesReaching.setAccessible(true);

            refReady = true;
        }
    }

    public static long quantizedPageBytes() {
        try {
            ensureReflection();
            int pv = fPageVertices.getInt(null);
            return pv * (long) QUANTIZED_STRIDE;
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static boolean tryEnterUpload(ByteBuffer buf, int vertexCount) {
        if (!isActive() || buf == null) {
            return false;
        }
        try {
            ensureReflection();
            int pv = fPageVertices.getInt(null);
            if (pv == 0) {
                pv = (int) Math.min(PAGE_BYTES_CAP, Pool.SHELL.cap()) / QUANTIZED_STRIDE;
                fPageVertices.setInt(null, pv);
            }
            long pageBytes = pv * (long) QUANTIZED_STRIDE;
            int maxPages = (int) Math.max(1L, Pool.SHELL.cap() / pageBytes);

            Object pagesArr = fPages.get(null);
            int curLen = Array.getLength(pagesArr);
            if (maxPages > curLen) {
                Object grown = Array.newInstance(pagesArr.getClass().getComponentType(), maxPages);
                System.arraycopy(pagesArr, 0, grown, 0, curLen);
                fPages.set(null, grown);
                pagesArr = grown;
                curLen = maxPages;
            }

            mQuadIndicesReaching.invoke(null, vertexCount / 4);

            Object chosenPage = null;
            int offsetVert = -1;
            for (int i = 0; i < curLen && offsetVert < 0; i++) {
                Object pg = Array.get(pagesArr, i);
                if (pg != null) {
                    offsetVert = (int) mRangesTake.invoke(fPageFree.get(pg), vertexCount);
                    if (offsetVert >= 0) {
                        chosenPage = pg;
                    }
                }
            }

            long made = (long) mMadeBytes.invoke(null);
            for (int i = 0; i < curLen && offsetVert < 0 && vertexCount <= pv; i++) {
                if (Array.get(pagesArr, i) == null && made + pageBytes <= Pool.SHELL.cap()) {
                    Object pg = mNewPage.invoke(null, i);
                    offsetVert = (int) mRangesTake.invoke(fPageFree.get(pg), vertexCount);
                    if (offsetVert >= 0) {
                        chosenPage = pg;
                    }
                    break;
                }
            }

            if (offsetVert < 0 || chosenPage == null) {
                TLS_UPLOAD_SLOT.set(-1);
                return true;
            }

            int vbo = fPageVbo.getInt(chosenPage);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, (long) offsetVert * QUANTIZED_STRIDE, buf);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

            int used = fPageUsed.getInt(chosenPage);
            fPageUsed.setInt(chosenPage, used + vertexCount);
            int slot = fPageSlot.getInt(chosenPage);
            TLS_UPLOAD_SLOT.set(slot * pv + offsetVert);
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][ShellQ] Upload fallback error: " + t);
            return false;
        }
    }

    public static int exitUpload(int vanillaRet) {
        Integer slot = TLS_UPLOAD_SLOT.get();
        if (slot != null) {
            TLS_UPLOAD_SLOT.remove();
            return slot;
        }
        return vanillaRet;
    }

    public static boolean tryPointQuantizedAttributes(int vao, int vbo) {
        if (!isActive()) {
            return false;
        }
        try {
            ensureReflection();
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);

            for (int i = 0; i <= 5; i++) {
                GL20.glEnableVertexAttribArray(i);
            }

            GL20.glVertexAttribPointer(0, 3, GL11.GL_SHORT, false, QUANTIZED_STRIDE, 0L);          // aPos
            GL20.glVertexAttribPointer(1, 2, GL_HALF_FLOAT, false, QUANTIZED_STRIDE, 8L);          // aUv
            GL20.glVertexAttribPointer(2, 4, GL11.GL_UNSIGNED_SHORT, true, QUANTIZED_STRIDE, 12L); // aRect
            GL20.glVertexAttribPointer(3, 3, GL11.GL_BYTE, true, QUANTIZED_STRIDE, 20L);           // aNormal
            GL20.glVertexAttribPointer(4, 1, GL_HALF_FLOAT, false, QUANTIZED_STRIDE, 6L);          // aFill
            GL30.glVertexAttribIPointer(5, 1, GL11.GL_INT, QUANTIZED_STRIDE, 24L);                 // aFlags

            int ebo = (int) mQuadIndicesReaching.invoke(null, 0);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ebo);

            GL20.glEnableVertexAttribArray(6);
            GL43.glVertexAttribIFormat(6, 1, GL11.GL_INT, 0);
            GL43.glVertexAttribBinding(6, 6);
            GL43.glVertexBindingDivisor(6, 1);

            GL30.glBindVertexArray(0);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][ShellQ] pointAttributes fallback error: " + t);
            return false;
        }
    }

    private ShellQuantizer() {}
}
