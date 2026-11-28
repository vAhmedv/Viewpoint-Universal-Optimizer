package pz.viewpoint.optimizer.patches;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;
import pz.viewpoint.optimizer.DdsHelper;
import pz.viewpoint.optimizer.UniversalHooks;
import pz.viewpoint.optimizer.gpu.GlBackend;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;
import viewpoint.render.PackData;
import viewpoint.render.PackModel;

public class Patch_PackArt {

    public static final int GL_COMPRESSED_RGBA_BPTC_UNORM = 0x8E8C;
    public static final int GL_RGBA8 = 32856;

    public static final BitSet COMPRESSED_PAGES = new BitSet();

    public static Constructor<?> PLACED_CONSTRUCTOR;
    public static Constructor<?> ART_SHELVES_CONSTRUCTOR;
    public static Method TAKE_METHOD;
    public static Method FITS_METHOD;
    public static Field TEXTURES_FIELD;
    public static Field SHELVES_FIELD;
    public static Field PAGE_BYTES_FIELD;

    private static Field fModelArtPage, fModelArtX, fModelArtY, fModelArtW;
    private static ByteBuffer reusableUploadScratch = null;
    private static int reusableScratchCap = 0;

    static {
        try {
            Class<?> placedClass = Class.forName("viewpoint.render.PackArt$Placed");
            PLACED_CONSTRUCTOR = placedClass.getDeclaredConstructor(int.class, int[].class, PackData.class, int.class);
            PLACED_CONSTRUCTOR.setAccessible(true);

            Class<?> artShelvesClass = Class.forName("viewpoint.render.ArtShelves");
            ART_SHELVES_CONSTRUCTOR = artShelvesClass.getDeclaredConstructor(int.class, int.class);
            ART_SHELVES_CONSTRUCTOR.setAccessible(true);
            TAKE_METHOD = artShelvesClass.getDeclaredMethod("take", int.class, int.class);
            TAKE_METHOD.setAccessible(true);

            Class<?> packArtClass = Class.forName("viewpoint.render.PackArt");
            TEXTURES_FIELD = packArtClass.getDeclaredField("textures");
            TEXTURES_FIELD.setAccessible(true);
            SHELVES_FIELD = packArtClass.getDeclaredField("shelves");
            SHELVES_FIELD.setAccessible(true);
            FITS_METHOD = packArtClass.getDeclaredMethod("fits", PackData.class);
            FITS_METHOD.setAccessible(true);
            PAGE_BYTES_FIELD = packArtClass.getDeclaredField("PAGE_BYTES");
            PAGE_BYTES_FIELD.setAccessible(true);

            fModelArtPage = PackModel.class.getDeclaredField("artPage");
            fModelArtPage.setAccessible(true);
            fModelArtX = PackModel.class.getDeclaredField("artX");
            fModelArtX.setAccessible(true);
            fModelArtY = PackModel.class.getDeclaredField("artY");
            fModelArtY.setAccessible(true);
            fModelArtW = PackModel.class.getDeclaredField("artW");
            fModelArtW.setAccessible(true);
        } catch (Exception e) {
            System.err.println("[PZViewpointOptimizer] Failed to reflect PackArt helpers: " + e);
        }
    }

    private static ByteBuffer acquireUploadScratch(int minBytes) {
        if (reusableUploadScratch == null || reusableScratchCap < minBytes) {
            int nextCap = Math.max(256 * 1024, Math.max(minBytes, reusableScratchCap * 2));
            if (reusableUploadScratch != null) {
                MemoryUtil.memFree(reusableUploadScratch);
            }
            reusableUploadScratch = MemoryUtil.memAlloc(nextCap);
            reusableScratchCap = nextCap;
        }
        return reusableUploadScratch;
    }

