package pz.viewpoint.optimizer.cache;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.cache.UniversalStagingCache.StagedUniversalModel;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;

/**
 * Atomic, sharded local binary disk cache (UCACHE v1) storing compiled LOD0/1/2 meshes
 * (.umesh) and content-deduplicated BC7/BC3/RGBA8 4-mip textures (.utex) under:
 *   %USERPROFILE%\Zomboid\ViewpointOptimizerCache\v1\
 * Zero redistributed assets; built strictly on the user's machine from installed packs.
 */
public final class UniversalCacheManager {

    public static final int MAGIC_UMSH = 0x48534D55; // "UMSH" LE
    public static final int MAGIC_UTEX = 0x58455455; // "UTEX" LE
    public static final int FORMAT_VERSION = 1;
    public static final int MESH_FORMAT_VERSION = 3; // v4.2.2: invalidates coarse foliage LOD2 & legacy furniture UV clusters

    private static volatile Path cacheRoot = Path.of(
        System.getProperty("user.home", "."),
        "Zomboid",
        "ViewpointOptimizerCache",
        "v1"
    );

    public static final class TexMeta {
        public final long texHash;
        public final int origW;
        public final int origH;
        public final int drawnW;
        public final int drawnH;
        public final int padW;
        public final int padH;
        public final int format;

        public TexMeta(long texHash, int origW, int origH, int drawnW, int drawnH, int padW, int padH, int format) {
            this.texHash = texHash;
            this.origW = origW;
            this.origH = origH;
            this.drawnW = drawnW;
            this.drawnH = drawnH;
            this.padW = padW;
            this.padH = padH;
            this.format = format;
        }
    }

    public static final class DecodedMesh {
        public final long objSize;
        public final long objMtime;
        public final String mtlPath;
        public final long mtlSize;
        public final long mtlMtime;
        public final String[] texPaths;
        public final long[] texSizes;
        public final long[] texMtimes;
        public final boolean lodEnabled;
        public final boolean boxProxies;
        public final int flags;
        public final float[] bounds6;
        public final long texHash;
        public final int origW;
        public final int origH;
        public final int l0VCnt, l0ICnt, l1VCnt, l1ICnt, l2VCnt, l2ICnt;
        public final byte[] payloadLe; // raw float32 verts + int32 indices

        DecodedMesh(
            long objSize, long objMtime, String mtlPath, long mtlSize, long mtlMtime,
            String[] texPaths, long[] texSizes, long[] texMtimes,
            boolean lodEnabled, boolean boxProxies, int flags, float[] bounds6, long texHash, int origW, int origH,
            int l0VCnt, int l0ICnt, int l1VCnt, int l1ICnt, int l2VCnt, int l2ICnt, byte[] payloadLe
        ) {
            this.objSize = objSize;
            this.objMtime = objMtime;
            this.mtlPath = mtlPath;
            this.mtlSize = mtlSize;
            this.mtlMtime = mtlMtime;
            this.texPaths = texPaths;
            this.texSizes = texSizes;
            this.texMtimes = texMtimes;
            this.lodEnabled = lodEnabled;
            this.boxProxies = boxProxies;
            this.flags = flags;
            this.bounds6 = bounds6;
            this.texHash = texHash;
            this.origW = origW;
            this.origH = origH;
            this.l0VCnt = l0VCnt;
            this.l0ICnt = l0ICnt;
            this.l1VCnt = l1VCnt;
            this.l1ICnt = l1ICnt;
            this.l2VCnt = l2VCnt;
            this.l2ICnt = l2ICnt;
            this.payloadLe = payloadLe;
        }
    }

    public static final class DecodedTex {
        public final int format;
        public final int drawnW, drawnH, padW, padH;
        public final int[] mipLens;
        public final byte[] mipBytes;

        DecodedTex(int format, int drawnW, int drawnH, int padW, int padH, int[] mipLens, byte[] mipBytes) {
            this.format = format;
            this.drawnW = drawnW;
            this.drawnH = drawnH;
            this.padW = padW;
            this.padH = padH;
            this.mipLens = mipLens;
            this.mipBytes = mipBytes;
        }
    }

