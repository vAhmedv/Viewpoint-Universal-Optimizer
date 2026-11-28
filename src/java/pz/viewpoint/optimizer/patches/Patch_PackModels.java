package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.UniversalHooks;
import viewpoint.render.PackData;
import viewpoint.render.PackModel;

public class Patch_PackModels {

    @Patch(className = "viewpoint.render.PackModels", methodName = "upload", strictMatch = true)
    public static class UploadPatch {
        @OnEnter
        public static void enter(@Argument(0) long now) {
            UniversalHooks.beginUploadFrame(now);
        }

        @OnExit
        public static void exit(@Argument(0) long now) {
            UniversalHooks.endUploadFrame(now);
        }
    }

    @Patch(className = "viewpoint.render.PackModels", methodName = "ceiling", strictMatch = true)
    public static class Ceiling {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) long defaultCap) {
            return true;
        }

        @OnExit
        public static void exit(@Argument(0) long defaultCap, @Return(readOnly = false) long returnValue) {
            returnValue = OptimizerConfig.getDynamicPoolCapBytes();
        }
    }

    @Patch(className = "viewpoint.render.PackModels", methodName = "atCeiling", strictMatch = true)
    public static class AtCeiling {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) long now
        ) {
            return false;
        }
    }
}
