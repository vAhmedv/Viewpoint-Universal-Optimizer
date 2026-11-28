package pz.viewpoint.optimizer.patches;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Path;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.DdsHelper;
import pz.viewpoint.optimizer.UniversalHooks;
import viewpoint.render.PackData;
import viewpoint.render.PackModels;

public class Patch_PackLoads {

    /**
     * Intercepts Viewpoint's PackLoads.load(File, Path) for ALL 3D model packs:
     * - Warm cache hit: skips OBJ parsing + PNG decoding, returns off-heap staged sentinel.
     * - Cold miss: lets Viewpoint parse normally, then compiles BC7/BC3 + LOD0/1/2 + UCACHE v1.
     */
    @Patch(className = "viewpoint.packs.PackLoads", methodName = "load", strictMatch = true)
    public static class LoadUniversal {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) File objFile,
            @Argument(1) Path root
        ) {
            return UniversalHooks.tryWarmCacheLoad(objFile);
        }

        @OnExit
        public static void exit(
            @Argument(0) File objFile,
            @Argument(1) Path root,
            @Return(readOnly = false) PackData returnValue
        ) {
            returnValue = UniversalHooks.onPackLoadExit(objFile, root, returnValue);
        }
    }

    /**
     * Expands in-flight async worker queue beyond Viewpoint's hardcoded IN_FLIGHT=8 limit
     * while respecting staging RAM headroom.
     */
    @Patch(className = "viewpoint.packs.PackLoads", methodName = "frame", strictMatch = true)
    public static class FramePumpPatch {
        @OnExit
        public static void exit() {
            UniversalHooks.pumpExtraPackLoads();
        }
    }

    @Patch(className = "viewpoint.packs.PackLoads", methodName = "single")
    public static class Single {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) Object meshObj,
            @Argument(1) File textureFile
        ) {
            return DdsHelper.isDds(textureFile);
        }

        @OnExit
        public static void exit(
            @Argument(0) Object meshObj,
            @Argument(1) File textureFile,
            @Return(readOnly = false) PackData returnValue
        ) {
            if (DdsHelper.isDds(textureFile)) {
                try {
                    File ddsFile = textureFile;
                    if (!ddsFile.getName().toLowerCase().endsWith(".dds")) {
                        File companion = DdsHelper.getDdsCompanion(textureFile);
                        if (companion != null) ddsFile = companion;
                    }

                    String canonical = ddsFile.getCanonicalPath();
                    Class<?> meshClass = meshObj.getClass();
                    Method verticesMethod = meshClass.getDeclaredMethod("vertices");
                    Method indicesMethod = meshClass.getDeclaredMethod("indices");
                    verticesMethod.setAccessible(true);
                    indicesMethod.setAccessible(true);
                    float[] vertices = (float[]) verticesMethod.invoke(meshObj);
                    int[] indices = (int[]) indicesMethod.invoke(meshObj);

                    if (PackModels.artOnGpu(canonical)) {
                        returnValue = new PackData(vertices, indices, canonical, 0, 0, 0, 0, null);
                        return;
                    }

                    DdsHelper.DdsData ddsData = DdsHelper.read(ddsFile);
                    returnValue = new PackData(
                        vertices,
                        indices,
                        canonical,
                        ddsData.width(),
                        ddsData.height(),
                        ddsData.paddedWidth(),
                        ddsData.paddedHeight(),
                        ddsData.levels()
                    );
                } catch (Exception e) {
                    System.err.println("[PZViewpointOptimizer] Error in PackLoads.single DDS patch: " + e.getMessage());
                }
            }
        }
    }
}
