package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.UniversalHooks;

public class Patch_IsoChunkTextures {

    /**
     * Releases idle vanilla isometric chunk FBOs after hardware-tiered idle delay (5-15s) or
     * immediately on VRAM emergency.
     */
    @Patch(className = "viewpoint.game.IsoChunkTextures", methodName = "update", strictMatch = true)
    public static class UpdatePatch {
        @OnExit
        public static void exit(@Argument(0) boolean in3D, @Return(readOnly = false) int returnValue) {
            returnValue = UniversalHooks.onIsoChunkTexturesUpdate(in3D, returnValue);
        }
    }
}
