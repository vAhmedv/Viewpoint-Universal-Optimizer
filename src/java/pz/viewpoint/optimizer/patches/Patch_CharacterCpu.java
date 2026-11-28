package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.Patch.Argument;
import me.zed_0xff.zombie_buddy.Patch.OnEnter;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import pz.viewpoint.optimizer.cpu.CharacterCpuOptimizer;

public class Patch_CharacterCpu {

    @Patch(className = "viewpoint.models.CharacterRate", methodName = "begin", strictMatch = true)
    public static class BeginPatch {
        @OnEnter
        public static void enter(@Argument(0) long simNanos) {
            CharacterCpuOptimizer.onCharacterFrameBegin(simNanos);
        }
    }

    @Patch(className = "viewpoint.models.CharacterRate", methodName = "pose", strictMatch = true)
    public static class PosePatch {
        @Advice.OnMethodExit
        public static void exit(
            @Advice.Argument(0) Object chr,
            @Advice.Argument(2) float dist,
            @Advice.Argument(3) boolean isSelf,
            @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object returnValue
        ) {
            returnValue = CharacterCpuOptimizer.filterPose(chr, dist, isSelf, returnValue);
        }
    }
}
