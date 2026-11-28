package pz.viewpoint.optimizer.patches;

import java.lang.reflect.Field;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.UniversalHooks;
import viewpoint.platform.Pool;

/**
 * Ensures WallArray.most() and Pool.WALLS respect the optimizer's hardware wall-face floor
 * even after Viewpoint applies a low preset (e.g. Potato setting memory.wallMiB=64).
 */
public class Patch_WallArray {

    private static final long LAYER0_BYTES = 76_384L; // 64x224 RGBA8 5 mips
    private static volatile Field fMostLayers;
    private static volatile boolean lookedUp = false;

    public static int computeFloorWallLayers(int vanillaLayers) {
        int maxHw = 2048;
        try {
            if (!lookedUp) {
                lookedUp = true;
                Field f = Class.forName("viewpoint.render.WallArray").getDeclaredField("mostLayers");
                f.setAccessible(true);
                fMostLayers = f;
            }
            if (fMostLayers != null) {
                int hw = fMostLayers.getInt(null);
                if (hw > 0 && hw < Integer.MAX_VALUE) {
                    maxHw = hw;
                }
            }
        } catch (Throwable ignored) {}

        long targetBytes = Math.max(OptimizerConfig.getWallPoolCapBytes(), Pool.WALLS.cap());
        int targetLayers = (int) Math.min(maxHw, Math.max(256L, targetBytes / LAYER0_BYTES));
        return Math.max(vanillaLayers, targetLayers);
    }

    @Patch(className = "viewpoint.render.WallArray", methodName = "most", strictMatch = false)
    public static class MostLayersPatch {
        @OnExit
        public static void exit(@Return(readOnly = false) int returnValue) {
            returnValue = computeFloorWallLayers(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.WallBakes", methodName = "update", strictMatch = false)
    public static class WallBakesPoolSyncPatch {
        @OnExit
        public static void exit() {
            UniversalHooks.ensureWallPoolFloor();
        }
    }
}
