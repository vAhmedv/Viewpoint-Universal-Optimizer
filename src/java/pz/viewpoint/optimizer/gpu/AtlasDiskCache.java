package pz.viewpoint.optimizer.gpu;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.cache.UniversalCacheManager;

/**
 * Local binary disk cache for GPU-compressed BC7/BC3 2D sprite & tileset atlases.
 * Stored per-user under %USERPROFILE%\Zomboid\ViewpointOptimizerCache\atlas_bc\v1\.
 * Warm hits bypass scratch RGBA8 upload, premul/max-alpha mipmap compute, and BC7 compute.
 */
public final class AtlasDiskCache {

    public static final int MAGIC_ABCC = 0x43434241; // "ABCC" LE
    public static final int FORMAT_VERSION = 1;
    private static final int HEADER_BYTES = 36;
    private static final long MAX_PENDING_WRITE_BYTES = 64L << 20;
    private static final int MAX_MIP_COUNT = 12;

    private static volatile Path cacheRoot = Path.of(
        System.getProperty("user.home", "."),
        "Zomboid",
        "ViewpointOptimizerCache",
        "atlas_bc",
        "v1"
    );

    private static final AtomicLong hitCount = new AtomicLong();
    private static final AtomicLong missCount = new AtomicLong();
    private static final AtomicLong saveCount = new AtomicLong();
    private static final AtomicLong hitBytes = new AtomicLong();
    private static final AtomicLong corruptCount = new AtomicLong();
    private static final AtomicLong pendingQueueBytes = new AtomicLong();
    private static final AtomicInteger writesSincePrune = new AtomicInteger();

    private static volatile ExecutorService writerExecutor;

    // GL-thread reusable scratch buffers to avoid allocation during warm hit uploads
    private static ByteBuffer glUploadBuf = null;
    private static int glUploadCap = 0;

