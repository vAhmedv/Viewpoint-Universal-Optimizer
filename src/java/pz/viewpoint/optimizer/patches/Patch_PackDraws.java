package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.gpu.GpuCullDispatcher;
import viewpoint.platform.GlProgram;

public class Patch_PackDraws {

    // Must be public static so inlined @Advice bytecode never throws IllegalAccessError
    public static volatile boolean CURRENT_PASS_IS_SHADOW = false;
    public static volatile boolean CURRENT_PASS_IS_OUTLINE = false;

    @Patch(className = "viewpoint.render.PackDraws", methodName = "draw", strictMatch = true)
    public static class DrawPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) Object sceneData,
            @Argument(1) GlProgram program,
            @Argument(2) byte flags,
            @Argument(3) int level,
            @Argument(4) boolean planned
        ) {
            if (!OptimizerConfig.voxelModelsEnabled) {
                return true;
            }
            CURRENT_PASS_IS_SHADOW = GpuCullDispatcher.isShadowProgram(program);
            CURRENT_PASS_IS_OUTLINE = false;
            return false;
        }

        @OnExit
        public static void exit() {
            CURRENT_PASS_IS_SHADOW = false;
            CURRENT_PASS_IS_OUTLINE = false;
        }
    }

    @Patch(className = "viewpoint.render.PackDraws", methodName = "drawTarget", strictMatch = true)
    public static class DrawTargetPatch {
        @OnEnter
        public static void enter(
            @Argument(0) Object sceneData,
            @Argument(1) GlProgram program,
            @Argument(2) int meshIdx,
            @Argument(3) long mask
        ) {
            CURRENT_PASS_IS_OUTLINE = true;
            CURRENT_PASS_IS_SHADOW = false;
        }

        @OnExit
        public static void exit() {
            CURRENT_PASS_IS_OUTLINE = false;
        }
    }

    @Patch(className = "viewpoint.render.PackDraws", methodName = "multiDraw", strictMatch = true)
    public static class MultiDrawPatch {
        @OnEnter
        public static void enter(
            @Argument(0) GlProgram program,
            @Argument(1) int runsBuf,
            @Argument(2) long runsOffset,
            @Argument(3) long cmdsOffset
        ) {
            GpuCullDispatcher.onMultiDraw(
                program,
                runsBuf,
                runsOffset,
                cmdsOffset,
                CURRENT_PASS_IS_SHADOW,
                CURRENT_PASS_IS_OUTLINE
            );
        }
    }
}
