package pz.viewpoint.optimizer.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL44;
import org.lwjgl.system.MemoryUtil;
import viewpoint.render.Retirement;

/**
 * Maintains the GPU SSBO and CPU mirror for 3-tier solid 3D LOD entries indexed by PackModel.index.
 * Uses GlBackend (OpenGL 4.5 DSA with OpenGL 4.3 safe fallback) and zero pipeline stalls.
 *
 * std430 LodEntry (80 bytes = 20 x 4 bytes):
 *   uvec4 lod0: (firstIndex, indexCount, baseVertex, flags)
 *   uvec4 lod1: (firstIndex, indexCount, baseVertex, valid)
 *   uvec4 lod2: (firstIndex, indexCount, baseVertex, pad)
 *   vec4  aabbMin: (minX, minY, minZ, 0)
 *   vec4  aabbMax: (maxX, maxY, maxZ, 0)
 */
public final class GpuLodTable {

    public static final int ENTRY_BYTES = 80;
    private static final int INITIAL_CAPACITY = 1024;
    private static final int CPU_INT_STRIDE = 12;   // 3 x 4 ints per model
    private static final int CPU_BOUND_STRIDE = 6;  // minX,minY,minZ,maxX,maxY,maxZ

    private static int ssboId = 0;
    private static int capacity = 0;
    private static ByteBuffer uploadBuf = null;

    // CPU mirror for zero-crash fallback when GPU compute is unavailable
    private static int[] cpuLods = new int[INITIAL_CAPACITY * CPU_INT_STRIDE];
    private static float[] cpuBounds = new float[INITIAL_CAPACITY * CPU_BOUND_STRIDE];

    public static synchronized void put(
        int modelIndex,
        int l0FirstIdx, int l0Count, int l0BaseVtx,
        int l1FirstIdx, int l1Count, int l1BaseVtx,
        int l2FirstIdx, int l2Count, int l2BaseVtx,
        int flags,
        float[] bounds6
    ) {
        if (modelIndex < 0 || bounds6 == null || bounds6.length < 6) return;
        ensureCapacity(modelIndex + 1);

        int iBase = modelIndex * CPU_INT_STRIDE;
        cpuLods[iBase] = l0FirstIdx;
        cpuLods[iBase + 1] = l0Count;
        cpuLods[iBase + 2] = l0BaseVtx;
        cpuLods[iBase + 3] = flags;
        cpuLods[iBase + 4] = l1FirstIdx;
        cpuLods[iBase + 5] = l1Count;
        cpuLods[iBase + 6] = l1BaseVtx;
        cpuLods[iBase + 7] = 1; // valid = 1
        cpuLods[iBase + 8] = l2FirstIdx;
        cpuLods[iBase + 9] = l2Count;
        cpuLods[iBase + 10] = l2BaseVtx;
        cpuLods[iBase + 11] = 0;

        int bBase = modelIndex * CPU_BOUND_STRIDE;
        System.arraycopy(bounds6, 0, cpuBounds, bBase, 6);

        if (uploadBuf == null) {
            uploadBuf = MemoryUtil.memAlloc(ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        }
        uploadBuf.clear();
        uploadBuf.putInt(l0FirstIdx).putInt(l0Count).putInt(l0BaseVtx).putInt(flags);
        uploadBuf.putInt(l1FirstIdx).putInt(l1Count).putInt(l1BaseVtx).putInt(1);
        uploadBuf.putInt(l2FirstIdx).putInt(l2Count).putInt(l2BaseVtx).putInt(0);
        uploadBuf.putFloat(bounds6[0]).putFloat(bounds6[1]).putFloat(bounds6[2]).putFloat(0.0f);
        uploadBuf.putFloat(bounds6[3]).putFloat(bounds6[4]).putFloat(bounds6[5]).putFloat(0.0f);
        uploadBuf.flip();

        GlBackend.bufferSubData(ssboId, (long) modelIndex * ENTRY_BYTES, ENTRY_BYTES, MemoryUtil.memAddress(uploadBuf));
    }

    public static synchronized void clear(int modelIndex) {
        if (modelIndex < 0 || modelIndex >= capacity) return;
        int iBase = modelIndex * CPU_INT_STRIDE;
        cpuLods[iBase + 7] = 0;

        if (ssboId != 0) {
            if (uploadBuf == null) {
                uploadBuf = MemoryUtil.memAlloc(ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            }
            uploadBuf.clear();
            uploadBuf.putInt(0);
            uploadBuf.flip();
            GlBackend.bufferSubData(ssboId, (long) modelIndex * ENTRY_BYTES + 28L, 4L, MemoryUtil.memAddress(uploadBuf));
        }
    }

    private static void ensureCapacity(int needed) {
        if (needed <= capacity && ssboId != 0) {
            return;
        }
        int newCap = Math.max(INITIAL_CAPACITY, capacity);
        while (newCap < needed) {
            newCap *= 2;
        }

        if (newCap * CPU_INT_STRIDE > cpuLods.length) {
            cpuLods = Arrays.copyOf(cpuLods, newCap * CPU_INT_STRIDE);
            cpuBounds = Arrays.copyOf(cpuBounds, newCap * CPU_BOUND_STRIDE);
        }

        long newBytes = (long) newCap * ENTRY_BYTES;
        int newBuf = GlBackend.createBufferStorage(newBytes, GL44.GL_DYNAMIC_STORAGE_BIT);

        if (ssboId != 0) {
            final int oldSsbo = ssboId;
            if (capacity > 0) {
                GlBackend.copyBufferSubData(oldSsbo, newBuf, 0L, 0L, (long) capacity * ENTRY_BYTES);
            }
            Retirement.retireDrawing(() -> GL15.glDeleteBuffers(oldSsbo));
        } else {
            ByteBuffer zeros = MemoryUtil.memCalloc(newCap * ENTRY_BYTES);
            try {
                GlBackend.bufferSubData(newBuf, 0L, newBytes, MemoryUtil.memAddress(zeros));
            } finally {
                MemoryUtil.memFree(zeros);
            }
        }
        ssboId = newBuf;
        capacity = newCap;
    }

    public static int ssbo() { return ssboId; }
    public static int capacity() { return capacity; }

    public static boolean isValid(int modelIndex) {
        return modelIndex >= 0 && (modelIndex * CPU_INT_STRIDE + 7) < cpuLods.length && cpuLods[modelIndex * CPU_INT_STRIDE + 7] != 0;
    }

    public static void getLod(int modelIndex, int tier, int[] out3) {
        int iBase = modelIndex * CPU_INT_STRIDE + tier * 4;
        out3[0] = cpuLods[iBase];
        out3[1] = cpuLods[iBase + 1];
        out3[2] = cpuLods[iBase + 2];
    }

    public static int getFlags(int modelIndex) {
        return cpuLods[modelIndex * CPU_INT_STRIDE + 3];
    }

    public static void getBounds(int modelIndex, float[] out6) {
        System.arraycopy(cpuBounds, modelIndex * CPU_BOUND_STRIDE, out6, 0, 6);
    }

    private GpuLodTable() {}
}
