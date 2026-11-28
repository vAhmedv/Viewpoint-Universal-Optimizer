package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.gpu.OutlineOptimizer;

/**
 * Suppresses far and micro-prop silhouette outline FBO clears/blurs before ModelPass.outlines()
 * groups draws and cleanly restores original alpha flags immediately afterwards.
 */
public final class Patch_OutlineCulling {

    @Patch(className = "viewpoint.render.ModelPass", methodName = "outlines", strictMatch = true)
    public static class OutlinesFilterPatch {
        @OnEnter
        public static void enter(@This Object modelPassObj, @Argument(0) Object frameObj) {
            OutlineOptimizer.beforeOutlines(modelPassObj, frameObj);
        }

        @OnExit(onThrowable = Throwable.class)
        public static void exit(@This Object modelPassObj) {
            OutlineOptimizer.afterOutlines(modelPassObj);
        }
    }

    private Patch_OutlineCulling() {}
}
