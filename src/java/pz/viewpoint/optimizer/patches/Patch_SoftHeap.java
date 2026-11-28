package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.UniversalHooks;

public class Patch_SoftHeap {

    @Patch(className = "viewpoint.platform.SoftHeap", methodName = "start", strictMatch = true)
    public static class SoftHeapStartPatch {
        @OnExit
        public static void exit() {
            OptimizerConfig.applyMemoryGuard();
        }
    }

    @Patch(className = "zombie.gameStates.MainScreenState", methodName = "enter", strictMatch = true)
    public static class MainScreenEnterPatch {
        @OnEnter
        public static void enter() {
            UniversalHooks.onMainScreenEnter();
        }
    }
}
