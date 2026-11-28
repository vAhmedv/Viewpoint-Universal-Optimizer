package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.gpu.DrsController;
import pz.viewpoint.optimizer.gpu.DrsTargetPool;
import viewpoint.platform.Graphics;
import viewpoint.render.FrameContext;

/**
 * Coordinates Zero-Stutter Dynamic Resolution Scaling (DRS) across TargetFit, Targets,
 * IndirectPass, and FrameGenPass without rebuilding OpenGL/Vulkan pipelines on tier changes.
 */
public class Patch_Drs {

    @Patch(className = "viewpoint.render.TargetFit", methodName = "fit", strictMatch = false)
    public static class TargetFitPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) FrameContext frame,
            @Argument(1) Object targets,
            @Argument(2) Object frameEnd,
            @Argument(3) Object temporal
        ) {
            return DrsTargetPool.fitWithDrs(frame, targets, frameEnd, temporal);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) boolean returnValue) {
            returnValue = DrsTargetPool.consumeFitResult(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.Targets", methodName = "ensure", strictMatch = false)
    public static class TargetsEnsurePatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @This Object self,
            @Argument(0) int width,
            @Argument(1) int height,
            @Argument(2) int historyWidth,
            @Argument(3) int historyHeight,
            @Argument(4) int cloudShare
        ) {
            return DrsTargetPool.enterTargetsEnsure(self, width, height, historyWidth, historyHeight, cloudShare);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) boolean returnValue) {
            returnValue = DrsTargetPool.exitTargetsEnsure(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.Targets", methodName = "delete", strictMatch = false)
    public static class TargetsDeletePatch {
        @OnEnter
        public static void enter() {
            DrsTargetPool.onTargetsDelete();
        }
    }

    @Patch(className = "viewpoint.render.IndirectPass", methodName = "fit", strictMatch = false)
    public static class IndirectFitPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @This Object self,
            @Argument(0) int width,
            @Argument(1) int height
        ) {
            return DrsTargetPool.enterIndirectFit(self, width, height);
        }
    }

    @Patch(className = "viewpoint.render.IndirectPass", methodName = "release", strictMatch = false)
    public static class IndirectReleasePatch {
        @OnEnter
        public static void enter(@This Object self) {
            DrsTargetPool.onIndirectRelease(self);
        }
    }

    @Patch(className = "viewpoint.render.FrameGenPass", methodName = "capture", strictMatch = false)
    public static class FrameGenCapturePatch {
        @OnEnter
        public static void enter() {
            DrsController.setFrameGenActive(Graphics.FRAME_GENERATION.get());
        }
    }
}