    public static boolean isDataDds(PackData data) {
        if (data == null || data.levels() == null) return false;
        if (data.art() != null) {
            String artPath = data.art().toLowerCase();
            if (artPath.endsWith(".dds") || DdsHelper.isDds(new File(data.art()))) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public static ArrayList<Integer> getTexturesList() throws Exception {
        return (ArrayList<Integer>) TEXTURES_FIELD.get(null);
    }

    @SuppressWarnings("unchecked")
    public static ArrayList<Object> getShelvesList() throws Exception {
        return (ArrayList<Object>) SHELVES_FIELD.get(null);
    }

    public static boolean fits(PackData data) {
        try {
            return (boolean) FITS_METHOD.invoke(null, data);
        } catch (Exception e) {
            return data.width() <= 2056 && data.height() <= 2056;
        }
    }

    public static long getPageBytes() {
        try {
            return (long) PAGE_BYTES_FIELD.get(null);
        } catch (Exception e) {
            return UniversalGpuUploader.UNCOMPRESSED_PAGE_BYTES;
        }
    }

    public static void rollbackPage(int pageIdx, int textureId, Object shelf) {
        try {
            if (textureId > 0) GL11.glDeleteTextures(textureId);
        } catch (Throwable ignored) {}
        try {
            ArrayList<Integer> textures = getTexturesList();
            ArrayList<Object> shelves = getShelvesList();
            if (pageIdx < textures.size() && textures.get(pageIdx) == textureId) textures.remove(pageIdx);
            if (pageIdx < shelves.size() && shelves.get(pageIdx) == shelf) shelves.remove(pageIdx);
            COMPRESSED_PAGES.clear(pageIdx);
            UniversalGpuUploader.setPageFormat(pageIdx, 0);
        } catch (Throwable ignored) {}
    }

    public static Object uploadInternal(PackData data, int pageIndex, int[] pos, int owner) throws Exception {
        if (pos == null) return null;

        GlBackend.probeOnGlThread();
        ArrayList<Integer> textures = getTexturesList();
        int texture = textures.get(pageIndex);
        boolean isPageCompressed = COMPRESSED_PAGES.get(pageIndex);
        boolean isDds = isDataDds(data);

        byte[][] levels = data.levels();
        if (isPageCompressed && isDds) {
            for (int i = 0; i < levels.length && i < 4; i++) {
                byte[] levelBytes = levels[i];
                if (levelBytes == null || levelBytes.length == 0) continue;
                int posX = pos[0] >> i;
                int posY = pos[1] >> i;
                int mipW = Math.max(4, data.width() >> i);
                int mipH = Math.max(4, data.height() >> i);

                ByteBuffer buf = acquireUploadScratch(levelBytes.length);
                buf.clear();
                buf.put(levelBytes).flip();
                GlBackend.compressedTexSubImage2D(
                    texture, i, posX, posY, mipW, mipH,
                    GL_COMPRESSED_RGBA_BPTC_UNORM, levelBytes.length, MemoryUtil.memAddress(buf)
                );
            }
        } else {
            int reqW = data.width() + 8;
            int reqH = data.height() + 8;
            ByteBuffer buf = acquireUploadScratch(reqW * reqH * 4);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            for (int lvl = 0; lvl < 4 && lvl < levels.length; lvl++) {
                int w = reqW >> lvl;
                int h = reqH >> lvl;
                int mw = data.width() >> lvl;
                int mh = data.height() >> lvl;
                byte[] src = levels[lvl];
                if (src == null) continue;

                buf.clear().limit(w * h * 4);
                MemoryUtil.memSet(buf, 0);
                for (int y = 0; y < mh; y++) {
                    buf.position(y * w * 4);
                    buf.put(src, y * mw * 4, mw * 4);
                }
                buf.position(0).limit(w * h * 4);
                GlBackend.texSubImage2DRgba(texture, lvl, pos[0] >> lvl, pos[1] >> lvl, w, h, buf);
            }
        }

        return PLACED_CONSTRUCTOR.newInstance(pageIndex, pos, data, owner);
    }

    public static void checkVanillaPageEviction(PackModel model) {
        if (model == null) return;
        try {
            int page = fModelArtPage.getInt(model);
            int x = fModelArtX.getInt(model);
            int y = fModelArtY.getInt(model);
            int w = fModelArtW.getInt(model);
            if (!COMPRESSED_PAGES.get(page)) {
                UniversalGpuUploader.evictArtShelfAndPageIfEmpty(page, x, y, w + 8);
            }
        } catch (Throwable ignored) {}
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "place")
    public static class PlacePatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackData data,
            @Argument(1) long budget,
            @Argument(2) int owner
        ) {
            return true;
        }

        @Advice.OnMethodExit
        public static void exit(
            @Advice.Argument(0) PackData data,
            @Advice.Argument(1) long budget,
            @Advice.Argument(2) int owner,
            @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object returnValue
        ) {
            try {
                GlBackend.probeOnGlThread();
                boolean isDds = isDataDds(data);
                int fmt = isDds ? GlBackend.FMT_BC7 : GlBackend.FMT_RGBA8;
                int gutter = isDds ? 32 : 8;
                int reqW = data.width() + gutter;
                int reqH = data.height() + gutter;

                ArrayList<Integer> textures = getTexturesList();
                ArrayList<Object> shelves = getShelvesList();

                for (int i = 0; i < shelves.size(); i++) {
                    Object shelf = shelves.get(i);
                    if (shelf == null || i >= textures.size() || textures.get(i) == 0) continue;
                    int pageFmt = UniversalGpuUploader.getPageFormat(i);
                    if (pageFmt != fmt && !(fmt == GlBackend.FMT_RGBA8 && pageFmt == 0 && !COMPRESSED_PAGES.get(i))) {
                        continue;
                    }
                    int[] pos = (int[]) TAKE_METHOD.invoke(shelf, reqW, reqH);
                    if (pos != null) {
                        returnValue = uploadInternal(data, i, pos, owner);
                        return;
                    }
                }

                long neededBytes = isDds ? UniversalGpuUploader.COMPRESSED_PAGE_BYTES : getPageBytes();
                if (budget >= neededBytes && fits(data)) {
                    int targetGrain = isDds ? 32 : 8;
                    Object candidateShelf = ART_SHELVES_CONSTRUCTOR.newInstance(2064, targetGrain);
                    int[] pos = (int[]) TAKE_METHOD.invoke(candidateShelf, reqW, reqH);
                    if (pos == null) {
                        returnValue = null;
                        return;
                    }

                    int newTexture = GlBackend.createTexture2DStorage(
                        4, isDds ? GL_COMPRESSED_RGBA_BPTC_UNORM : GL_RGBA8, 2064, 2064
                    );

                    int reuseIdx = -1;
                    for (int i = 0; i < textures.size(); i++) {
                        if (textures.get(i) == 0 && i < shelves.size() && shelves.get(i) == null) {
                            reuseIdx = i;
                            break;
                        }
                    }
                    int newPageIdx;
                    if (reuseIdx >= 0) {
                        newPageIdx = reuseIdx;
                        textures.set(reuseIdx, newTexture);
                        shelves.set(reuseIdx, candidateShelf);
                    } else {
                        newPageIdx = textures.size();
                        textures.add(newTexture);
                        shelves.add(candidateShelf);
                    }
                    COMPRESSED_PAGES.set(newPageIdx, isDds);
                    UniversalGpuUploader.setPageFormat(newPageIdx, fmt);

                    try {
                        Object placed = uploadInternal(data, newPageIdx, pos, owner);
                        if (placed == null) {
                            rollbackPage(newPageIdx, newTexture, candidateShelf);
                            returnValue = null;
                        } else {
                            returnValue = placed;
                        }
                    } catch (Throwable uploadError) {
                        rollbackPage(newPageIdx, newTexture, candidateShelf);
                        returnValue = null;
                    }
                } else {
                    returnValue = null;
                }
            } catch (Exception e) {
                System.err.println("[PZViewpointOptimizer] Error in PackArt.place: " + e);
                returnValue = null;
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "upload")
    public static class UploadPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackData data,
            @Argument(1) int pageIndex,
            @Argument(2) int[] bounds,
            @Argument(3) int owner
        ) {
            return COMPRESSED_PAGES.get(pageIndex) && isDataDds(data);
        }

        @Advice.OnMethodExit
        public static void exit(
            @Advice.Argument(0) PackData data,
            @Advice.Argument(1) int pageIndex,
            @Advice.Argument(2) int[] bounds,
            @Advice.Argument(3) int owner,
            @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object returnValue
        ) {
            if (COMPRESSED_PAGES.get(pageIndex) && isDataDds(data)) {
                try {
                    returnValue = uploadInternal(data, pageIndex, bounds, owner);
                } catch (Exception e) {
                    System.err.println("[PZViewpointOptimizer] Upload error: " + e);
                }
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "has", strictMatch = true)
    public static class HasPatch {
        @OnExit
        public static void exit(@Argument(0) String artKey, @Return(readOnly = false) boolean returnValue) {
            if (!returnValue && UniversalGpuUploader.isArtResident(artKey)) {
                returnValue = true;
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "put", strictMatch = true)
    public static class PutPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) long budget
        ) {
            return UniversalGpuUploader.isUniversalData(data);
        }

        @OnExit
        public static void exit(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) long budget,
            @Return(readOnly = false) boolean returnValue
        ) {
            if (UniversalGpuUploader.isUniversalData(data)) {
                returnValue = UniversalHooks.putArt(model, data, budget);
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "free", strictMatch = true)
    public static class FreePatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) PackModel model) {
            return UniversalHooks.freeArt(model);
        }

        @OnExit
        public static void exit(@Argument(0) PackModel model) {
            // Check empty-page eviction even when vanilla RGBA8 pages are freed
            Patch_PackArt.checkVanillaPageEviction(model);
        }
    }

    @Patch(className = "viewpoint.render.PackArt", methodName = "bytes", strictMatch = true)
    public static class BytesPatch {
        @OnEnter(skipOn = true)
        public static boolean enter() {
            return true;
        }

        @OnExit
        public static void exit(@Return(readOnly = false) long returnValue) {
            returnValue = UniversalGpuUploader.computeRealAtlasBytes();
        }
    }
}
