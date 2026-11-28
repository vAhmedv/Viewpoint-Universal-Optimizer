package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.gpu.FloorCompressionBridge;

/**
 * Patches Viewpoint's FloorSlices & FloorBaker to allocate compressed BC7/BC3 3D array storage
 * and run zero-readback GPU Compute compression directly into the floor array layers.
 */
public class Patch_FloorCompression {

    @Patch(className = "viewpoint.render.FloorSlices", methodName = "make", strictMatch = false)
    public static class MakeArrayPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@This Object self) {
            return FloorCompressionBridge.tryEnterMake(self);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) int returnValue) {
            returnValue = FloorCompressionBridge.exitMake(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.FloorSlices", methodName = "sliceBytes", strictMatch = false)
    public static class SliceBytesPatch {
        @OnExit
        public static void exit(@This Object self, @Return(readOnly = false) long returnValue) {
            returnValue = FloorCompressionBridge.adjustSliceBytes(self, returnValue);
        }
    }

    @Patch(className = "viewpoint.render.FloorBaker", methodName = "copy", strictMatch = false)
    public static class BakerCopyPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) int srcTex2D,
            @Argument(1) int dstArrayTex,
            @Argument(2) Object floorSlices,
            @Argument(3) int sliceIdx
        ) {
            return FloorCompressionBridge.copyCompressed(srcTex2D, dstArrayTex, floorSlices, sliceIdx);
        }
    }
}
