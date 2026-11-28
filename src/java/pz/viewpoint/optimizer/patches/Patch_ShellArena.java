package pz.viewpoint.optimizer.patches;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.gpu.ShellQuantizer;

/**
 * Compresses ShellArena far-world building vertices from 40 bytes -> 28 bytes (-30% Shell VRAM)
 * across ShellArena.pack, ShellArena.upload, ShellArena.pageBytes, ShellArena.pointAttributes,
 * and FarGpu$Shell.bytes.
 */
public class Patch_ShellArena {

    @Patch(className = "viewpoint.render.ShellArena", methodName = "pack", strictMatch = false)
    public static class PackPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) FloatBuffer src) {
            return ShellQuantizer.tryEnterPack(src);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) ByteBuffer returnValue) {
            returnValue = ShellQuantizer.exitPack(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.ShellArena", methodName = "upload", strictMatch = false)
    public static class UploadPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) ByteBuffer packed, @Argument(1) int vertexCount) {
            return ShellQuantizer.tryEnterUpload(packed, vertexCount);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) int returnValue) {
            returnValue = ShellQuantizer.exitUpload(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.ShellArena", methodName = "pageBytes", strictMatch = false)
    public static class PageBytesPatch {
        @OnEnter(skipOn = true)
        public static boolean enter() {
            return ShellQuantizer.isActive();
        }

        @OnExit
        public static void exit(@Return(readOnly = false) long returnValue) {
            if (ShellQuantizer.isActive()) {
                returnValue = ShellQuantizer.quantizedPageBytes();
            }
        }
    }

    @Patch(className = "viewpoint.render.ShellArena", methodName = "pointAttributes", strictMatch = false)
    public static class PointAttributesPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) int vao, @Argument(1) int vbo) {
            return ShellQuantizer.tryPointQuantizedAttributes(vao, vbo);
        }
    }

    @Patch(className = "viewpoint.render.FarGpu$Shell", methodName = "bytes", strictMatch = false)
    public static class ShellBytesPatch {
        @OnExit
        public static void exit(@Return(readOnly = false) long returnValue) {
            if (ShellQuantizer.isActive()) {
                returnValue = (returnValue / ShellQuantizer.VANILLA_STRIDE) * ShellQuantizer.QUANTIZED_STRIDE;
            }
        }
    }
}
