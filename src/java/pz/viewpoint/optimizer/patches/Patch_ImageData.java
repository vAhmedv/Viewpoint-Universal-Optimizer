package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.gpu.AtlasTextureCompressor;

public class Patch_ImageData {

    @Patch(className = "zombie.core.textures.ImageData", methodName = "initMipMaps", strictMatch = true)
    public static class InitMipMapsPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@This Object self) {
            return AtlasTextureCompressor.shouldSkipCpuMipMaps(self);
        }
    }
}
