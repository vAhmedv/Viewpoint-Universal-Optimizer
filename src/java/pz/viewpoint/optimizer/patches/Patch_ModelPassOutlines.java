package pz.viewpoint.optimizer.patches;

import java.lang.reflect.Field;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import pz.viewpoint.optimizer.OptimizerConfig;

/**
 * Optimizes ModelPass.outlines and TargetOutline resolution:
 * 1. Skips silhouettes FBO bind/clear/draw whenever all outlined draws in the run [start..end)
 *    are off-frustum or invisible.
 * 2. Scales TargetOutline mask FBO to 1/2 resolution on Potato/Low GPUs (blur already runs at 1/2).
 */
public class Patch_ModelPassOutlines {

    private static volatile boolean refReady = false;
    private static Field fPlainVp, fDrawsValues, fDrawsFlags;
    private static final FrustumIntersection FRUSTUM = new FrustumIntersection();

    private static void ensureRef(Object frameObj, Object drawsObj) throws Exception {
        if (refReady) return;
        synchronized (Patch_ModelPassOutlines.class) {
            if (refReady) return;
            fPlainVp = frameObj.getClass().getDeclaredField("plainViewProjection");
            fPlainVp.setAccessible(true);
            fDrawsValues = drawsObj.getClass().getDeclaredField("values");
            fDrawsValues.setAccessible(true);
            fDrawsFlags = drawsObj.getClass().getDeclaredField("flags");
            fDrawsFlags.setAccessible(true);
            refReady = true;
        }
    }

    public static boolean shouldSkipSilhouettes(Object frameObj, Object drawsObj, int start, int end) {
        if (!OptimizerConfig.outlineOptEnabled || frameObj == null || drawsObj == null) {
            return false;
        }
        try {
            ensureRef(frameObj, drawsObj);
            Matrix4f vp = (Matrix4f) fPlainVp.get(frameObj);
            float[] vals = (float[]) fDrawsValues.get(drawsObj);
            int[] flags = (int[]) fDrawsFlags.get(drawsObj);
            if (vp == null || vals == null || flags == null) {
                return false;
            }
            FRUSTUM.set(vp);
            for (int i = start; i < end && i < flags.length; i++) {
                if ((flags[i] & 1) == 0) {
                    continue;
                }
                int s = i * 68 + 24;
                if (s + 3 < vals.length) {
                    if (FRUSTUM.testSphere(vals[s], vals[s + 1], vals[s + 2], Math.max(0.5f, vals[s + 3]))) {
                        return false; // At least one draw is visible in frustum
                    }
                } else {
                    return false;
                }
            }
            return true; // All draws in silhouette group are invisible/off-frustum -> skip FBO pass
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int adjustOutlineDim(int dim) {
        if (OptimizerConfig.outlineOptEnabled && OptimizerConfig.outlineHalfRes && dim > 2) {
            return Math.max(1, dim >> 1);
        }
        return dim;
    }

    @Patch(className = "viewpoint.render.ModelPass", methodName = "silhouettes", strictMatch = false)
    public static class SilhouettesFrustumPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) Object frame,
            @Argument(1) Object draws,
            @Argument(2) int start,
            @Argument(3) int end
        ) {
            return shouldSkipSilhouettes(frame, draws, start, end);
        }
    }

    @Patch(className = "viewpoint.render.TargetOutline", methodName = "ensure", strictMatch = true)
    public static class TargetOutlineHalfResPatch {
        @OnEnter
        public static void enter(
            @Argument(value = 0, readOnly = false) int width,
            @Argument(value = 1, readOnly = false) int height
        ) {
            width = adjustOutlineDim(width);
            height = adjustOutlineDim(height);
        }
    }
}
