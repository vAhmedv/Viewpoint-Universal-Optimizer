package pz.viewpoint.optimizer.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.lwjgl.system.MemoryUtil;

/**
 * Reusable thread-local direct off-heap scratch buffers to prevent native heap fragmentation.
 */
public final class NativeScratchPool {

    private static final int RETAIN_MAX_BYTES = 16 << 20;
    private static final int SHRINK_TRIGGER_BYTES = 4 << 20;

    private static final AtomicInteger ALLOC_COUNT = new AtomicInteger();

    private static final ThreadLocal<ByteBuffer> TLS_BYTES = new ThreadLocal<>();
    private static final ThreadLocal<IntBuffer> TLS_INT4 = new ThreadLocal<>();

    public static ByteBuffer acquireBytes(int minCapacity) {
        int needed = Math.max(256, minCapacity);
        ByteBuffer buf = TLS_BYTES.get();
        if (buf != null && buf.capacity() >= needed) {
            if (buf.capacity() > RETAIN_MAX_BYTES && needed <= SHRINK_TRIGGER_BYTES) {
                MemoryUtil.memFree(buf);
                buf = null;
            } else {
                buf.clear();
                buf.limit(needed);
                return buf;
            }
        }
        if (buf != null) {
            MemoryUtil.memFree(buf);
        }
        int allocCap = alignCap(needed);
        buf = MemoryUtil.memAlloc(allocCap).order(ByteOrder.LITTLE_ENDIAN);
        ALLOC_COUNT.incrementAndGet();
        TLS_BYTES.set(buf);
        buf.limit(needed);
        return buf;
    }

    public static IntBuffer int4() {
        IntBuffer ib = TLS_INT4.get();
        if (ib == null) {
            ib = MemoryUtil.memAllocInt(4);
            ALLOC_COUNT.incrementAndGet();
            TLS_INT4.set(ib);
        } else {
            ib.clear();
        }
        return ib;
    }

    public static int allocCount() {
        return ALLOC_COUNT.get();
    }

    private static int alignCap(int needed) {
        if (needed <= 65_536) {
            int p = 1024;
            while (p < needed) {
                p <<= 1;
            }
            return p;
        }
        return (needed + 65_535) & ~65_535;
    }

    private NativeScratchPool() {}
}