    private static ExecutorService getWriter() {
        ExecutorService exec = writerExecutor;
        if (exec == null) {
            synchronized (AtlasDiskCache.class) {
                exec = writerExecutor;
                if (exec == null) {
                    exec = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "PZViewpointOptimizer-AtlasDiskCache");
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY);
                        return t;
                    });
                    writerExecutor = exec;
                }
            }
        }
        return exec;
    }

    private static ByteBuffer acquireGlUploadBuffer(int minBytes) {
        if (glUploadBuf == null || glUploadCap < minBytes) {
            int nextCap = Math.max(256 * 1024, Math.max(minBytes, glUploadCap * 2));
            if (glUploadBuf != null) {
                MemoryUtil.memFree(glUploadBuf);
            }
            glUploadBuf = MemoryUtil.memAlloc(nextCap);
            glUploadCap = nextCap;
        }
        return glUploadBuf;
    }

    public static void setCacheRoot(Path newRoot) {
        if (newRoot != null) {
            cacheRoot = newRoot;
        }
    }

    public static Path getCacheRoot() {
        return cacheRoot;
    }

    /**
     * Fast (< 1 us), zero-allocation content+metadata fingerprint combining GL format,
     * dimensions, mip count, premul flag, normalized asset path, and 64 strided 32-bit
     * pixel samples across mip0 so any modded/edited PNG safely misses cleanly.
     */
    public static long computeFingerprint(
        int glFmt, int wHw, int hHw, int mipCount, boolean premulMip0, String path, ByteBuffer m0Buf
    ) {
        long h = 0x9E3779B97F4A7C15L;
        h = mix64(h ^ glFmt);
        h = mix64(h ^ (((long) wHw << 32) | (hHw & 0xFFFFFFFFL)));
        h = mix64(h ^ ((mipCount << 1) | (premulMip0 ? 1L : 0L)));

        if (path != null && !path.isEmpty()) {
            String norm = path.replace('\\', '/').toLowerCase(Locale.ROOT);
            byte[] pb = norm.getBytes(StandardCharsets.UTF_8);
            h = mix64(h ^ UniversalCacheManager.xxh64(pb, 0, pb.length, h));
        }

        if (m0Buf != null) {
            int pos = m0Buf.position();
            int rem = m0Buf.remaining();
            h = mix64(h ^ rem);
            if (rem >= 4) {
                int samples = Math.min(64, rem >> 2);
                int strideBytes = Math.max(4, ((rem - 4) / Math.max(1, samples - 1)) & ~3);
                for (int i = 0; i < samples; i++) {
                    int off = pos + Math.min(rem - 4, i * strideBytes);
                    int v = m0Buf.getInt(off);
                    h = mix64(h ^ (v & 0xFFFFFFFFL));
                }
                int tail = m0Buf.getInt(pos + rem - 4);
                h = mix64(h ^ (tail & 0xFFFFFFFFL));
            }
        }
        return h;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public static Path cacheFileFor(long fingerprint) {
        String hex = UniversalCacheManager.toHex16(fingerprint);
        return cacheRoot.resolve(hex.substring(0, 2)).resolve(hex + ".abc");
    }

    /**
     * Validates and decodes an encoded ABCC payload buffer into raw mip byte arrays.
     * Package-public for direct unit testing alongside disk round-trips.
     */
    public static byte[][] decodeAndVerifyPayload(
        byte[] fileBytes, long expectedFingerprint, int expectedGlFmt, int expectedWHw, int expectedHHw, int expectedMips
    ) {
        if (fileBytes == null || fileBytes.length < HEADER_BYTES + 4) {
            return null;
        }
        ByteBuffer hdr = ByteBuffer.wrap(fileBytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        int magic = hdr.getInt();
        int ver = hdr.getInt();
        int glFmt = hdr.getInt();
        int wHw = hdr.getInt();
        int hHw = hdr.getInt();
        int mipCount = hdr.getInt();
        int storedCrc = hdr.getInt();
        long fp = hdr.getLong();

        if (magic != MAGIC_ABCC || ver != FORMAT_VERSION
            || glFmt != expectedGlFmt || wHw != expectedWHw || hHw != expectedHHw
            || mipCount != expectedMips || mipCount <= 0 || mipCount > MAX_MIP_COUNT
            || fp != expectedFingerprint) {
            return null;
        }

        CRC32 crc = new CRC32();
        crc.update(fileBytes, HEADER_BYTES, fileBytes.length - HEADER_BYTES);
        if ((int) crc.getValue() != storedCrc) {
            return null;
        }

        ByteBuffer body = ByteBuffer.wrap(fileBytes, HEADER_BYTES, fileBytes.length - HEADER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);
        byte[][] mips = new byte[mipCount][];
        for (int m = 0; m < mipCount; m++) {
            if (body.remaining() < 4) {
                return null;
            }
            int len = body.getInt();
            int mw = Math.max(1, wHw >> m);
            int mh = Math.max(1, hHw >> m);
            int expectedLen = Math.max(1, (mw + 3) >> 2) * Math.max(1, (mh + 3) >> 2) * 16;
            if (len != expectedLen || len <= 0 || body.remaining() < len) {
                return null;
            }
            byte[] mipBytes = new byte[len];
            body.get(mipBytes);
            mips[m] = mipBytes;
        }
        if (body.hasRemaining()) {
            return null;
        }
        return mips;
    }

    /**
     * Serializes compressed BC7/BC3 mip chains into an atomic ABCC v1 byte payload.
     */
    public static byte[] encodePayload(long fingerprint, int glFmt, int wHw, int hHw, byte[][] mips) throws IOException {
        if (mips == null || mips.length == 0 || mips.length > MAX_MIP_COUNT) {
            throw new IOException("Invalid mip count");
        }
        int totalBody = 0;
        for (byte[] mip : mips) {
            if (mip == null || mip.length == 0) {
                throw new IOException("Empty mip in BC atlas");
            }
            totalBody += 4 + mip.length;
        }

        byte[] out = new byte[HEADER_BYTES + totalBody];
        ByteBuffer body = ByteBuffer.wrap(out, HEADER_BYTES, totalBody).order(ByteOrder.LITTLE_ENDIAN);
        for (byte[] mip : mips) {
            body.putInt(mip.length);
            body.put(mip);
        }

        CRC32 crc = new CRC32();
        crc.update(out, HEADER_BYTES, totalBody);

        ByteBuffer hdr = ByteBuffer.wrap(out, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(MAGIC_ABCC);
        hdr.putInt(FORMAT_VERSION);
        hdr.putInt(glFmt);
        hdr.putInt(wHw);
        hdr.putInt(hHw);
        hdr.putInt(mips.length);
        hdr.putInt((int) crc.getValue());
        hdr.putLong(fingerprint);
        return out;
    }

    /**
     * Checks disk cache for pre-compressed BC7/BC3 mips and uploads them straight to GPU.
     * Returns [glTexId, totalCompressedBytes] on cache hit, or null on miss/corruption.
     */
    public static long[] tryLoadAndUpload(
        long fingerprint, int glFmt, int wHw, int hHw, int mipCount, int minFilter, int magFilter, int flags
    ) {
        if (!OptimizerConfig.atlasDiskCacheEnabled || !OptimizerConfig.universalCacheEnabled) {
            return null;
        }
        Path file = cacheFileFor(fingerprint);
        if (!Files.isRegularFile(file)) {
            missCount.incrementAndGet();
            return null;
        }

        byte[] raw;
        try {
            long sz = Files.size(file);
            if (sz < HEADER_BYTES + 16 || sz > (32L << 20)) {
                corruptCount.incrementAndGet();
                Files.deleteIfExists(file);
                missCount.incrementAndGet();
                return null;
            }
            raw = Files.readAllBytes(file);
        } catch (Throwable ignored) {
            missCount.incrementAndGet();
            return null;
        }

        byte[][] mips = decodeAndVerifyPayload(raw, fingerprint, glFmt, wHw, hHw, mipCount);
        if (mips == null) {
            corruptCount.incrementAndGet();
            try { Files.deleteIfExists(file); } catch (Throwable ignored) {}
            missCount.incrementAndGet();
            return null;
        }

        int texId = 0;
        long totalBytes = 0L;
        try {
            texId = GL11.glGenTextures();
            if (texId <= 0) {
                return null;
            }
            AtlasTextureCompressor.configureGlTextureParams(texId, minFilter, magFilter, flags, mipCount);
            for (int m = 0; m < mipCount; m++) {
                byte[] mip = mips[m];
                int mw = Math.max(1, wHw >> m);
                int mh = Math.max(1, hHw >> m);
                ByteBuffer buf = acquireGlUploadBuffer(mip.length);
                buf.clear().limit(mip.length);
                buf.put(mip).flip();
                GL13.glCompressedTexImage2D(GL11.GL_TEXTURE_2D, m, glFmt, mw, mh, 0, buf);
                totalBytes += mip.length;
            }
            hitCount.incrementAndGet();
            hitBytes.addAndGet(totalBytes);
            return new long[] { texId, totalBytes };
        } catch (Throwable t) {
            if (texId > 0) {
                try { GL11.glDeleteTextures(texId); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    public static boolean isSaveWanted() {
        return OptimizerConfig.atlasDiskCacheEnabled
            && OptimizerConfig.universalCacheEnabled
            && pendingQueueBytes.get() < MAX_PENDING_WRITE_BYTES;
    }

    public static void enqueueSave(long fingerprint, int glFmt, int wHw, int hHw, byte[][] mips) {
        if (!isSaveWanted() || mips == null || mips.length == 0) {
            return;
        }
        long estBytes = HEADER_BYTES;
        for (byte[] m : mips) {
            if (m == null || m.length == 0) return;
            estBytes += 4L + m.length;
        }
        final long queuedBytes = estBytes;
        if (pendingQueueBytes.addAndGet(queuedBytes) > MAX_PENDING_WRITE_BYTES) {
            pendingQueueBytes.addAndGet(-queuedBytes);
            return;
        }
        getWriter().execute(() -> {
            try {
                writeBlocking(fingerprint, glFmt, wHw, hHw, mips);
                saveCount.incrementAndGet();
                if ((writesSincePrune.incrementAndGet() & 63) == 0) {
                    enforceQuota();
                }
            } catch (Throwable ignored) {
            } finally {
                pendingQueueBytes.addAndGet(-queuedBytes);
            }
        });
    }

    public static void writeBlocking(long fingerprint, int glFmt, int wHw, int hHw, byte[][] mips) throws IOException {
        byte[] payload = encodePayload(fingerprint, glFmt, wHw, hHw, mips);
        Path target = cacheFileFor(fingerprint);
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, payload);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static void enforceQuota() {
        long maxAtlasBytes = Math.max(128L << 20, ((long) OptimizerConfig.diskCacheQuotaMiB << 20) / 2L);
        enforceQuota(maxAtlasBytes);
    }

    public static void enforceQuota(long maxBytes) {
        try {
            Path root = cacheRoot;
            if (!Files.exists(root)) return;
            List<Path> files = new ArrayList<>();
            long total = 0L;
            try (Stream<Path> s = Files.walk(root)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".abc")) {
                        files.add(p);
                        total += Files.size(p);
                    }
                }
            }
            if (total <= maxBytes) return;
            files.sort(Comparator.comparingLong(p -> {
                try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
            }));
            long target = (long) (maxBytes * 0.85);
            for (Path p : files) {
                if (total <= target) break;
                long sz = Files.size(p);
                if (Files.deleteIfExists(p)) {
                    total -= sz;
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void clearDiskCacheBlocking() {
        try {
            Path root = cacheRoot;
            if (!Files.exists(root)) return;
            try (Stream<Path> s = Files.walk(root)) {
                List<Path> all = new ArrayList<>();
                s.forEach(all::add);
                for (int i = all.size() - 1; i >= 0; i--) {
                    Files.deleteIfExists(all.get(i));
                }
            }
            hitCount.set(0L);
            missCount.set(0L);
            saveCount.set(0L);
            hitBytes.set(0L);
            corruptCount.set(0L);
        } catch (Throwable ignored) {}
    }

    public static long getHitCount() { return hitCount.get(); }
    public static long getMissCount() { return missCount.get(); }
    public static long getSaveCount() { return saveCount.get(); }
    public static long getHitMiB() { return hitBytes.get() >> 20; }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "atlasDisk(hit=%d/%dM,miss=%d,wr=%d)",
            hitCount.get(), hitBytes.get() >> 20, missCount.get(), saveCount.get()
        );
    }

    private AtlasDiskCache() {}
}
