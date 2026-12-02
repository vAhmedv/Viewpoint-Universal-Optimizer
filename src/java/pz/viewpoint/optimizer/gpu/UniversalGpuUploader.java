package pz.viewpoint.optimizer.gpu;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.cache.UniversalCacheManager;
import pz.viewpoint.optimizer.cache.UniversalStagingCache;
import pz.viewpoint.optimizer.cache.UniversalStagingCache.StagedUniversalModel;
import pz.viewpoint.optimizer.patches.Patch_PackArt;
import viewpoint.render.PackData;
import viewpoint.render.PackModel;
import viewpoint.render.Retirement;

/**
 * Universal GL uploader & memory manager for ALL Viewpoint 3D model packs.
 * - Handles zero-copy off-heap VBO/IBO uploads into PackArena and BC7/BC3/RGBA8 shelf atlas
 *   uploads into PackArt with cross-pack content-hash deduplication.
 * - Registers BOTH cached (3-tier LOD + flags) AND uncached vanilla PackModels in GpuLodTable
 *   so GPU Compute Frustum/Shadow/Sub-Pixel culling covers 100% of active model packs.
 * - Performs fence-safe empty page eviction for both PackArena and PackArt (compressed & raw).
 */
public final class UniversalGpuUploader {

    public static final long ARENA_PAGE_BYTES = 8_912_896L;
    public static final int ARENA_PAGE_VERTICES = 131_072;
    public static final int ARENA_PAGE_INDICES = 1_048_576;
    public static final int ATLAS_MIP_COUNT = 4;
    public static final long COMPRESSED_PAGE_BYTES = 5_658_976L; // 2064x2064 4-mip BC7/BC3
    public static final long UNCOMPRESSED_PAGE_BYTES = 22_635_904L; // 2064x2064 4-mip RGBA8

    private static final int SHELF_USABLE_SIZE = 2048;
    private static final int COMPRESSED_GRAIN = 32;
    private static final int BC7_CLEAR_STRIP_BYTES = 264_192;

    private static final class ResidentTexSlot {
        final int glPage;
        final int format;
        final int x, y;
        final int padW, padH;
        final int drawnW, drawnH;
        final long vramBytes;
        final String registeredArtKey;
        int refCount;

        ResidentTexSlot(
            int glPage, int format, int x, int y,
            int padW, int padH, int drawnW, int drawnH,
            long vramBytes, String registeredArtKey
        ) {
            this.glPage = glPage;
            this.format = format;
            this.x = x;
            this.y = y;
            this.padW = padW;
            this.padH = padH;
            this.drawnW = drawnW;
            this.drawnH = drawnH;
            this.vramBytes = vramBytes;
            this.registeredArtKey = registeredArtKey;
            this.refCount = 1;
        }
    }

    // Cached reflection handles
    private static volatile boolean reflectionReady = false;
    private static Field fArenaPages, fArenaOwned;
    private static Method mArenaNewPage;
    private static Field fPageVao, fPageVertices, fPageIndices, fPageVertexRoom, fPageIndexRoom;
    private static Field fRangesFree;
    private static Method mRangesTake, mRangesAdd;
    private static Method mPoolSharesAdd;
    private static Field fArtTextures, fArtShelves, fArtOwned, fArtOnGpu;
    private static Constructor<?> cArtShelves;
    private static Method mShelfTake, mShelfGive, mShelfEmpty;
    private static Field fModelMeshPage, fModelFirstV, fModelVerts, fModelFirstI, fModelIndices;
    private static Field fModelArtPage, fModelArtX, fModelArtY, fModelArtW, fModelArtH, fModelArtWidth, fModelArtHeight, fModelArtFile;

    // Tracking structures
    private static final HashMap<Integer, int[]> UNIV_MESH_SPANS = new HashMap<>(4096);
    private static final HashMap<Long, ResidentTexSlot> RESIDENT_TEX_BY_HASH = new HashMap<>(2048);
    private static final Set<Long> RESIDENT_TEX_HASHES = ConcurrentHashMap.newKeySet();
    private static final Set<String> RESIDENT_ART_KEYS = ConcurrentHashMap.newKeySet();
    private static final HashMap<String, Integer> ART_KEY_REFS = new HashMap<>(2048);
    private static final HashMap<Integer, Long> MODEL_TO_TEX_HASH = new HashMap<>(4096);
    private static final HashMap<Integer, String> MODEL_TO_ART_KEY = new HashMap<>(4096);
    private static final HashMap<Integer, Integer> MODEL_TO_ARENA_SPAN_V = new HashMap<>(4096);