    // Fast canonical artKey ("path1|path2") -> TexMeta registry (cross-model optimization)
    public static final ConcurrentHashMap<String, TexMeta> ART_KEY_META = new ConcurrentHashMap<>(2048);
    // TexHash -> TexMeta header registry (avoids disk read when texture is already GPU-resident)
    public static final ConcurrentHashMap<Long, TexMeta> TEX_META_BY_HASH = new ConcurrentHashMap<>(2048);
    // TexHash -> alpha-cutout flag so sibling shared-texture foliage models stay protected
    public static final ConcurrentHashMap<Long, Boolean> TEX_ALPHA_BY_HASH = new ConcurrentHashMap<>(2048);
    // Mesh key hex -> canonical objFile mapping for on-demand staging misses
    public static final ConcurrentHashMap<String, Long> ARTKEY_TO_MESHHASH = new ConcurrentHashMap<>(4096);

    private static final AtomicLong cacheHits = new AtomicLong();
    private static final AtomicLong cacheMisses = new AtomicLong();
    private static final AtomicLong texDedupHits = new AtomicLong();
    private static final AtomicLong coldBuildNanos = new AtomicLong();
    private static final AtomicLong approxDiskBytes = new AtomicLong();
    private static final AtomicBoolean pruneRunning = new AtomicBoolean(false);
    private static final AtomicLong writesSincePrune = new AtomicLong();

    public static void setCacheRoot(Path root) {
        if (root != null) {
            cacheRoot = root;
        }
    }

    public static Path getCacheRoot() {
        return cacheRoot;
    }

    public static long meshHashForFile(File objFile) {
        try {
            return xxh64String(objFile.getCanonicalPath());
        } catch (IOException e) {
            return xxh64String(objFile.getAbsolutePath());
        }
    }

    public static Path meshPath(long meshHash) {
        String hex = toHex16(meshHash);
        return cacheRoot.resolve("meshes").resolve(hex.substring(0, 2)).resolve(hex + ".umesh");
    }

    public static Path texPath(long texHash, int format, int maxTexDimCap) {
        String hex = toHex16(texHash);
        return cacheRoot.resolve("tex").resolve(hex.substring(0, 2))
            .resolve(hex + "_f" + format + "_c" + maxTexDimCap + ".utex");
    }

    public static StagedUniversalModel tryLoadWarm(File objFile, boolean needTexIfNotResident) {
        long meshHash = meshHashForFile(objFile);
        Path mp = meshPath(meshHash);
        if (!Files.isRegularFile(mp)) {
            cacheMisses.incrementAndGet();
            return null;
        }

        DecodedMesh mesh = readMeshFile(mp);
        if (mesh == null || !isFingerprintValid(objFile, mesh)) {
            quietDelete(mp);
            cacheMisses.incrementAndGet();
            return null;
        }

        boolean needTex = !UniversalGpuUploader.isTextureHashResident(mesh.texHash);
        TexMeta cachedMeta = needTex ? null : TEX_META_BY_HASH.get(mesh.texHash);

        int fmt = OptimizerConfig.getEffectiveTexFormat();
        int cap = OptimizerConfig.getEffectiveMaxTexDim();
        DecodedTex tex = null;
        if (cachedMeta == null) {
            Path tp = texPath(mesh.texHash, fmt, cap);
            tex = readTexFile(tp);
            if (tex == null) {
                cacheMisses.incrementAndGet();
                return null;
            }
            TEX_META_BY_HASH.putIfAbsent(
                mesh.texHash,
                new TexMeta(mesh.texHash, mesh.origW, mesh.origH, tex.drawnW, tex.drawnH, tex.padW, tex.padH, tex.format)
            );
            cachedMeta = TEX_META_BY_HASH.get(mesh.texHash);
        }

        // Update art key metadata lookup for any uncached sibling models sharing textures
        if (mesh.texPaths != null && mesh.texPaths.length > 0 && cachedMeta != null) {
            String joinedArtKey = String.join("|", mesh.texPaths);
            ART_KEY_META.putIfAbsent(joinedArtKey, cachedMeta);
        }

        String artKey = "ucache://" + toHex16(meshHash);
        ARTKEY_TO_MESHHASH.put(artKey, meshHash);

        StagedUniversalModel staged = buildStaged(artKey, meshHash, mesh, tex, cachedMeta, needTex);
        if (staged != null) {
            UniversalStagingCache.put(staged);
            cacheHits.incrementAndGet();
        }
        return staged;
    }

