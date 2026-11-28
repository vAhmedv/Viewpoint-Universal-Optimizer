package pz.viewpoint.optimizer.patches;

import me.zed_0xff.zombie_buddy.Exposer.LuaClass;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.UniversalHooks;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;

@LuaClass(name = "PZViewpointOptimizer")
public final class OptimizerLuaBridge {

    public static boolean isVoxelModelsEnabled() { return OptimizerConfig.voxelModelsEnabled; }
    public static void setVoxelModelsEnabled(boolean val) { OptimizerConfig.voxelModelsEnabled = val; }

    public static boolean toggleVoxelModels() {
        OptimizerConfig.voxelModelsEnabled = !OptimizerConfig.voxelModelsEnabled;
        return OptimizerConfig.voxelModelsEnabled;
    }

    public static boolean isGpuComputeEnabled() { return OptimizerConfig.gpuComputeEnabled; }
    public static void setGpuComputeEnabled(boolean val) { OptimizerConfig.gpuComputeEnabled = val; }

    public static boolean isDynamicFpsGovernorEnabled() { return OptimizerConfig.dynamicFpsGovernorEnabled; }
    public static void setDynamicFpsGovernorEnabled(boolean val) {
        OptimizerConfig.dynamicFpsGovernorEnabled = val;
        if (!val) BottleneckGovernor.resetToProfileBaseline();
    }

    public static boolean isRamWatchdogEnabled() { return OptimizerConfig.ramWatchdogEnabled; }
    public static void setRamWatchdogEnabled(boolean val) { OptimizerConfig.ramWatchdogEnabled = val; }

    public static void tickDynamicGovernor(float fps) {
        BottleneckGovernor.onFpsSample(fps);
    }

    public static float getLod0Distance() { return OptimizerConfig.lod0Distance; }
    public static void setLod0Distance(float val) {
        OptimizerConfig.lod0Distance = OptimizerConfig.targetLod0Distance = OptimizerConfig.baseLod0Distance = val;
    }

    public static float getLod1Distance() { return OptimizerConfig.lod1Distance; }
    public static void setLod1Distance(float val) {
        OptimizerConfig.lod1Distance = OptimizerConfig.targetLod1Distance = OptimizerConfig.baseLod1Distance = OptimizerConfig.lodDistance = val;
    }

    public static float getLodDistance() { return OptimizerConfig.lod1Distance; }
    public static void setLodDistance(float val) { setLod1Distance(val); }

    public static int getMinPackRing() { return OptimizerConfig.minPackRing; }
    public static void setMinPackRing(int val) {
        int clamped = Math.max(2, val);
        OptimizerConfig.minPackRing = OptimizerConfig.baseMinPackRing = clamped;
    }

    public static boolean isRoomOcclusionEnabled() { return OptimizerConfig.roomOcclusionEnabled; }
    public static void setRoomOcclusionEnabled(boolean val) { OptimizerConfig.roomOcclusionEnabled = val; }

    public static boolean isShadowCullingEnabled() { return OptimizerConfig.shadowCullingEnabled; }
    public static void setShadowCullingEnabled(boolean val) { OptimizerConfig.shadowCullingEnabled = val; }

    public static int getProfileMode() { return OptimizerConfig.selectedProfileMode; }
    public static void setProfileMode(int mode) { OptimizerConfig.setProfileMode(mode); }

    public static int getHardwareProfile() { return OptimizerConfig.selectedProfileMode; }
    public static void setHardwareProfile(int profile) { OptimizerConfig.setProfileMode(profile); }

    public static String getHardwareProfileName() { return OptimizerConfig.getEffectiveProfileName(); }

    public static void initEarlyRuntime() { UniversalHooks.ensureInitialized(); }
    public static void triggerStartupGc() { UniversalHooks.triggerStartupGcOnce(); }
    public static void triggerWorldLoadGc() { UniversalHooks.triggerWorldLoadGcOnce(); }
    public static void onWorldEntered() { UniversalHooks.onWorldEntered(); }

    private OptimizerLuaBridge() {}
}