    // Track format per PackArt page index (0=unallocated/vanillaRGBA8, FMT_BC7, FMT_BC3, FMT_RGBA8)
    private static int[] pageFormats = new int[64];

    private static ByteBuffer bc7BlankStrip = null;
    private static ByteBuffer bc3BlankStrip = null;

    // Telemetry counters
    private static volatile int activeArenaPages = 0;
    private static volatile int totalArenaPageEvictions = 0;
    private static volatile int activeCompressedPages = 0;
    private static volatile int totalPageAllocs = 0;
    private static volatile int totalPageEvictions = 0;
    private static volatile int residentModelCount = 0;
    private static volatile int residentTexCount = 0;
    private static volatile int totalTexUploads = 0;
    private static volatile int totalTexDedupHits = 0;
    private static volatile long residentMeshSpanBytes = 0L;
    private static volatile long residentArtApproxBytes = 0L;

    public static boolean isUniversalData(PackData data) {
        return data != null && data.art() != null && data.art().startsWith("ucache://");
    }

    public static boolean isTextureHashResident(long texHash) {
        return RESIDENT_TEX_HASHES.contains(texHash);
    }

    public static boolean isArtResident(String artKey) {
        return artKey != null && RESIDENT_ART_KEYS.contains(artKey);
    }

    public static void ensureReflection() throws Exception {
        if (reflectionReady) return;
        synchronized (UniversalGpuUploader.class) {
            if (reflectionReady) return;

            Class<?> arenaCls = Class.forName("viewpoint.render.PackArena");
            fArenaPages = arenaCls.getDeclaredField("pages");
            fArenaPages.setAccessible(true);
            fArenaOwned = arenaCls.getDeclaredField("owned");
            fArenaOwned.setAccessible(true);
            mArenaNewPage = arenaCls.getDeclaredMethod("page");
            mArenaNewPage.setAccessible(true);

            Class<?> pageCls = Class.forName("viewpoint.render.PackArena$Page");
            fPageVao = pageCls.getDeclaredField("vao");
            fPageVao.setAccessible(true);
            fPageVertices = pageCls.getDeclaredField("vertices");
            fPageVertices.setAccessible(true);
            fPageIndices = pageCls.getDeclaredField("indices");
            fPageIndices.setAccessible(true);
            fPageVertexRoom = pageCls.getDeclaredField("vertexRoom");
            fPageVertexRoom.setAccessible(true);
            fPageIndexRoom = pageCls.getDeclaredField("indexRoom");
            fPageIndexRoom.setAccessible(true);

            Class<?> rangesCls = Class.forName("viewpoint.render.Ranges");
            fRangesFree = rangesCls.getDeclaredField("free");
            fRangesFree.setAccessible(true);
            mRangesTake = rangesCls.getDeclaredMethod("take", int.class);
            mRangesTake.setAccessible(true);
            mRangesAdd = rangesCls.getDeclaredMethod("add", int.class, int.class);
            mRangesAdd.setAccessible(true);

            Class<?> sharesCls = Class.forName("viewpoint.platform.PoolShares");
            mPoolSharesAdd = sharesCls.getDeclaredMethod("add", int.class, long.class);
            mPoolSharesAdd.setAccessible(true);

            Class<?> artCls = Class.forName("viewpoint.render.PackArt");
            fArtTextures = artCls.getDeclaredField("textures");
            fArtTextures.setAccessible(true);
            fArtShelves = artCls.getDeclaredField("shelves");
            fArtShelves.setAccessible(true);
            fArtOwned = artCls.getDeclaredField("owned");
            fArtOwned.setAccessible(true);
            fArtOnGpu = artCls.getDeclaredField("ON_GPU");
            fArtOnGpu.setAccessible(true);

            Class<?> shelvesCls = Class.forName("viewpoint.render.ArtShelves");
            cArtShelves = shelvesCls.getDeclaredConstructor(int.class, int.class);
            cArtShelves.setAccessible(true);
            mShelfTake = shelvesCls.getDeclaredMethod("take", int.class, int.class);
            mShelfTake.setAccessible(true);
            mShelfGive = shelvesCls.getDeclaredMethod("give", int.class, int.class, int.class);
            mShelfGive.setAccessible(true);
            mShelfEmpty = shelvesCls.getDeclaredMethod("empty");
            mShelfEmpty.setAccessible(true);

            Class<?> pmCls = PackModel.class;
            fModelMeshPage = pmCls.getDeclaredField("meshPage");
            fModelMeshPage.setAccessible(true);
            fModelFirstV = pmCls.getDeclaredField("firstVertex");
            fModelFirstV.setAccessible(true);
            fModelVerts = pmCls.getDeclaredField("vertices");
            fModelVerts.setAccessible(true);
            fModelFirstI = pmCls.getDeclaredField("firstIndex");
            fModelFirstI.setAccessible(true);
            fModelIndices = pmCls.getDeclaredField("indices");
            fModelIndices.setAccessible(true);
            fModelArtPage = pmCls.getDeclaredField("artPage");
            fModelArtPage.setAccessible(true);
            fModelArtX = pmCls.getDeclaredField("artX");
            fModelArtX.setAccessible(true);
            fModelArtY = pmCls.getDeclaredField("artY");
            fModelArtY.setAccessible(true);
            fModelArtW = pmCls.getDeclaredField("artW");
            fModelArtW.setAccessible(true);
            fModelArtH = pmCls.getDeclaredField("artH");
            fModelArtH.setAccessible(true);
            fModelArtWidth = pmCls.getDeclaredField("artWidth");
            fModelArtWidth.setAccessible(true);
            fModelArtHeight = pmCls.getDeclaredField("artHeight");
            fModelArtHeight.setAccessible(true);
            fModelArtFile = pmCls.getDeclaredField("artFile");
            fModelArtFile.setAccessible(true);

            reflectionReady = true;
        }
    }

