package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.hw.MainFramePacer;

/**
 * ZombieBuddy hooks for Main-Thread intra-frame spike pacing across Viewpoint's
 * ChunkCache, ChunkBuilds, and FarWorld ticks.
 */
public final class Patch_MainPacing {

    @Patch(className = "viewpoint.world.ChunkCache", methodName = "update", strictMatch = false)
    public static class ChunkCacheUpdatePatch {
        @OnEnter
        public static void enter() {
            MainFramePacer.markTickWorkStart();
        }
    }

    @Patch(className = "viewpoint.world.ChunkCache", methodName = "keep", strictMatch = false)
    public static class ChunkCacheKeepPatch {
        @OnEnter
        public static void enter() {
            MainFramePacer.markTickWorkStart();
        }
    }

    @Patch(className = "viewpoint.world.ChunkBuilds", methodName = "buildBudget", strictMatch = true)
    public static class BuildBudgetPatch {
        @OnExit
        public static void exit(
            @Argument(0) int waiting,
            @Argument(1) boolean behind,
            @Return(readOnly = false) long budgetNs
        ) {
            budgetNs = MainFramePacer.clampChunkBuildBudgetNs(budgetNs, waiting, behind);
        }
    }

    @Patch(className = "viewpoint.world.ChunkBuilds", methodName = "installCooked", strictMatch = true)
    public static class InstallCookedPatch {
        @OnEnter
        public static void enter() {
            MainFramePacer.beforeInstallCooked();
        }

        @OnExit(onThrowable = Throwable.class)
        public static void exit() {
            MainFramePacer.afterInstallCooked();
        }
    }

    @Patch(className = "viewpoint.far.FarWorld", methodName = "update", strictMatch = true)
    public static class FarWorldUpdatePatch {
        @OnEnter
        public static void enter() {
            MainFramePacer.beforeFarWorldUpdate();
        }

        @OnExit(onThrowable = Throwable.class)
        public static void exit() {
            MainFramePacer.afterFarWorldUpdate();
        }
    }

    private Patch_MainPacing() {}
}
