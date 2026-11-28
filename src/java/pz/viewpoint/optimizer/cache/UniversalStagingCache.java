package pz.viewpoint.optimizer.cache;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * Off-heap asynchronous direct-memory staging ring filled by PackLoads.WORKER threads
 * so OpenGL render-thread uploads execute with zero disk I/O and zero Java heap allocations.
 */
public final class UniversalStagingCache {

    private static final long EXPIRE_NANOS = 25_000_000_000L;
    private static final int MAX_STAGED_ENTRIES = 96;

    private static final ConcurrentHashMap<String, StagedUniversalModel> STAGED = new ConcurrentHashMap<>(128);
    private static final AtomicLong STAGED_BYTES = new AtomicLong(0L);

    private static volatile long stagedHits = 0L;
    private static volatile long stagedMisses = 0L;
    private static volatile long stagedExpired = 0L;

    public static final class StagedUniversalModel {
        public final String artKey; // "ucache://<meshHashHex>"
        public final long meshHash;
        public final long texHash;
        public final int flags;
        public final float[] bounds6;
        public final int texFormat;
        public final int artOrigW;
        public final int artOrigH;
        public final int artDrawnW;
        public final int artDrawnH;
        public final int artPadW;
        public final int artPadH;

        public final int l0VCnt;
        public final int l0ICnt;
        public final int l1VCnt;
        public final int l1ICnt;
        public final int l2VCnt;
        public final int l2ICnt;

        public final long createdNanos;
        private final ByteBuffer buffer;
        public final int totalBytes;

        public final int l0VOff;
        public final int l0VBytes;
        public final int l1VOff;
        public final int l1VBytes;
        public final int l2VOff;
        public final int l2VBytes;

        public final int l0IOff;
        public final int l0IBytes;
        public final int l1IOff;
        public final int l1IBytes;
        public final int l2IOff;
        public final int l2IBytes;

        public final int texOff;
        public final int texBytes;
        public final int[] texMipLens;

        private final AtomicBoolean freed = new AtomicBoolean(false);

        public StagedUniversalModel(
            String artKey, long meshHash, long texHash, int flags, float[] bounds6,
            int texFormat, int artOrigW, int artOrigH, int artDrawnW, int artDrawnH, int artPadW, int artPadH,
            int l0VCnt, int l0ICnt, int l1VCnt, int l1ICnt, int l2VCnt, int l2ICnt,
            long createdNanos, ByteBuffer buffer, int totalBytes,
            int l0VOff, int l0VBytes, int l1VOff, int l1VBytes, int l2VOff, int l2VBytes,
            int l0IOff, int l0IBytes, int l1IOff, int l1IBytes, int l2IOff, int l2IBytes,
            int texOff, int texBytes, int[] texMipLens
        ) {
            this.artKey = artKey;
            this.meshHash = meshHash;
            this.texHash = texHash;
            this.flags = flags;
            this.bounds6 = bounds6;
            this.texFormat = texFormat;
            this.artOrigW = artOrigW;
            this.artOrigH = artOrigH;
            this.artDrawnW = artDrawnW;
            this.artDrawnH = artDrawnH;
            this.artPadW = artPadW;
            this.artPadH = artPadH;
            this.l0VCnt = l0VCnt;
            this.l0ICnt = l0ICnt;
            this.l1VCnt = l1VCnt;
            this.l1ICnt = l1ICnt;
            this.l2VCnt = l2VCnt;
            this.l2ICnt = l2ICnt;
            this.createdNanos = createdNanos;
            this.buffer = buffer;
            this.totalBytes = totalBytes;
            this.l0VOff = l0VOff;
            this.l0VBytes = l0VBytes;
            this.l1VOff = l1VOff;
            this.l1VBytes = l1VBytes;
            this.l2VOff = l2VOff;
            this.l2VBytes = l2VBytes;
            this.l0IOff = l0IOff;
            this.l0IBytes = l0IBytes;
            this.l1IOff = l1IOff;
            this.l1IBytes = l1IBytes;
            this.l2IOff = l2IOff;
            this.l2IBytes = l2IBytes;
            this.texOff = texOff;
            this.texBytes = texBytes;
            this.texMipLens = texMipLens;
        }