    public static void setPageFormat(int pageIdx, int fmt) {
        if (pageIdx < 0) return;
        if (pageIdx >= pageFormats.length) {
            pageFormats = Arrays.copyOf(pageFormats, Math.max(pageIdx + 16, pageFormats.length * 2));
        }
        pageFormats[pageIdx] = fmt;
    }

    public static int getPageFormat(int pageIdx) {
        if (pageIdx < 0 || pageIdx >= pageFormats.length) return 0;
        return pageFormats[pageIdx];
    }

    @SuppressWarnings("unchecked")
    public static boolean isArenaPageNull(int pageIdx) {
        try {
            ensureReflection();
            ArrayList<Object> pages = (ArrayList<Object>) fArenaPages.get(null);
            return pageIdx < 0 || pageIdx >= pages.size() || pages.get(pageIdx) == null;
        } catch (Throwable t) {
            return true;
        }
    }

    @SuppressWarnings("unchecked")
    public static int countActiveArenaPages() {
        try {
            ensureReflection();
            ArrayList<Object> pages = (ArrayList<Object>) fArenaPages.get(null);
            int cnt = countNonNullPages(pages);
            activeArenaPages = cnt;
            return cnt;
        } catch (Throwable t) {
            return activeArenaPages;
        }
    }

    public static long computeRealArenaBytes() {
        return (long) countActiveArenaPages() * ARENA_PAGE_BYTES;
    }

    private static int countNonNullPages(ArrayList<Object> pages) {
        int cnt = 0;
        for (int i = 0; i < pages.size(); i++) {
            if (pages.get(i) != null) cnt++;
        }
        return cnt;
    }

    /**
     * Registers a non-cached / vanilla PackModel in GpuLodTable after PackArena.put succeeds
     * so GPU Compute Frustum/Shadow/Sub-Pixel culling still protects external uncached models.
     */
    public static void onVanillaArenaPut(PackModel model) {
        if (model == null) return;
        try {
            ensureReflection();
            float[] b = model.bounds();
            if (b == null || b.length < 6) return;
            int firstI = fModelFirstI.getInt(model);
            int indices = fModelIndices.getInt(model);
            int firstV = fModelFirstV.getInt(model);
            GpuLodTable.put(model.index, firstI, indices, firstV, firstI, indices, firstV, firstI, indices, firstV, 0, b);
        } catch (Throwable ignored) {}
    }

