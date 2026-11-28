package pz.viewpoint.optimizer.patches;

import java.io.File;
import java.lang.reflect.Constructor;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import pz.viewpoint.optimizer.DdsHelper;

public class Patch_ArtReader {

    public static Constructor<?> ART_CONSTRUCTOR;

    static {
        try {
            Class<?> artClass = Class.forName("viewpoint.packs.ArtReader$Art");
            ART_CONSTRUCTOR = artClass.getDeclaredConstructor(int.class, int.class, int.class, int.class, byte[][].class);
            ART_CONSTRUCTOR.setAccessible(true);
        } catch (Exception e) {
            System.err.println("[PZViewpointOptimizer] Failed to reflect ArtReader$Art constructor: " + e);
        }
    }

    public static Object createArt(DdsHelper.DdsData data) {
        if (ART_CONSTRUCTOR == null) return null;
        try {
            return ART_CONSTRUCTOR.newInstance(
                data.width(),
                data.height(),
                data.paddedWidth(),
                data.paddedHeight(),
                data.levels()
            );
        } catch (Exception e) {
            System.err.println("[PZViewpointOptimizer] Error instantiating ArtReader$Art: " + e);
            return null;
        }
    }

    @Patch(className = "viewpoint.packs.ArtReader", methodName = "read")
    public static class Read {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) File file) {
            return DdsHelper.isDds(file);
        }

        @Advice.OnMethodExit
        public static void exit(
            @Advice.Argument(0) File file,
            @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object returnValue
        ) {
            if (DdsHelper.isDds(file)) {
                try {
                    DdsHelper.DdsData data = DdsHelper.read(file);
                    Object art = createArt(data);
                    if (art != null) {
                        returnValue = art;
                    }
                } catch (Exception e) {
                    System.err.println("[PZViewpointOptimizer] DDS read error for " + file + ": " + e.getMessage());
                }
            }
        }
    }

    @Patch(className = "viewpoint.packs.ArtReader", methodName = "size")
    public static class Size {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) File file) {
            return DdsHelper.isDds(file);
        }

        @Advice.OnMethodExit
        public static void exit(
            @Advice.Argument(0) File file,
            @Advice.Return(readOnly = false) int[] returnValue
        ) {
            if (DdsHelper.isDds(file)) {
                try {
                    returnValue = DdsHelper.readSize(file);
                } catch (Exception e) {
                    System.err.println("[PZViewpointOptimizer] DDS size error for " + file + ": " + e.getMessage());
                }
            }
        }
    }
}