    /**
     * Reloads a model from local cache if its off-heap staging entry expired before GL upload.
     */
    public static StagedUniversalModel reloadForUpload(String artKey, boolean needTex) {
        Long hashObj = ARTKEY_TO_MESHHASH.get(artKey);
        if (hashObj == null && artKey != null && artKey.startsWith("ucache://")) {
            try {
                hashObj = Long.parseUnsignedLong(artKey.substring(9), 16);
            } catch (NumberFormatException ignored) {}
        }
        if (hashObj == null) return null;

        long meshHash = hashObj;
        DecodedMesh mesh = readMeshFile(meshPath(meshHash));
        if (mesh == null) return null;

        int fmt = OptimizerConfig.getEffectiveTexFormat();
        int cap = OptimizerConfig.getEffectiveMaxTexDim();
        DecodedTex tex = readTexFile(texPath(mesh.texHash, fmt, cap));
        if (tex == null) return null;
        TexMeta meta = new TexMeta(mesh.texHash, mesh.origW, mesh.origH, tex.drawnW, tex.drawnH, tex.padW, tex.padH, tex.format);
        TEX_META_BY_HASH.putIfAbsent(mesh.texHash, meta);

        return buildStaged(artKey, meshHash, mesh, tex, meta, needTex);
    }

    public static void recordTexDedupHit() {
        texDedupHits.incrementAndGet();
    }

