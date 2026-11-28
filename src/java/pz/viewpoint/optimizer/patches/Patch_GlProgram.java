package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.This;
import org.joml.Matrix4f;
import pz.viewpoint.optimizer.gpu.GpuCullDispatcher;

public class Patch_GlProgram {

    @Patch(className = "viewpoint.platform.GlProgram", methodName = "set", strictMatch = true)
    public static class SetMatrix4f {
        @OnEnter
        public static void enter(
            @This Object self,
            @Argument(0) String name,
            @Argument(1) Matrix4f mat
        ) {
            GpuCullDispatcher.onUniformMatrix(self, name, mat);
        }
    }

    @Patch(className = "viewpoint.platform.GlProgram", methodName = "set", strictMatch = true)
    public static class SetVec3 {
        @OnEnter
        public static void enter(
            @This Object self,
            @Argument(0) String name,
            @Argument(1) float x,
            @Argument(2) float y,
            @Argument(3) float z
        ) {
            GpuCullDispatcher.onUniformVec3(self, name, x, y, z);
        }
    }
}
