package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.This;
import pz.viewpoint.optimizer.gpu.AtlasTextureCompressor;

/**
 * Intercepts large 2D sprite/tileset TextureID uploads (>= 512x512 RGBA8) to compress them
 * directly on the GPU as BC7 Mode-6 / BC3 DXT5, while leaving FBOs, fonts, masks, and UI untouched.
 */
public class Patch_TextureID {

    @Patch(className = "zombie.core.textures.TextureID", methodName = "generateHwId", strictMatch = false)
    public static class GenerateHwIdPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
            @This Object self,
            @Argument(0) boolean uploadData
        ) {
            return AtlasTextureCompressor.tryCompressTextureId(self, uploadData);
        }
    }

    @Patch(className = "zombie.core.textures.TextureID", methodName = "setData", strictMatch = false)
    public static class SetDataGuardPatch {
        @OnEnter
        public static void enter(@This Object self) {
            AtlasTextureCompressor.onSetData(self);
        }
    }
}
