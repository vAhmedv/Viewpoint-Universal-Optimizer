package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.OptimizerConfig;
import zombie.iso.IsoObject;
import zombie.iso.sprite.IsoSprite;

public class Patch_PackGather {

    @Patch(className = "viewpoint.world.PackGather", methodName = "object")
    public static class ObjectPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @Argument(0) IsoObject obj,
            @Argument(1) IsoSprite sprite,
            @Argument(2) float x,
            @Argument(3) float y,
            @Argument(4) float z,
            @Argument(5) int square
        ) {
            // 1. If voxel models are disabled globally via menu or hotkey:
            if (!OptimizerConfig.voxelModelsEnabled) {
                return true; // Skip original -> returns false -> falls back to 2D sprite
            }

            // 2. Room Occlusion Culling (OPT-4); distance LOD0/1/2 stays 3D via pack_cull.comp:
            if (OptimizerConfig.shouldCull(obj)) {
                return true; // Skip original -> returns false -> falls back to 2D sprite
            }

            return false; // Run original 3D gathering
        }

        @OnExit
        public static void exit(@Return(readOnly = false) boolean returnValue) {
            // If skipped on enter, returnValue remains false, smoothly falling back to 2D
        }
    }

    @Patch(className = "viewpoint.world.PackGather", methodName = "part")
    public static class PartPatch {
        @OnEnter(skipOn = true)
        public static boolean enter() {
            if (!OptimizerConfig.voxelModelsEnabled) {
                return true; // Skip
            }
            return false;
        }

        @OnExit
        public static void exit(@Return(readOnly = false) boolean returnValue) {
        }
    }
}
