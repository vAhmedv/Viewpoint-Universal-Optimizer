package pz.viewpoint.optimizer.patches;

import java.nio.ByteBuffer;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import me.zed_0xff.zombie_buddy.Patch.OnExit;
import me.zed_0xff.zombie_buddy.Patch.Return;
import pz.viewpoint.optimizer.gpu.ShellQuantizer;
import viewpoint.render.FarGpu;
import zombie.core.textures.TextureID;

/**
 * Keeps Viewpoint's far-world shell disk cache (KeptShell + ShellCache) compatible with
 * 28-byte quantized ShellArena vertex buffers, isolating 28B disk fingerprints cleanly from
 * vanilla 40B caches and preventing ArrayIndexOutOfBoundsException during cell scanning/moves.
 */
public class Patch_KeptShell {

    @Patch(className = "viewpoint.far.ShellCache", methodName = "key", strictMatch = false)
    public static class CacheKeyPatch {
        @OnExit
        public static void exit(@Return(readOnly = false) long returnValue) {
            if (returnValue != 0L && ShellQuantizer.isActive()) {
                returnValue = ShellQuantizer.mixQuantizedCacheKey(returnValue);
            }
        }
    }

    @Patch(className = "viewpoint.render.KeptShell", methodName = "cells", strictMatch = false)
    public static class CellsPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(@Argument(0) FarGpu.Shell shell) {
            return ShellQuantizer.tryEnterKeptShellCells(shell);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) int[] returnValue) {
            returnValue = ShellQuantizer.exitKeptShellCells(returnValue);
        }
    }

    @Patch(className = "viewpoint.render.KeptShell", methodName = "bytes", strictMatch = false)
    public static class BytesPatch {
        @OnExit
        public static void exit(@Argument(0) FarGpu.Shell shell, @Return(readOnly = false) int returnValue) {
            returnValue = ShellQuantizer.adjustKeptShellBytes(shell, returnValue);
        }
    }

    @Patch(className = "viewpoint.render.KeptShell", methodName = "read", strictMatch = false)
    public static class ReadPatch {
        @OnEnter(skipOn = true)
        public static boolean enter(
                @Argument(0) ByteBuffer src,
                @Argument(1) IntFunction<TextureID> pageFn,
                @Argument(2) IntUnaryOperator cellFn) {
            return ShellQuantizer.tryEnterKeptShellRead(src, pageFn, cellFn);
        }

        @OnExit
        public static void exit(@Return(readOnly = false) FarGpu.Shell returnValue) {
            returnValue = ShellQuantizer.exitKeptShellRead(returnValue);
        }
    }
}
