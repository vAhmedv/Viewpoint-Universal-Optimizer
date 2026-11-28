package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.UniversalHooks;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;
import viewpoint.render.PackData;
import viewpoint.render.PackModel;

public class Patch_PackArena {

    @Patch(className = "viewpoint.render.PackArena", methodName = "put", strictMatch = true)
    public static class PutPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) long budget
        ) {
            return UniversalGpuUploader.isUniversalData(data);
        }

        @OnExit
        public static void exit(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) long budget,
            @Return(readOnly = false) boolean returnValue
        ) {
            if (UniversalGpuUploader.isUniversalData(data)) {
                returnValue = UniversalHooks.putArena(model, data, budget);
            } else if (returnValue) {
                UniversalGpuUploader.onVanillaArenaPut(model);
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArena", methodName = "place", strictMatch = true)
    public static class PlaceNullGuardPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) int pageIdx,
            @Argument(3) int verts,
            @Argument(4) int indices
        ) {
            return UniversalGpuUploader.isArenaPageNull(pageIdx);
        }

        @OnExit
        public static void exit(
            @Argument(0) PackModel model,
            @Argument(1) PackData data,
            @Argument(2) int pageIdx,
            @Argument(3) int verts,
            @Argument(4) int indices,
            @Return(readOnly = false) boolean returnValue
        ) {
            if (UniversalGpuUploader.isArenaPageNull(pageIdx)) {
                returnValue = false;
            }
        }
    }

    @Patch(className = "viewpoint.render.PackArena", methodName = "free", strictMatch = true)
    public static class FreePatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) PackModel model) {
            return UniversalHooks.freeArena(model);
        }
    }

    @Patch(className = "viewpoint.render.PackArena", methodName = "bytes", strictMatch = true)
    public static class BytesPatch {
        @OnEnter(skipOn = true)
        public static boolean enter() {
            return true;
        }

        @OnExit
        public static void exit(@Return(readOnly = false) long returnValue) {
            returnValue = UniversalGpuUploader.computeRealArenaBytes();
        }
    }

    @Patch(className = "viewpoint.render.PackArena", methodName = "pages", strictMatch = true)
    public static class PagesPatch {
        @OnEnter(skipOn = true)
        public static boolean enter() {
            return true;
        }

        @OnExit
        public static void exit(@Return(readOnly = false) int returnValue) {
            returnValue = UniversalGpuUploader.countActiveArenaPages();
        }
    }
}
