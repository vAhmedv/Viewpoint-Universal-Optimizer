package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.gpu.AmdGpuGuard;

public class Patch_AmdPoseSync {

    @Patch(className = "viewpoint.render.BakedPoseGpu", methodName = "blendFar", strictMatch = true)
    public static class BlendFarSyncPatch {
        @OnExit
        public static void exit() {
            AmdGpuGuard.onAfterBakedBlendFar();
        }
    }
}
