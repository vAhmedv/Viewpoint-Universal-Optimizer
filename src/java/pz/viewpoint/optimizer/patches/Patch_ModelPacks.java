package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.UniversalHooks;
import pz.viewpoint.optimizer.packs.ModelPackController;

public class Patch_ModelPacks {

    /**
     * Guards ModelPacks.ring(): preserves 3D packs under Low preset when enabled.
     */
    @Patch(className = "viewpoint.packs.ModelPacks", methodName = "ring", strictMatch = true)
    public static class RingPatch {
        @OnExit
        public static void exit(@Return(readOnly = false) int returnValue) {
            returnValue = UniversalHooks.guardPackRing(returnValue);
        }
    }

    /**
     * Skips binding disabled individual 3D model packs inside ModelPacks.rebind().
     */
    @Patch(className = "viewpoint.packs.ModelPacks", methodName = "put", strictMatch = true)
    public static class PutPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) Object packObj) {
            return ModelPackController.shouldSkipPackInRebind(packObj);
        }
    }

    /**
     * Retires GPU models owned by mods whose packs were all toggled off.
     */
    @Patch(className = "viewpoint.packs.ModelPacks", methodName = "rebind", strictMatch = true)
    public static class RebindPatch {
        @OnExit
        public static void exit() {
            ModelPackController.onAfterRebind();
        }
    }
}