    public static void writeTexAtomic(long texHash, int fmt, int maxCap, int drawnW, int drawnH, int padW, int padH, int[] mipLens, byte[][] mips) {
        Path path = texPath(texHash, fmt, maxCap);
        if (Files.isRegularFile(path)) {
            texDedupHits.incrementAndGet();
            return; // Already cached from another model (content-hash dedup!)
        }
        try {
            Files.createDirectories(path.getParent());
            ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(Integer.reverseBytes(MAGIC_UTEX));
            dos.writeInt(Integer.reverseBytes(FORMAT_VERSION));
            dos.writeInt(Integer.reverseBytes(fmt));
            dos.writeInt(Integer.reverseBytes(drawnW));
            dos.writeInt(Integer.reverseBytes(drawnH));
            dos.writeInt(Integer.reverseBytes(padW));
            dos.writeInt(Integer.reverseBytes(padH));
            dos.writeInt(Integer.reverseBytes(mips.length));
            for (int i = 0; i < 4; i++) {
                int len = (i < mips.length && mips[i] != null) ? mipLens[i] : 0;
                dos.writeInt(Integer.reverseBytes(len));
            }
            for (int i = 0; i < 4; i++) {
                if (i < mips.length && mips[i] != null && mipLens[i] > 0) {
                    dos.write(mips[i], 0, mipLens[i]);
                }
            }
            byte[] body = baos.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(body);
            int crcVal = (int) crc.getValue();

            byte[] full = new byte[body.length + 4];
            System.arraycopy(body, 0, full, 0, body.length);
            full[body.length]     = (byte) crcVal;
            full[body.length + 1] = (byte) (crcVal >>> 8);
            full[body.length + 2] = (byte) (crcVal >>> 16);
            full[body.length + 3] = (byte) (crcVal >>> 24);

            atomicWriteBytes(path, full);
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][Cache] Failed writing texture cache " + path + ": " + t.getMessage());
        }
    }

    public static void writeMeshAtomic(
        long meshHash,
        File objFile,
        String mtlPath, long mtlSize, long mtlMtime,
        String[] texPaths, long[] texSizes, long[] texMtimes,
        boolean lodEnabled,
        RuntimeLodBuilder.Result lod,
        long texHash,
        int origW,
        int origH
    ) {
        writeMeshAtomic(
            meshHash, objFile, mtlPath, mtlSize, mtlMtime,
            texPaths, texSizes, texMtimes, lodEnabled, false, lod, texHash, origW, origH
        );
    }

    public static void writeMeshAtomic(
        long meshHash,
        File objFile,
        String mtlPath, long mtlSize, long mtlMtime,
        String[] texPaths, long[] texSizes, long[] texMtimes,
        boolean lodEnabled,
        boolean boxProxies,
        RuntimeLodBuilder.Result lod,
        long texHash,
        int origW,
        int origH
    ) {
        Path path = meshPath(meshHash);
        try {
            Files.createDirectories(path.getParent());
            int l0VC = lod.l0Verts.length / 9;
            int l0IC = lod.l0Indices.length;
            int l1VC = (lod.l1Verts != null) ? (lod.l1Verts.length / 9) : 0;
            int l1IC = (lod.l1Indices != null) ? lod.l1Indices.length : 0;
            int l2VC = (lod.l2Verts != null) ? (lod.l2Verts.length / 9) : 0;
            int l2IC = (lod.l2Indices != null) ? lod.l2Indices.length : 0;

            ByteArrayOutputStream baos = new ByteArrayOutputStream(16384);
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(Integer.reverseBytes(MAGIC_UMSH));
            dos.writeInt(Integer.reverseBytes(MESH_FORMAT_VERSION));
            dos.writeLong(Long.reverseBytes(objFile.length()));
            dos.writeLong(Long.reverseBytes(objFile.lastModified()));
            writeUtf8String(dos, mtlPath != null ? mtlPath : "");
            dos.writeLong(Long.reverseBytes(mtlSize));
            dos.writeLong(Long.reverseBytes(mtlMtime));
            int tCnt = (texPaths != null) ? texPaths.length : 0;
            dos.writeInt(Integer.reverseBytes(tCnt));
            for (int i = 0; i < tCnt; i++) {
                writeUtf8String(dos, texPaths[i]);
                dos.writeLong(Long.reverseBytes(texSizes[i]));
                dos.writeLong(Long.reverseBytes(texMtimes[i]));
            }
            int lodBits = (lodEnabled ? 1 : 0) | (boxProxies ? 2 : 0);
            dos.writeByte(lodBits);
            dos.writeInt(Integer.reverseBytes(lod.flags));
            for (int i = 0; i < 6; i++) {
                dos.writeInt(Integer.reverseBytes(Float.floatToRawIntBits(lod.bounds6[i])));
            }
            dos.writeLong(Long.reverseBytes(texHash));
            dos.writeInt(Integer.reverseBytes(origW));
            dos.writeInt(Integer.reverseBytes(origH));
            dos.writeInt(Integer.reverseBytes(l0VC));
            dos.writeInt(Integer.reverseBytes(l0IC));
            dos.writeInt(Integer.reverseBytes(l1VC));
            dos.writeInt(Integer.reverseBytes(l1IC));
            dos.writeInt(Integer.reverseBytes(l2VC));
            dos.writeInt(Integer.reverseBytes(l2IC));

            writeFloatsLe(dos, lod.l0Verts);
            writeIntsLe(dos, lod.l0Indices);
            if (l1VC > 0 && l1IC > 0) {
                writeFloatsLe(dos, lod.l1Verts);
                writeIntsLe(dos, lod.l1Indices);
            }
            if (l2VC > 0 && l2IC > 0) {
                writeFloatsLe(dos, lod.l2Verts);
                writeIntsLe(dos, lod.l2Indices);
            }

            byte[] body = baos.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(body);
            int crcVal = (int) crc.getValue();

            byte[] full = new byte[body.length + 4];
            System.arraycopy(body, 0, full, 0, body.length);
            full[body.length]     = (byte) crcVal;
            full[body.length + 1] = (byte) (crcVal >>> 8);
            full[body.length + 2] = (byte) (crcVal >>> 16);
            full[body.length + 3] = (byte) (crcVal >>> 24);

            atomicWriteBytes(path, full);
            if (writesSincePrune.incrementAndGet() >= 256) {
                writesSincePrune.set(0);
                triggerPruneIfOverQuotaAsync();
            }
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][Cache] Failed writing mesh cache " + path + ": " + t.getMessage());
        }
    }

    public static DecodedMesh readMeshFile(Path path) {
        try {
            if (!Files.isRegularFile(path)) return null;
            byte[] all = Files.readAllBytes(path);
            if (all.length < 64) return null;

            if (!verifyTrailingCrc32(all)) {
                quietDelete(path);
                return null;
            }

            ByteBuffer bb = ByteBuffer.wrap(all, 0, all.length - 4).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt() != MAGIC_UMSH || bb.getInt() != MESH_FORMAT_VERSION) {
                quietDelete(path);
                return null;
            }
            long objSize = bb.getLong();
            long objMtime = bb.getLong();
            String mtlPath = readUtf8String(bb);
            long mtlSize = bb.getLong();
            long mtlMtime = bb.getLong();
            int tCnt = bb.getInt();
            if (tCnt < 0 || tCnt > 1024) {
                quietDelete(path);
                return null;
            }
            String[] texPaths = new String[tCnt];
            long[] texSizes = new long[tCnt];
            long[] texMtimes = new long[tCnt];
            for (int i = 0; i < tCnt; i++) {
                texPaths[i] = readUtf8String(bb);
                texSizes[i] = bb.getLong();
                texMtimes[i] = bb.getLong();
            }
            int lodBits = bb.get() & 0xFF;
            boolean lodEnabled = (lodBits & 1) != 0;
            boolean boxProxies = (lodBits & 2) != 0;
            int flags = bb.getInt();
            float[] bounds6 = new float[6];
            for (int i = 0; i < 6; i++) bounds6[i] = bb.getFloat();
            long texHash = bb.getLong();
            int origW = bb.getInt();
            int origH = bb.getInt();
            int l0V = bb.getInt(), l0I = bb.getInt();
            int l1V = bb.getInt(), l1I = bb.getInt();
            int l2V = bb.getInt(), l2I = bb.getInt();

            int expectedPayloadBytes = (l0V + l1V + l2V) * 36 + (l0I + l1I + l2I) * 4;
            if (expectedPayloadBytes <= 0 || bb.remaining() != expectedPayloadBytes) {
                quietDelete(path);
                return null;
            }
            byte[] payload = new byte[expectedPayloadBytes];
            bb.get(payload);

            return new DecodedMesh(
                objSize, objMtime, mtlPath, mtlSize, mtlMtime, texPaths, texSizes, texMtimes,
                lodEnabled, boxProxies, flags, bounds6, texHash, origW, origH, l0V, l0I, l1V, l1I, l2V, l2I, payload
            );
        } catch (Throwable t) {
            quietDelete(path);
            return null;
        }
    }

    public static DecodedTex readTexFile(Path path) {
        try {
            if (!Files.isRegularFile(path)) return null;
            byte[] all = Files.readAllBytes(path);
            if (all.length < 48) return null;

            if (!verifyTrailingCrc32(all)) {
                quietDelete(path);
                return null;
            }

            ByteBuffer bb = ByteBuffer.wrap(all, 0, all.length - 4).order(ByteOrder.LITTLE_ENDIAN);
            if (bb.getInt() != MAGIC_UTEX || bb.getInt() != FORMAT_VERSION) {
                quietDelete(path);
                return null;
            }
            int fmt = bb.getInt();
            int drawnW = bb.getInt();
            int drawnH = bb.getInt();
            int padW = bb.getInt();
            int padH = bb.getInt();
            int mipCount = bb.getInt();
            if (mipCount < 1 || mipCount > 4) {
                quietDelete(path);
                return null;
            }
            int[] mipLens = new int[4];
            int totalMipBytes = 0;
            for (int i = 0; i < 4; i++) {
                mipLens[i] = bb.getInt();
                if (mipLens[i] < 0) {
                    quietDelete(path);
                    return null;
                }
                totalMipBytes += mipLens[i];
            }
            if (bb.remaining() != totalMipBytes) {
                quietDelete(path);
                return null;
            }
            byte[] mipBytes = new byte[totalMipBytes];
            bb.get(mipBytes);
            return new DecodedTex(fmt, drawnW, drawnH, padW, padH, mipLens, mipBytes);
        } catch (Throwable t) {
            quietDelete(path);
            return null;
        }
    }

    private static boolean isFingerprintValid(File objFile, DecodedMesh mesh) {
        if (mesh.lodEnabled != OptimizerConfig.runtimeLodEnabled
            || mesh.boxProxies != OptimizerConfig.lod2BoxProxiesEnabled) {
            return false;
        }
        if (objFile.length() != mesh.objSize || objFile.lastModified() != mesh.objMtime) {
            return false;
        }
        if (mesh.mtlPath != null && !mesh.mtlPath.isEmpty()) {
            File mf = new File(mesh.mtlPath);
            if (!mf.exists() || mf.length() != mesh.mtlSize || mf.lastModified() != mesh.mtlMtime) {
                return false;
            }
        }
        for (int i = 0; i < mesh.texPaths.length; i++) {
            File tf = new File(mesh.texPaths[i]);
            if (!tf.exists() || tf.length() != mesh.texSizes[i] || tf.lastModified() != mesh.texMtimes[i]) {
                return false;
            }
        }
        return true;
    }

    private static StagedUniversalModel buildStaged(
        String artKey, long meshHash, DecodedMesh m, DecodedTex t, TexMeta meta, boolean needTex
    ) {
        int l0VB = m.l0VCnt * 36, l0IB = m.l0ICnt * 4;
        int l1VB = m.l1VCnt * 36, l1IB = m.l1ICnt * 4;
        int l2VB = m.l2VCnt * 36, l2IB = m.l2ICnt * 4;
        int texB = (needTex && t != null) ? t.mipBytes.length : 0;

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
        int srcPos = 0;
        if (l0VB > 0) { putSlice(buf, l0VOff, m.payloadLe, srcPos, l0VB); srcPos += l0VB; }
        if (l0IB > 0) { putSlice(buf, l0IOff, m.payloadLe, srcPos, l0IB); srcPos += l0IB; }
        if (l1VB > 0) { putSlice(buf, l1VOff, m.payloadLe, srcPos, l1VB); srcPos += l1VB; }
        if (l1IB > 0) { putSlice(buf, l1IOff, m.payloadLe, srcPos, l1IB); srcPos += l1IB; }
        if (l2VB > 0) { putSlice(buf, l2VOff, m.payloadLe, srcPos, l2VB); srcPos += l2VB; }
        if (l2IB > 0) { putSlice(buf, l2IOff, m.payloadLe, srcPos, l2IB); }
        if (texB > 0 && t != null) {
            putSlice(buf, texOff, t.mipBytes, 0, texB);
        }

        int fmt = (t != null) ? t.format : meta.format;
        int drawnW = (t != null) ? t.drawnW : meta.drawnW;
        int drawnH = (t != null) ? t.drawnH : meta.drawnH;
        int padW = (t != null) ? t.padW : meta.padW;
        int padH = (t != null) ? t.padH : meta.padH;
        int[] mipLens = (t != null) ? t.mipLens : null;

        return new StagedUniversalModel(
            artKey, meshHash, m.texHash, m.flags, m.bounds6,
            fmt, m.origW, m.origH, drawnW, drawnH, padW, padH,
            m.l0VCnt, m.l0ICnt, m.l1VCnt, m.l1ICnt, m.l2VCnt, m.l2ICnt,
            System.nanoTime(), buf, totalBytes,
            l0VOff, l0VB, l1VOff, l1VB, l2VOff, l2VB,
            l0IOff, l0IB, l1IOff, l1IB, l2IOff, l2IB,
            texOff, texB, mipLens
        );
    }

    private static void putSlice(ByteBuffer dst, int dstOff, byte[] src, int srcOff, int len) {
        dst.position(dstOff);
        dst.put(src, srcOff, len);
        dst.position(0);
    }

    public static void recordColdBuildNanos(long nanos) {
        if (nanos > 0L) coldBuildNanos.addAndGet(nanos);
    }

    public static void recordCacheMiss() {
        cacheMisses.incrementAndGet();
    }

    public static void triggerPruneIfOverQuotaAsync() {
        if (!pruneRunning.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                pruneToQuota();
            } finally {
                pruneRunning.set(false);
            }
        }, "VPO-CachePrune");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    public static long pruneToQuota() {
        Path root = cacheRoot;
        if (!Files.isDirectory(root)) {
            approxDiskBytes.set(0L);
            return 0L;
        }
        long quotaBytes = Math.max(64L, OptimizerConfig.diskCacheQuotaMiB) << 20;
        List<Path> files = new ArrayList<>();
        long total = 0L;
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (Files.isRegularFile(p)) {
                    total += Files.size(p);
                    files.add(p);
                }
            }
        } catch (IOException ignored) {}

        if (total > quotaBytes) {
            long target = (long) (quotaBytes * 0.85);
            files.sort(Comparator.comparingLong(p -> {
                try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0L; }
            }));
            for (Path p : files) {
                if (total <= target) break;
                try {
                    long sz = Files.size(p);
                    if (Files.deleteIfExists(p)) {
                        total -= sz;
                    }
                } catch (IOException ignored) {}
            }
        }
        approxDiskBytes.set(total);
        return total;
    }

    public static void clearDiskCacheAsync() {
        Thread t = new Thread(() -> {
            try {
                Path root = cacheRoot;
                if (Files.isDirectory(root)) {
                    try (Stream<Path> s = Files.walk(root)) {
                        List<Path> all = s.sorted(Comparator.reverseOrder()).toList();
                        for (Path p : all) {
                            if (!p.equals(root)) {
                                Files.deleteIfExists(p);
                            }
                        }
                    }
                }
                ART_KEY_META.clear();
                approxDiskBytes.set(0L);
                pz.viewpoint.optimizer.gpu.AtlasDiskCache.clearDiskCacheBlocking();
                System.out.println("[PZViewpointOptimizer][Cache] Cleared local UCACHE v1 + atlas_bc directories.");
            } catch (Throwable err) {
                System.err.println("[PZViewpointOptimizer][Cache] Error clearing cache: " + err.getMessage());
            }
        }, "VPO-CacheClear");
        t.setDaemon(true);
        t.start();
    }

    // Pure-Java XXH64 implementation (fast deterministic 64-bit hash for paths & textures)
    private static final long PRIME1 = -7046029288634856825L;
    private static final long PRIME2 = -4417276706812531889L;
    private static final long PRIME3 =  1609587929392839161L;
    private static final long PRIME4 = -8796714831421723037L;
    private static final long PRIME5 =  2870177450012600261L;

    public static long xxh64(byte[] data, int off, int len, long seed) {
        long hash;
        int idx = off;
        int end = off + len;

        if (len >= 32) {
            long v1 = seed + PRIME1 + PRIME2;
            long v2 = seed + PRIME2;
            long v3 = seed;
            long v4 = seed - PRIME1;
            int limit = end - 32;
            while (idx <= limit) {
                v1 = round64(v1, getLeLong(data, idx)); idx += 8;
                v2 = round64(v2, getLeLong(data, idx)); idx += 8;
                v3 = round64(v3, getLeLong(data, idx)); idx += 8;
                v4 = round64(v4, getLeLong(data, idx)); idx += 8;
            }
            hash = Long.rotateLeft(v1, 1) + Long.rotateLeft(v2, 7) + Long.rotateLeft(v3, 12) + Long.rotateLeft(v4, 18);
            hash = mergeRound64(hash, v1);
            hash = mergeRound64(hash, v2);
            hash = mergeRound64(hash, v3);
            hash = mergeRound64(hash, v4);
        } else {
            hash = seed + PRIME5;
        }
        hash += len;

        while (idx + 8 <= end) {
            long k1 = round64(0L, getLeLong(data, idx));
            hash ^= k1;
            hash = Long.rotateLeft(hash, 27) * PRIME1 + PRIME4;
            idx += 8;
        }
        while (idx + 4 <= end) {
            long k1 = (getLeInt(data, idx) & 0xFFFFFFFFL) * PRIME1;
            hash ^= k1;
            hash = Long.rotateLeft(hash, 23) * PRIME2 + PRIME3;
            idx += 4;
        }
        while (idx < end) {
            hash ^= (data[idx] & 0xFFL) * PRIME5;
            hash = Long.rotateLeft(hash, 11) * PRIME1;
            idx++;
        }

        hash ^= hash >>> 33;
        hash *= PRIME2;
        hash ^= hash >>> 29;
        hash *= PRIME3;
        hash ^= hash >>> 32;
        return hash;
    }

    public static long xxh64String(String s) {
        if (s == null) return 0L;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return xxh64(b, 0, b.length, 0x9E3779B97F4A7C15L);
    }

    private static long round64(long acc, long input) {
        acc += input * PRIME2;
        acc = Long.rotateLeft(acc, 31);
        return acc * PRIME1;
    }

    private static long mergeRound64(long acc, long val) {
        val = round64(0L, val);
        acc ^= val;
        return acc * PRIME1 + PRIME4;
    }

    private static long getLeLong(byte[] b, int o) {
        return ((long) b[o] & 0xFFL)
            | (((long) b[o + 1] & 0xFFL) << 8)
            | (((long) b[o + 2] & 0xFFL) << 16)
            | (((long) b[o + 3] & 0xFFL) << 24)
            | (((long) b[o + 4] & 0xFFL) << 32)
            | (((long) b[o + 5] & 0xFFL) << 40)
            | (((long) b[o + 6] & 0xFFL) << 48)
            | (((long) b[o + 7] & 0xFFL) << 56);
    }

    private static int getLeInt(byte[] b, int o) {
        return (b[o] & 0xFF)
            | ((b[o + 1] & 0xFF) << 8)
            | ((b[o + 2] & 0xFF) << 16)
            | ((b[o + 3] & 0xFF) << 24);
    }

    public static String toHex16(long v) {
        return String.format(Locale.ROOT, "%016x", v);
    }

    private static boolean verifyTrailingCrc32(byte[] all) {
        int payloadLen = all.length - 4;
        CRC32 crc = new CRC32();
        crc.update(all, 0, payloadLen);
        int expected = (int) crc.getValue();
        int stored = getLeInt(all, payloadLen);
        return expected == stored;
    }

    private static void atomicWriteBytes(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + "." + Thread.currentThread().threadId() + ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void quietDelete(Path p) {
        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
    }

    private static void writeUtf8String(DataOutputStream dos, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(Integer.reverseBytes(b.length));
        dos.write(b);
    }

    private static String readUtf8String(ByteBuffer bb) {
        int len = bb.getInt();
        if (len < 0 || len > 65536 || len > bb.remaining()) {
            throw new IllegalStateException("Corrupt UTF8 length in cache: " + len);
        }
        if (len == 0) return "";
        byte[] b = new byte[len];
        bb.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeFloatsLe(DataOutputStream dos, float[] arr) throws IOException {
        for (float f : arr) {
            dos.writeInt(Integer.reverseBytes(Float.floatToRawIntBits(f)));
        }
    }

    private static void writeIntsLe(DataOutputStream dos, int[] arr) throws IOException {
        for (int v : arr) {
            dos.writeInt(Integer.reverseBytes(v));
        }
    }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "ucache(hit=%d,miss=%d,dedup=%d,coldMs=%.0f,disk=%dM)",
            cacheHits.get(),
            cacheMisses.get(),
            texDedupHits.get(),
            coldBuildNanos.get() * 1e-6,
            approxDiskBytes.get() >> 20
        );
    }

    private UniversalCacheManager() {}
}