        public long address() {
            return MemoryUtil.memAddress(buffer);
        }

        public boolean isLod1Aliased() {
            return l1VCnt == 0 && l1ICnt == 0;
        }

        public boolean isLod2Aliased() {
            return l2VCnt == 0 && l2ICnt == 0;
        }

        public int totalVertices() {
            return l0VCnt + l1VCnt + l2VCnt;
        }

        public int totalIndices() {
            return l0ICnt + l1ICnt + l2ICnt;
        }

        public boolean hasTexture() {
            return texBytes > 0 && texMipLens != null;
        }

        public long approxModelBytes() {
            return (long) totalVertices() * 36L + (long) totalIndices() * 4L + texBytes;
        }

        public boolean isFreed() {
            return freed.get();
        }

        public void release() {
            if (freed.compareAndSet(false, true)) {
                STAGED_BYTES.addAndGet(-totalBytes);
                MemoryUtil.memFree(buffer);
            }
        }
    }

    public static boolean hasRoomFor(long neededBytes) {
        return STAGED.size() < MAX_STAGED_ENTRIES && (STAGED_BYTES.get() + neededBytes) <= OptimizerConfig.stagingBudgetBytes;
    }

    public static boolean put(StagedUniversalModel model) {
        if (model == null) return false;
        if (STAGED_BYTES.get() + model.totalBytes > OptimizerConfig.stagingBudgetBytes * 2L) {
            sweepExpired(System.nanoTime());
        }
        STAGED_BYTES.addAndGet(model.totalBytes);
        StagedUniversalModel prev = STAGED.put(model.artKey, model);
        if (prev != null) {
            prev.release();
        }
        return true;
    }

    public static StagedUniversalModel peek(String artKey) {
        if (artKey == null) return null;
        StagedUniversalModel m = STAGED.get(artKey);
        return (m != null && !m.isFreed()) ? m : null;
    }

    public static void releaseKey(String artKey) {
        if (artKey == null) return;
        StagedUniversalModel m = STAGED.remove(artKey);
        if (m != null) {
            m.release();
        }
    }

    public static void sweepExpired(long nowNanos) {
        sweepWithTtl(nowNanos, EXPIRE_NANOS);
    }

    public static int sweepExpiredAggressive(long nowNanos) {
        return sweepWithTtl(nowNanos, 5_000_000_000L);
    }

    private static int sweepWithTtl(long nowNanos, long ttlNanos) {
        if (STAGED.isEmpty()) return 0;
        int removed = 0;
        for (Map.Entry<String, StagedUniversalModel> e : STAGED.entrySet()) {
            StagedUniversalModel m = e.getValue();
            if (m != null && (nowNanos - m.createdNanos) > ttlNanos) {
                if (STAGED.remove(e.getKey(), m)) {
                    m.release();
                    stagedExpired++;
                    removed++;
                }
            }
        }
        int excess = STAGED.size() - MAX_STAGED_ENTRIES;
        if (excess > 0) {
            List<StagedUniversalModel> list = new ArrayList<>(STAGED.values());
            list.sort(Comparator.comparingLong(m -> m.createdNanos));
            for (int i = 0; i < excess && i < list.size(); i++) {
                StagedUniversalModel v = list.get(i);
                if (v != null && STAGED.remove(v.artKey, v)) {
                    v.release();
                    stagedExpired++;
                    removed++;
                }
            }
        }
        return removed;
    }

    public static void clearAll() {
        for (String k : STAGED.keySet()) {
            StagedUniversalModel m = STAGED.remove(k);
            if (m != null) m.release();
        }
    }

    public static void recordHit() { stagedHits++; }
    public static void recordMiss() { stagedMisses++; }
    public static long stagedBytes() { return Math.max(0L, STAGED_BYTES.get()); }
    public static int stagedCount() { return STAGED.size(); }

    public static String telemetrySummary() {
        return String.format(
            "stage=%d(%.1fM,hit=%d,miss=%d,exp=%d)",
            STAGED.size(),
            stagedBytes() / 1048576.0,
            stagedHits,
            stagedMisses,
            stagedExpired
        );
    }

    private UniversalStagingCache() {}
}
