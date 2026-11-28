package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.FrameTimeTelemetry;

public class Patch_Profile {

    @Patch(className = "viewpoint.platform.Profile", methodName = "endFrame", strictMatch = true)
    public static class EndFramePatch {
        @OnEnter
        public static void enter() {
            FrameTimeTelemetry.onRenderFrameBeginEnd();
        }

        @OnExit
        public static void exit() {
            FrameTimeTelemetry.onRenderFrameEnd();
        }
    }

    @Patch(className = "viewpoint.platform.Profile", methodName = "mainFrame", strictMatch = true)
    public static class MainFramePatch {
        @OnExit
        public static void exit(@Argument(0) long now) {
            FrameTimeTelemetry.onMainFrameEnd();
        }
    }
}
