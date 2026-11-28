package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.UniversalHooks;

public class Patch_PackData {

    /**
     * Reports accurate universal transfer byte costs and adaptive hitch-shielded GL upload
     * micro-budgets back to PackModels.upload()'s pacing loop.
     */
    @Patch(className = "viewpoint.render.PackData", methodName = "bytes", strictMatch = true)
    public static class BytesPatch {
        @OnExit
        public static void exit(@This Object self, @Return(readOnly = false) long returnValue) {
            returnValue = UniversalHooks.accountUploadBytes(self, returnValue);
        }
    }
}
