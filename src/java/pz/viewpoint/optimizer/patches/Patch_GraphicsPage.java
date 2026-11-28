package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.packs.ModelPackController;

public class Patch_GraphicsPage {

    /**
     * Injects quick 3D Model Pack & Low-Preset toggles directly into Viewpoint's Graphics -> Preset panel.
     */
    @Patch(className = "viewpoint.platform.GraphicsPage", methodName = "panel", strictMatch = true)
    public static class PanelPatch {
        @OnExit
        public static void exit() {
            ModelPackController.drawGraphicsPresetQuickBox();
        }
    }
}
