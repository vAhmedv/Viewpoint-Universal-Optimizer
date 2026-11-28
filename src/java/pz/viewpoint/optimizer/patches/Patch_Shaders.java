package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.UniversalHooks;

public class Patch_Shaders {

    @Patch(className = "viewpoint.platform.Shaders", methodName = "read")
    public static class ReadPatch {
        @OnExit
        public static void exit(
            @Argument(0) String name,
            @Return(readOnly = false) String returnValue
        ) {
            returnValue = UniversalHooks.patchShaderSource(name, returnValue);
        }
    }
}
