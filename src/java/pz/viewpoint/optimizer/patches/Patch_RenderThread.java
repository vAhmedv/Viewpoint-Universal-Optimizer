package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import pz.viewpoint.optimizer.gpu.GlBackend;

public class Patch_RenderThread {

    /**
     * Probes OpenGL capabilities as soon as RenderThread initializes its GL context
     * so Patch_ImageData can safely skip CPU mipmap allocation on early pack textures.
     */
    @Patch(className = "zombie.core.opengl.RenderThread", methodName = "init", strictMatch = true)
    public static class InitPatch {
        @OnExit
        public static void exit() {
            GlBackend.probeOnGlThread();
        }
    }
}