    /**
     * Ensures vanilla PackArena.free() also clears GpuLodTable & evicts empty arena pages.
     */
    @SuppressWarnings("unchecked")
    public static void onVanillaArenaFree(PackModel model) {
        if (model == null) return;
        try {
            ensureReflection();
            GpuLodTable.clear(model.index);
            int meshPage = fModelMeshPage.getInt(model);
            ArrayList<Object> pages = (ArrayList<Object>) fArenaPages.get(null);
            tryEvictEmptyArenaPage(pages, meshPage);
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    private static void tryEvictEmptyArenaPage(ArrayList<Object> pages, int meshPage) throws Exception {
        if (pages == null || meshPage < 0 || meshPage >= pages.size()) return;
        Object page = pages.get(meshPage);
        if (page == null) return;
        Object vRoom = fPageVertexRoom.get(page);
        Object iRoom = fPageIndexRoom.get(page);
        TreeMap<Integer, Integer> vFree = (TreeMap<Integer, Integer>) fRangesFree.get(vRoom);
        TreeMap<Integer, Integer> iFree = (TreeMap<Integer, Integer>) fRangesFree.get(iRoom);
        boolean pageEmpty = vFree.size() == 1 && Integer.valueOf(ARENA_PAGE_VERTICES).equals(vFree.get(0))
            && iFree.size() == 1 && Integer.valueOf(ARENA_PAGE_INDICES).equals(iFree.get(0));
        if (pageEmpty && countNonNullPages(pages) > 1) {
            final int vao = fPageVao.getInt(page);
            final int vbo = fPageVertices.getInt(page);
            final int ibo = fPageIndices.getInt(page);
            pages.set(meshPage, null);
            activeArenaPages = countNonNullPages(pages);
            totalArenaPageEvictions++;
            Retirement.retireDrawing(() -> {
                org.lwjgl.opengl.GL30.glDeleteVertexArrays(vao);
                GL15.glDeleteBuffers(vbo);
                GL15.glDeleteBuffers(ibo);
            });
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean uploadMesh(PackModel model, PackData data, long budget) {
        String artKey = data.art();
        StagedUniversalModel staged = UniversalStagingCache.peek(artKey);
        if (staged == null) {
            UniversalStagingCache.recordMiss();
            staged = UniversalCacheManager.reloadForUpload(artKey, false);
            if (staged == null) {
                return false;
            }
            UniversalStagingCache.put(staged);
        } else {
            UniversalStagingCache.recordHit();
        }

        try {
            ensureReflection();
            GlBackend.probeOnGlThread();

            int totV = staged.totalVertices();
            int totI = staged.totalIndices();
            if (totV > ARENA_PAGE_VERTICES || totI > ARENA_PAGE_INDICES) {
                UniversalStagingCache.releaseKey(artKey);
                return false;
            }

            ArrayList<Object> pages = (ArrayList<Object>) fArenaPages.get(null);
            int targetPageIdx = -1;
            int baseV = -1;
            int baseI = -1;

            for (int p = 0; p < pages.size(); p++) {
                Object page = pages.get(p);
                if (page == null) continue;
                Object vRoom = fPageVertexRoom.get(page);
                int v = (int) mRangesTake.invoke(vRoom, totV);
                if (v < 0) continue;
                Object iRoom = fPageIndexRoom.get(page);
                int i = (int) mRangesTake.invoke(iRoom, totI);
                if (i < 0) {
                    mRangesAdd.invoke(vRoom, v, totV);
                    continue;
                }
                targetPageIdx = p;
                baseV = v;
                baseI = i;
                break;
            }

            if (targetPageIdx < 0) {
                if (budget < ARENA_PAGE_BYTES) {
                    return false;
                }
                Object newPage = mArenaNewPage.invoke(null);
                int reuseIdx = -1;
                for (int i = 0; i < pages.size(); i++) {
                    if (pages.get(i) == null) {
                        reuseIdx = i;
                        break;
                    }
                }
                if (reuseIdx >= 0) {
                    targetPageIdx = reuseIdx;
                    pages.set(reuseIdx, newPage);
                } else {
                    targetPageIdx = pages.size();
                    pages.add(newPage);
                }
                activeArenaPages = countNonNullPages(pages);

                baseV = (int) mRangesTake.invoke(fPageVertexRoom.get(newPage), totV);
                baseI = (int) mRangesTake.invoke(fPageIndexRoom.get(newPage), totI);
                if (baseV < 0 || baseI < 0) {
                    return false;
                }
            }

            Object page = pages.get(targetPageIdx);
            int vboId = fPageVertices.getInt(page);
            int iboId = fPageIndices.getInt(page);

            boolean l1Aliased = staged.isLod1Aliased();
            boolean l2Aliased = staged.isLod2Aliased();

            int l0BaseV = baseV, l0FirstI = baseI;
            int curV = baseV + staged.l0VCnt;
            int curI = baseI + staged.l0ICnt;

            int l1BaseV = l1Aliased ? l0BaseV : curV;
            int l1FirstI = l1Aliased ? l0FirstI : curI;
            int l1Count = l1Aliased ? staged.l0ICnt : staged.l1ICnt;
            if (!l1Aliased) {
                curV += staged.l1VCnt;
                curI += staged.l1ICnt;
            }

            int l2BaseV = l2Aliased ? l1BaseV : curV;
            int l2FirstI = l2Aliased ? l1FirstI : curI;
            int l2Count = l2Aliased ? l1Count : staged.l2ICnt;

            long baseAddr = staged.address();
            if (staged.l0VBytes > 0) GlBackend.bufferSubData(vboId, (long) l0BaseV * 36L, staged.l0VBytes, baseAddr + staged.l0VOff);
            if (staged.l1VBytes > 0) GlBackend.bufferSubData(vboId, (long) l1BaseV * 36L, staged.l1VBytes, baseAddr + staged.l1VOff);
            if (staged.l2VBytes > 0) GlBackend.bufferSubData(vboId, (long) l2BaseV * 36L, staged.l2VBytes, baseAddr + staged.l2VOff);

            if (staged.l0IBytes > 0) GlBackend.bufferSubData(iboId, (long) l0FirstI * 4L, staged.l0IBytes, baseAddr + staged.l0IOff);
            if (staged.l1IBytes > 0) GlBackend.bufferSubData(iboId, (long) l1FirstI * 4L, staged.l1IBytes, baseAddr + staged.l1IOff);
            if (staged.l2IBytes > 0) GlBackend.bufferSubData(iboId, (long) l2FirstI * 4L, staged.l2IBytes, baseAddr + staged.l2IOff);

            fModelMeshPage.setInt(model, targetPageIdx);
            fModelFirstV.setInt(model, l0BaseV);
            fModelVerts.setInt(model, staged.l0VCnt);
            fModelFirstI.setInt(model, l0FirstI);
            fModelIndices.setInt(model, staged.l0ICnt);

            long spanBytes = (long) totV * 36L + (long) totI * 4L;
            mPoolSharesAdd.invoke(fArenaOwned.get(null), model.owner, spanBytes);
            UNIV_MESH_SPANS.put(model.index, new int[] { totV, totI });
            residentModelCount++;
            residentMeshSpanBytes += spanBytes;

            GpuLodTable.put(
                model.index,
                l0FirstI, staged.l0ICnt, l0BaseV,
                l1FirstI, l1Count, l1BaseV,
                l2FirstI, l2Count, l2BaseV,
                staged.flags,
                staged.bounds6
            );
            return true;
        } catch (Throwable t) {
            UniversalStagingCache.releaseKey(artKey);
            System.err.println("[PZViewpointOptimizer] UniversalGpuUploader.uploadMesh error: " + t);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean freeMesh(PackModel model) {
        int[] span = UNIV_MESH_SPANS.remove(model.index);
        if (span == null) {
            onVanillaArenaFree(model);
            return false;
        }
        try {
            ensureReflection();
            int meshPage = fModelMeshPage.getInt(model);
            int firstV = fModelFirstV.getInt(model);
            int firstI = fModelFirstI.getInt(model);
            ArrayList<Object> pages = (ArrayList<Object>) fArenaPages.get(null);
            Object page = (meshPage >= 0 && meshPage < pages.size()) ? pages.get(meshPage) : null;
            if (page != null) {
                mRangesAdd.invoke(fPageVertexRoom.get(page), firstV, span[0]);
                mRangesAdd.invoke(fPageIndexRoom.get(page), firstI, span[1]);
                tryEvictEmptyArenaPage(pages, meshPage);
            }

            long spanBytes = (long) span[0] * 36L + (long) span[1] * 4L;
            mPoolSharesAdd.invoke(fArenaOwned.get(null), model.owner, -spanBytes);
            if (residentModelCount > 0) residentModelCount--;
            residentMeshSpanBytes = Math.max(0L, residentMeshSpanBytes - spanBytes);
            GpuLodTable.clear(model.index);
            return true;
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] freeMesh error: " + t);
            return true;
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean uploadArt(PackModel model, PackData data, long budget) {
        String artKey = data.art();
        StagedUniversalModel staged = UniversalStagingCache.peek(artKey);
        if (staged == null) {
            staged = UniversalCacheManager.reloadForUpload(artKey, true);
            if (staged == null) return false;
        }

        try {
            ensureReflection();
            GlBackend.probeOnGlThread();

            // 1. Cross-pack texture deduplication hit check
            ResidentTexSlot existing = RESIDENT_TEX_BY_HASH.get(staged.texHash);
            if (existing != null) {
                existing.refCount++;
                totalTexDedupHits++;
                MODEL_TO_TEX_HASH.put(model.index, staged.texHash);
                MODEL_TO_ART_KEY.put(model.index, artKey);
                ART_KEY_REFS.merge(artKey, 1, Integer::sum);
                RESIDENT_ART_KEYS.add(artKey);
                try {
                    Set<String> onGpu = (Set<String>) fArtOnGpu.get(null);
                    onGpu.add(artKey);
                } catch (Throwable ignored) {}
                applyModelArtFields(model, artKey, existing);
                UniversalStagingCache.releaseKey(artKey);
                return true;
            }

            if (!staged.hasTexture()) {
                // Texture wasn't included in staged payload; reload with texture now
                staged = UniversalCacheManager.reloadForUpload(artKey, true);
                if (staged == null || !staged.hasTexture()) {
                    UniversalStagingCache.releaseKey(artKey);
                    return false;
                }
            }

            int fmt = staged.texFormat;
            boolean compressed = (fmt != GlBackend.FMT_RGBA8);
            int grain = compressed ? COMPRESSED_GRAIN : 8;
            int reqW = staged.artPadW + grain;
            int reqH = staged.artPadH + grain;

            ArrayList<Integer> textures = (ArrayList<Integer>) fArtTextures.get(null);
            ArrayList<Object> shelves = (ArrayList<Object>) fArtShelves.get(null);

            int targetGlPage = -1;
            int[] pos = null;

            for (int i = 0; i < shelves.size(); i++) {
                if (getPageFormat(i) != fmt) continue;
                Object shelf = shelves.get(i);
                if (shelf == null || i >= textures.size() || textures.get(i) == 0) continue;
                int[] candidate = (int[]) mShelfTake.invoke(shelf, reqW, reqH);
                if (candidate != null) {
                    targetGlPage = i;
                    pos = candidate;
                    break;
                }
            }

            boolean createdNewPage = false;
            int newTexHandle = 0;
            long pageCostBytes = compressed ? COMPRESSED_PAGE_BYTES : UNCOMPRESSED_PAGE_BYTES;

            if (targetGlPage < 0) {
                if (budget < pageCostBytes) {
                    return false;
                }
                Object newShelf = cArtShelves.newInstance(SHELF_USABLE_SIZE, grain);
                pos = (int[]) mShelfTake.invoke(newShelf, reqW, reqH);
                if (pos == null) {
                    UniversalStagingCache.releaseKey(artKey);
                    return false;
                }

                int internalFmt = GlBackend.glInternalFormat(fmt);
                newTexHandle = GlBackend.createTexture2DStorage(ATLAS_MIP_COUNT, internalFmt, 2064, 2064);
                if (compressed) {
                    clearCompressedPageTransparent(newTexHandle, fmt);
                }

                int reuseIdx = -1;
                for (int i = 0; i < textures.size(); i++) {
                    if (textures.get(i) == 0 && i < shelves.size() && shelves.get(i) == null) {
                        reuseIdx = i;
                        break;
                    }
                }
                if (reuseIdx >= 0) {
                    targetGlPage = reuseIdx;
                    textures.set(reuseIdx, newTexHandle);
                    shelves.set(reuseIdx, newShelf);
                } else {
                    targetGlPage = textures.size();
                    textures.add(newTexHandle);
                    shelves.add(newShelf);
                }
                setPageFormat(targetGlPage, fmt);
                Patch_PackArt.COMPRESSED_PAGES.set(targetGlPage, compressed);
                if (compressed) activeCompressedPages++;
                totalPageAllocs++;
                createdNewPage = true;
            }

            int texHandle = textures.get(targetGlPage);
            try {
                uploadAllMips(texHandle, fmt, pos[0], pos[1], staged.artPadW, staged.artPadH, staged.address() + staged.texOff, staged.texMipLens);
            } catch (Throwable uploadErr) {
                Object shelf = shelves.get(targetGlPage);
                if (shelf != null) {
                    try { mShelfGive.invoke(shelf, pos[0], pos[1], reqW); } catch (Throwable ignored) {}
                }
                if (createdNewPage) {
                    final int failTex = newTexHandle;
                    Retirement.retireDrawing(() -> GL11.glDeleteTextures(failTex));
                    textures.set(targetGlPage, 0);
                    shelves.set(targetGlPage, null);
                    setPageFormat(targetGlPage, 0);
                    Patch_PackArt.COMPRESSED_PAGES.clear(targetGlPage);
                    if (compressed && activeCompressedPages > 0) activeCompressedPages--;
                }
                throw uploadErr;
            } finally {
                UniversalStagingCache.releaseKey(artKey);
            }

            ResidentTexSlot slot = new ResidentTexSlot(
                targetGlPage, fmt, pos[0], pos[1],
                staged.artPadW, staged.artPadH, staged.artDrawnW, staged.artDrawnH,
                staged.texBytes, artKey
            );
            RESIDENT_TEX_BY_HASH.put(staged.texHash, slot);
            RESIDENT_TEX_HASHES.add(staged.texHash);
            RESIDENT_ART_KEYS.add(artKey);
            ART_KEY_REFS.merge(artKey, 1, Integer::sum);
            MODEL_TO_TEX_HASH.put(model.index, staged.texHash);
            MODEL_TO_ART_KEY.put(model.index, artKey);

            Set<String> onGpu = (Set<String>) fArtOnGpu.get(null);
            onGpu.add(artKey);

            applyModelArtFields(model, artKey, slot);
            mPoolSharesAdd.invoke(fArtOwned.get(null), model.owner, (long) staged.texBytes);
            residentTexCount++;
            totalTexUploads++;
            residentArtApproxBytes += staged.texBytes;
            return true;
        } catch (Throwable t) {
            UniversalStagingCache.releaseKey(artKey);
            System.err.println("[PZViewpointOptimizer] UniversalGpuUploader.uploadArt error: " + t);
            return false;
        }
    }

    private static void uploadAllMips(
        int texHandle, int fmt, int x, int y, int padW, int padH, long baseAddr, int[] mipLens
    ) {
        int internalFmt = GlBackend.glInternalFormat(fmt);
        boolean compressed = (fmt != GlBackend.FMT_RGBA8);
        int byteOff = 0;

        for (int mip = 0; mip < ATLAS_MIP_COUNT; mip++) {
            int mx = x >> mip;
            int my = y >> mip;
            int mw = Math.max(compressed ? 4 : 1, padW >> mip);
            int mh = Math.max(compressed ? 4 : 1, padH >> mip);
            int mBytes = mipLens[mip];
            if (mBytes <= 0) continue;

            if (compressed) {
                GlBackend.compressedTexSubImage2D(texHandle, mip, mx, my, mw, mh, internalFmt, mBytes, baseAddr + byteOff);
            } else {
                ByteBuffer bb = MemoryUtil.memByteBuffer(baseAddr + byteOff, mBytes);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GlBackend.texSubImage2DRgba(texHandle, mip, mx, my, mw, mh, bb);
            }
            byteOff += mBytes;
        }
    }

    private static void applyModelArtFields(PackModel model, String artKey, ResidentTexSlot slot) throws Exception {
        fModelArtFile.set(model, artKey);
        fModelArtPage.setInt(model, slot.glPage);
        fModelArtX.setInt(model, slot.x);
        fModelArtY.setInt(model, slot.y);
        fModelArtW.setInt(model, slot.padW);
        fModelArtH.setInt(model, slot.padH);
        fModelArtWidth.setInt(model, slot.drawnW);
        fModelArtHeight.setInt(model, slot.drawnH);
    }

    private static void clearCompressedPageTransparent(int texHandle, int fmt) {
        ByteBuffer strip;
        if (fmt == GlBackend.FMT_BC7) {
            if (bc7BlankStrip == null) {
                bc7BlankStrip = MemoryUtil.memCalloc(BC7_CLEAR_STRIP_BYTES);
                long addr = MemoryUtil.memAddress(bc7BlankStrip);
                for (int off = 0; off < BC7_CLEAR_STRIP_BYTES; off += 16) {
                    MemoryUtil.memPutByte(addr + off, (byte) 0x40);
                }
            }
            strip = bc7BlankStrip;
        } else {
            if (bc3BlankStrip == null) {
                bc3BlankStrip = MemoryUtil.memCalloc(BC7_CLEAR_STRIP_BYTES); // all zeroes = transparent black in BC3
            }
            strip = bc3BlankStrip;
        }

        int internalFmt = GlBackend.glInternalFormat(fmt);
        long stripAddr = MemoryUtil.memAddress(strip);
        int maxBlocksInStrip = BC7_CLEAR_STRIP_BYTES / 16;

        for (int mip = 0; mip < ATLAS_MIP_COUNT; mip++) {
            int dim = 2064 >> mip;
            int rowBlocks = (dim + 3) / 4;
            int maxBlockRows = Math.max(1, maxBlocksInStrip / rowBlocks);
            int maxPixelRows = maxBlockRows * 4;

            for (int y = 0; y < dim; y += maxPixelRows) {
                int h = Math.min(maxPixelRows, dim - y);
                int stripBytes = rowBlocks * ((h + 3) / 4) * 16;
                GlBackend.compressedTexSubImage2D(texHandle, mip, 0, y, dim, h, internalFmt, stripBytes, stripAddr);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean freeArt(PackModel model) {
        Long texHash = MODEL_TO_TEX_HASH.remove(model.index);
        String mappedArtKey = MODEL_TO_ART_KEY.remove(model.index);
        if (texHash == null) {
            try {
                ensureReflection();
                String af = (String) fModelArtFile.get(model);
                return af != null && af.startsWith("ucache://");
            } catch (Throwable ignored) {
                return false;
            }
        }
        try {
            ensureReflection();
            if (mappedArtKey != null) {
                Integer prevCnt = ART_KEY_REFS.get(mappedArtKey);
                if (prevCnt == null || prevCnt <= 1) {
                    ART_KEY_REFS.remove(mappedArtKey);
                    RESIDENT_ART_KEYS.remove(mappedArtKey);
                    Set<String> onGpu = (Set<String>) fArtOnGpu.get(null);
                    onGpu.remove(mappedArtKey);
                } else {
                    ART_KEY_REFS.put(mappedArtKey, prevCnt - 1);
                }
            }
            ResidentTexSlot slot = RESIDENT_TEX_BY_HASH.get(texHash);
            if (slot != null && --slot.refCount <= 0) {
                RESIDENT_TEX_BY_HASH.remove(texHash);
                RESIDENT_TEX_HASHES.remove(texHash);
                if (ART_KEY_REFS.getOrDefault(slot.registeredArtKey, 0) <= 0) {
                    ART_KEY_REFS.remove(slot.registeredArtKey);
                    RESIDENT_ART_KEYS.remove(slot.registeredArtKey);
                    Set<String> onGpu = (Set<String>) fArtOnGpu.get(null);
                    onGpu.remove(slot.registeredArtKey);
                }

                mPoolSharesAdd.invoke(fArtOwned.get(null), model.owner, -slot.vramBytes);
                if (residentTexCount > 0) residentTexCount--;
                residentArtApproxBytes = Math.max(0L, residentArtApproxBytes - slot.vramBytes);

                int grain = (slot.format != GlBackend.FMT_RGBA8) ? COMPRESSED_GRAIN : 8;
                evictArtShelfAndPageIfEmpty(slot.glPage, slot.x, slot.y, slot.padW + grain);
            }
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] freeArt error: " + t);
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    public static void evictArtShelfAndPageIfEmpty(int glPage, int x, int y, int widthWithGutter) {
        try {
            ensureReflection();
            ArrayList<Integer> textures = (ArrayList<Integer>) fArtTextures.get(null);
            ArrayList<Object> shelves = (ArrayList<Object>) fArtShelves.get(null);
            if (glPage >= 0 && glPage < shelves.size()) {
                Object shelf = shelves.get(glPage);
                if (shelf != null) {
                    mShelfGive.invoke(shelf, x, y, widthWithGutter);
                    if ((boolean) mShelfEmpty.invoke(shelf)) {
                        final int tex = textures.get(glPage);
                        if (tex != 0) {
                            textures.set(glPage, 0);
                            Retirement.retireDrawing(() -> GL11.glDeleteTextures(tex));
                        }
                        shelves.set(glPage, null);
                        if (getPageFormat(glPage) != GlBackend.FMT_RGBA8 && getPageFormat(glPage) != 0 && activeCompressedPages > 0) {
                            activeCompressedPages--;
                        }
                        setPageFormat(glPage, 0);
                        Patch_PackArt.COMPRESSED_PAGES.clear(glPage);
                        totalPageEvictions++;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    public static long computeRealAtlasBytes() {
        try {
            ensureReflection();
            ArrayList<Integer> textures = (ArrayList<Integer>) fArtTextures.get(null);
            long total = 0L;
            for (int i = 0; i < textures.size(); i++) {
                if (textures.get(i) == 0) continue;
                total += Patch_PackArt.COMPRESSED_PAGES.get(i) ? COMPRESSED_PAGE_BYTES : UNCOMPRESSED_PAGE_BYTES;
            }
            return total;
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static String telemetrySummary() {
        return String.format(
            Locale.ROOT,
            "uModels=%d meshSpan=%dM(arenaEvict=%d) uTex=%d(dedup=%d,up=%d,art=%dM) compPages=%d(alloc=%d,evict=%d) %s",
            residentModelCount,
            residentMeshSpanBytes >> 20,
            totalArenaPageEvictions,
            residentTexCount,
            totalTexDedupHits,
            totalTexUploads,
            residentArtApproxBytes >> 20,
            activeCompressedPages,
            totalPageAllocs,
            totalPageEvictions,
            UniversalStagingCache.telemetrySummary()
        );
    }

    private UniversalGpuUploader() {}
}
