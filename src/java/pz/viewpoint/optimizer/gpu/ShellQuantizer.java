package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL43;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;
import viewpoint.platform.Pool;
import viewpoint.render.FarGpu;
import zombie.core.textures.TextureID;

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
    private static final long KEPT_DISK_MAGIC = 0x56504F3238424331L; // "VPO28BC1"
    private static final int SHELL_FLAG_TREE_ATLAS = 128;
    private static final int MAX_TREE_ATLAS_CELLS = 512;

    private static volatile Boolean latchedActive = null;

    private static final ThreadLocal<ByteBuffer> TLS_PACKED = new ThreadLocal<>();
    private static final ThreadLocal<Integer> TLS_UPLOAD_SLOT = new ThreadLocal<>();
    private static final ThreadLocal<int[]> TLS_KEPT_CELLS = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> TLS_KEPT_READ_HANDLED = new ThreadLocal<>();
    private static final ThreadLocal<FarGpu.Shell> TLS_KEPT_READ_RESULT = new ThreadLocal<>();

    private static final AtomicLong shellsQuantized = new AtomicLong();
    private static final AtomicLong bytesSaved = new AtomicLong();
    private static final AtomicBoolean loggedShaderPatch = new AtomicBoolean(false);

    // Cached reflection into viewpoint.render.ShellArena, Ranges, Page, QuadIndices
    private static volatile boolean refReady = false;
    private static Field fPageVertices, fPages, fPageSlot, fPageVbo, fPageFree, fPageUsed;
    private static Method mNewPage, mMadeBytes, mRangesTake, mQuadIndicesReaching;

    // Cached reflection into viewpoint.render.FarGpu$Shell & TreeAtlas for disk KeptShell 28B support
    private static volatile boolean keptRefReady = false;
    private static Field fShellPacked;
    private static Method mTreeAtlasCellAt, mTreeAtlasShift;
    private static Constructor<FarGpu.Shell> ctorShellKept;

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

    public static void resetLatchForTest() {
        latchedActive = null;
        shellsQuantized.set(0L);
    }

    public static String telemetrySummary() {
        long n = shellsQuantized.get();
        long savedMiB = bytesSaved.get() >> 20;
        return "shellQ=" + (isActive() ? n + "/-" + savedMiB + "M" : "OFF");
    }

    private static final Pattern FAR_SHELL_STD_PATTERN = Pattern.compile(
        "([ \\t]*)vLocal\\s*=\\s*vec3\\(\\s*-aPos\\.x\\s*,\\s*aPos\\.y\\s*,\\s*-aPos\\.z\\s*\\)\\s*;\\R"
        + "[ \\t]*vPos\\s*=\\s*aPos\\s*\\+\\s*([^;]+);"
    );

    public static String patchFarShellVertexShader(String name, String src) {
        if (!isActive() || src == null || name == null) {
            return src;
        }
        String normName = name.replace('\\', '/');
        boolean isIris = normName.endsWith("far_shell_vertex.glsl");
        if (!normName.endsWith("far_shell.vert") && !isIris) {
            return src;
        }
        if (src.contains("qPos = aPos * 0.00390625") || src.contains("0.00390625")) {
            return src;
        }

        String patched = src;
        Matcher m = FAR_SHELL_STD_PATTERN.matcher(src);
        if (m.find()) {
            String indent = m.group(1);
            String originExpr = m.group(2).trim();
            String repl = Matcher.quoteReplacement(
                indent + "vec3 qPos = aPos * 0.00390625;\n"
                + indent + "vLocal = vec3(-qPos.x, qPos.y, -qPos.z);\n"
                + indent + "vPos = qPos + " + originExpr + ";"
            );
            patched = m.replaceFirst(repl);
        } else {
            // Custom ShaderPack fallback: scale every runtime aPos read inside void main()/fetchFarShell()
            int fnIdx = src.indexOf("fetchFarShell");
            if (fnIdx < 0) fnIdx = src.indexOf("void main");
            if (fnIdx >= 0) {
                int brace = src.indexOf('{', fnIdx);
                if (brace >= 0) {
                    String head = src.substring(0, brace + 1);
                    String body = src.substring(brace + 1).replaceAll("\\baPos\\b", "(aPos * 0.00390625)");
                    patched = head + body;
                }
            }
        }

        if (!patched.contains("0.00390625")) {
            // Fail safe: never upload 256x fixed-point shorts if shader scaling could not be verified
            if (shellsQuantized.get() == 0L) {
                latchedActive = Boolean.FALSE;
            }
            System.err.println("[PZViewpointOptimizer][ShellQ] Could not patch shader '" + name + "', falling back to 40B vanilla shell vertices.");
            return src;
        }
        if (loggedShaderPatch.compareAndSet(false, true)) {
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

    /** Mixes a 28-byte format tag into Viewpoint's ShellCache disk fingerprint so quantized caches never collide with 40B vanilla entries. */
    public static long mixQuantizedCacheKey(long vanillaKey) {
        if (vanillaKey == 0L || !isActive()) {
            return vanillaKey;
        }
        long h = (vanillaKey ^ KEPT_DISK_MAGIC) * -7046029254386353131L;
        h ^= (h >>> 29);
        return h == 0L ? 1L : h;
    }

    private static void ensureKeptShellReflection() throws Exception {
        if (keptRefReady) {
            return;
        }
        synchronized (ShellQuantizer.class) {
            if (keptRefReady) {
                return;
            }
            Field packedField = FarGpu.Shell.class.getDeclaredField("packed");
            packedField.setAccessible(true);
            fShellPacked = packedField;

            Constructor<FarGpu.Shell> ctor = FarGpu.Shell.class.getDeclaredConstructor(
                TextureID[].class, int[].class, int[].class, ByteBuffer.class, int.class
            );
            ctor.setAccessible(true);
            ctorShellKept = ctor;

            Class<?> taCls = Class.forName("viewpoint.render.TreeAtlas");
            Method cellAtMethod = taCls.getDeclaredMethod("cellAt", float.class, float.class);
            cellAtMethod.setAccessible(true);
            mTreeAtlasCellAt = cellAtMethod;

            Method shiftMethod = taCls.getDeclaredMethod("shift", int.class, int.class, int.class);
            shiftMethod.setAccessible(true);
            mTreeAtlasShift = shiftMethod;

            keptRefReady = true;
        }
    }

    /** Returns true when shell carries a 28-byte quantized packed vertex buffer. */
    public static boolean isQuantizedShell(FarGpu.Shell shell) {
        if (shell == null || shell.vertices <= 0) {
            return false;
        }
        try {
            ensureKeptShellReflection();
            ByteBuffer packed = (ByteBuffer) fShellPacked.get(shell);
            return packed != null && packed.limit() == shell.vertices * QUANTIZED_STRIDE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int adjustKeptShellBytes(FarGpu.Shell shell, int vanillaBytes) {
        if (!isQuantizedShell(shell)) {
            return vanillaBytes;
        }
        return vanillaBytes - shell.vertices * (VANILLA_STRIDE - QUANTIZED_STRIDE);
    }

    public static boolean tryEnterKeptShellCells(FarGpu.Shell shell) {
        if (!isActive() || !isQuantizedShell(shell)) {
            return false;
        }
        try {
            ensureKeptShellReflection();
            ByteBuffer packed = ((ByteBuffer) fShellPacked.get(shell)).duplicate().order(ByteOrder.LITTLE_ENDIAN);
            boolean[] seen = new boolean[MAX_TREE_ATLAS_CELLS];
            int count = 0;
            int verts = shell.vertices;
            for (int i = 0; i < verts; i++) {
                int off = i * QUANTIZED_STRIDE;
                if ((packed.getInt(off + 24) & SHELL_FLAG_TREE_ATLAS) == 0) {
                    continue;
                }
                int cell = treeAtlasCellAt(
                    Float.float16ToFloat(packed.getShort(off + 8)),
                    Float.float16ToFloat(packed.getShort(off + 10))
                );
                if (cell >= 0 && cell < seen.length && !seen[cell]) {
                    seen[cell] = true;
                    count++;
                }
            }
            int[] out = new int[count];
            int idx = 0;
            for (int c = 0; c < seen.length && idx < count; c++) {
                if (seen[c]) {
                    out[idx++] = c;
                }
            }
            TLS_KEPT_CELLS.set(out);
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][ShellQ] KeptShell.cells fallback error: " + t);
            return false;
        }
    }

    public static int[] exitKeptShellCells(int[] vanillaRet) {
        int[] out = TLS_KEPT_CELLS.get();
        if (out != null) {
            TLS_KEPT_CELLS.remove();
            return out;
        }
        return vanillaRet;
    }

    public static boolean tryEnterKeptShellRead(
            ByteBuffer src,
            IntFunction<TextureID> pageFn,
            IntUnaryOperator cellFn) {
        if (!isActive() || src == null) {
            return false;
        }
        try {
            ensureKeptShellReflection();
            int pageCount = src.getInt();
            TextureID[] pages = new TextureID[pageCount];
            int[] first = new int[pageCount];
            int[] count = new int[pageCount];
            boolean ok = true;
            for (int i = 0; i < pageCount; i++) {
                int pageKey = src.getInt();
                first[i] = src.getInt();
                count[i] = src.getInt();
                TextureID tex = (pageKey == -1) ? null : pageFn.apply(pageKey);
                pages[i] = tex;
                ok &= (pageKey == -1 || tex != null);
            }

            int cellCount = src.getInt();
            int[] oldCells = new int[cellCount];
            int[] newCells = new int[cellCount];
            for (int i = 0; i < cellCount; i++) {
                oldCells[i] = src.getInt();
                newCells[i] = cellFn.applyAsInt(src.getInt());
                ok &= (newCells[i] != -2);
            }

            int verts = src.getInt();
            int packedBytes = verts * QUANTIZED_STRIDE;
            if (!ok || verts < 0 || packedBytes < 0 || src.remaining() < packedBytes) {
                TLS_KEPT_READ_RESULT.set(null);
                TLS_KEPT_READ_HANDLED.set(Boolean.TRUE);
                return true;
            }

            ByteBuffer buf = MemoryUtil.memAlloc(packedBytes).order(ByteOrder.LITTLE_ENDIAN);
            int pos = src.position();
            buf.put(src.slice(pos, packedBytes)).flip();
            src.position(pos + packedBytes);

            if (!moveQuantizedTreeCells(buf, verts, oldCells, newCells)) {
                MemoryUtil.memFree(buf);
                TLS_KEPT_READ_RESULT.set(null);
                TLS_KEPT_READ_HANDLED.set(Boolean.TRUE);
                return true;
            }

            FarGpu.Shell kept = ctorShellKept.newInstance(pages, first, count, buf, verts);
            TLS_KEPT_READ_RESULT.set(kept);
            TLS_KEPT_READ_HANDLED.set(Boolean.TRUE);
            return true;
        } catch (Throwable t) {
            TLS_KEPT_READ_RESULT.remove();
            TLS_KEPT_READ_HANDLED.remove();
            System.err.println("[PZViewpointOptimizer][ShellQ] KeptShell.read fallback error: " + t);
            return false;
        }
    }

    public static FarGpu.Shell exitKeptShellRead(FarGpu.Shell vanillaRet) {
        Boolean handled = TLS_KEPT_READ_HANDLED.get();
        if (Boolean.TRUE.equals(handled)) {
            FarGpu.Shell res = TLS_KEPT_READ_RESULT.get();
            TLS_KEPT_READ_HANDLED.remove();
            TLS_KEPT_READ_RESULT.remove();
            return res;
        }
        return vanillaRet;
    }

    private static boolean moveQuantizedTreeCells(ByteBuffer buf, int verts, int[] oldCells, int[] newCells) throws Exception {
        for (int i = 0; i < verts; i++) {
            int off = i * QUANTIZED_STRIDE;
            if ((buf.getInt(off + 24) & SHELL_FLAG_TREE_ATLAS) == 0) {
                continue;
            }
            float u = Float.float16ToFloat(buf.getShort(off + 8));
            float v = Float.float16ToFloat(buf.getShort(off + 10));
            int cell = treeAtlasCellAt(u, v);
            int idx = -1;
            for (int k = 0; k < oldCells.length; k++) {
                if (oldCells[k] == cell) {
                    idx = k;
                    break;
                }
            }
            if (idx < 0) {
                return false;
            }
            int dstCell = newCells[idx];
            if (dstCell != cell) {
                float nu = u + treeAtlasShift(cell, dstCell, 0);
                float nv = v + treeAtlasShift(cell, dstCell, 1);
                buf.putShort(off + 8, Float.floatToFloat16(nu));
                buf.putShort(off + 10, Float.floatToFloat16(nv));
            }
        }
        return true;
    }

    private static int treeAtlasCellAt(float u, float v) throws Exception {
        return ((Number) mTreeAtlasCellAt.invoke(null, u, v)).intValue();
    }

    private static float treeAtlasShift(int fromCell, int toCell, int axis) throws Exception {
        return ((Number) mTreeAtlasShift.invoke(null, fromCell, toCell, axis)).floatValue();
    }

    private ShellQuantizer() {}
}
