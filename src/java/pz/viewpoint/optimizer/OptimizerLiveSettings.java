package pz.viewpoint.optimizer;

import java.util.concurrent.atomic.AtomicBoolean;
import pz.viewpoint.optimizer.cache.UniversalCacheManager;
import pz.viewpoint.optimizer.gpu.DrsController;
import pz.viewpoint.optimizer.hw.AdaptiveSoftHeap;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import pz.viewpoint.optimizer.packs.ModelPackController;
import viewpoint.platform.Graphics;
import viewpoint.platform.LiveSettings;
import viewpoint.platform.SettingsWindow;

/**
 * Registers all PZViewpointOptimizer v4.1 Universal controls natively inside Viewpoint's
 * Delete-key ImGui settings window under the "Optimizer" tab (persisted in viewpoint-live.properties).
 * Zero standalone keybinds and zero PZ MainOptions hooks.
 */
public final class OptimizerLiveSettings {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private static final String[] PROFILE_OPTIONS = {
        "Auto (4-Axis)",
        "Potato (<=8GB / iGPU)",
        "Low (<=12GB / 6GB)",
        "Balanced (16GB / 8GB)",
        "High (32GB / 12GB)",
        "Ultra (48GB+ / 16GB+)"
    };

    private static final String[] COMPRESS_OPTIONS = {
        "Auto (BC7 -> BC3)",
        "Fast BC3 (DXT5)",
        "Off (RGBA8)"
    };

    private static final String[] TEX_CAP_OPTIONS = {
        "Auto (by RAM & VRAM)",
        "512 px (Low VRAM)",
        "1024 px (Balanced / 16GB)",
        "2048 px (Full Detail)"
    };

    private static final String[] DRS_MIN_SCALE_OPTIONS = {
        "85% (Subtle)",
        "75% (Balanced)",
        "67% (Performance)"
    };
    private static final int[] DRS_MIN_SCALE_VALUES = { 85, 75, 67 };

    // Optimizer/3D Model Packs
    private static LiveSettings.Toggle sVoxelModels;
    private static LiveSettings.Toggle sKeepModelsLowPreset;

    // Optimizer/General
    private static LiveSettings.Toggle sUniversalCache;
    private static LiveSettings.Toggle sGpuCompute;
    private static LiveSettings.Toggle sRoomOcclusion;
    private static LiveSettings.Toggle sShadowCulling;
    private static LiveSettings.Toggle sSubPixelCulling;
    private static LiveSettings.Toggle sOutlineOpt;
    private static LiveSettings.Toggle sFarOutlineCulling;

    // Optimizer/Hardware & Governor
    private static LiveSettings.Choice sProfileMode;
    private static LiveSettings.Toggle sFpsGovernor;
    private static LiveSettings.Number sTargetFps;
    private static LiveSettings.Toggle sExtendedGovernor;
    private static LiveSettings.Toggle sGovVerifySteps;
    private static LiveSettings.Toggle sVramProtection;

    // Optimizer/Universal Cache
    private static LiveSettings.Choice sTexCompression;
    private static LiveSettings.Choice sTexSizeCap;
    private static LiveSettings.Toggle sRuntimeLod;
    private static LiveSettings.Toggle sLod2BoxProxies;
    private static LiveSettings.Number sDiskCacheQuota;
    private static LiveSettings.Toggle sClearDiskCache;

    // Optimizer/LOD & Distance
    private static LiveSettings.Number sMinPackRing;
    private static LiveSettings.Number sLod0Distance;
    private static LiveSettings.Number sLod1Distance;
    private static LiveSettings.Toggle sLockLodDistances;
    private static LiveSettings.Number sShadowMaxDistance;
    private static LiveSettings.Number sShadowMinPropSize;

    // Optimizer/Memory & Diagnostics
    private static LiveSettings.Toggle sAdaptiveSoftHeap;
    private static LiveSettings.Toggle sGpuMipmaps;
    private static LiveSettings.Toggle sRamWatchdog;
    private static LiveSettings.Toggle sCombatGcDeferral;
    private static LiveSettings.Toggle sAutoReleaseIsoFbo;
    private static LiveSettings.Toggle sDetailedTelemetry;

    // Optimizer/Character & CPU
    private static LiveSettings.Toggle sCharPoseThin;
    private static LiveSettings.Number sCharPoseDist;
    private static LiveSettings.Toggle sSpeedCharCull;
    private static LiveSettings.Toggle sCpuStreamGov;
    private static LiveSettings.Toggle sMainFramePacing;

    // Optimizer/Advanced > Compatibility & Extended
    private static LiveSettings.Toggle sAmdGuard;

    // Optimizer/VRAM Revolution
    private static LiveSettings.Toggle sAtlasCompression;
    private static LiveSettings.Toggle sAtlasDiskCache;
    private static LiveSettings.Toggle sFloorCompression;
    private static LiveSettings.Toggle sShellQuantization;

    // Optimizer/Dynamic Resolution
    private static LiveSettings.Toggle sDrsEnabled;
    private static LiveSettings.Choice sDrsMinScale;
    private static LiveSettings.Toggle sDrsFrameGenSafe;
    private static boolean lastDrsEnabled = true;

    // Last synced UI values so we detect actual user edits cleanly
    private static int lastProfileMode = -1;
    private static boolean lastVoxelModels = true;
    private static boolean lastKeepModelsLowPreset = true;
    private static int lastRing = -1;
    private static float lastLod0 = -1f;
    private static float lastLod1 = -1f;
    private static float lastShadowDist = -1f;
    private static float lastShadowSize = -1f;

    public static void ensureRegistered() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            // 0. Optimizer/3D Model Packs (also surfaced directly in Graphics -> Preset screen)
            sVoxelModels = LiveSettings.toggle("vpo.voxelModels", "All 3D Model Packs (Master)", "Optimizer/3D Model Packs", true);
            sVoxelModels.describe("Enable or disable ALL Viewpoint 3D model packs live (also mirrored beside Viewpoint's Preset card).");

            sKeepModelsLowPreset = LiveSettings.toggle("vpo.keepModelsLowPreset", "Keep 3D Models on Low Preset", "Optimizer/3D Model Packs", true);
            sKeepModelsLowPreset.describe("Keeps 3D model packs active even when Viewpoint's Preset is Low/Potato (which otherwise sets 3D distance to 0).");

            SettingsWindow.panel("Optimizer/3D Model Packs", ModelPackController::drawOptimizerPackPanel);

            // 1. Optimizer/Quick Profile & Governor
            sProfileMode = LiveSettings.choice("vpo.profileMode", "Hardware Profile", "Optimizer/Quick Profile & Governor", PROFILE_OPTIONS, 0);
            updateProfileDescription();

            sFpsGovernor = LiveSettings.toggle("vpo.fpsGovernor", "Bottleneck-Aware Auto-Tuner", "Optimizer/Quick Profile & Governor", true);
            sFpsGovernor.describe("Independently tunes GPU, RCPU draw-call, MAIN, and VRAM ladders to keep frame times smooth.");

            sTargetFps = LiveSettings.number("vpo.targetFps", "Target FPS", "Optimizer/Quick Profile & Governor", 30.0f, 144.0f, 5.0f, 60.0f);
            sTargetFps.describe("Target FPS used by both the 4-axis GPU scorer and dynamic governor (auto-capped by display Hz & FPS lock).");

            sGovVerifySteps = LiveSettings.toggle("vpo.govVerifySteps", "Verify Steps / Rollback (Do No Harm)", "Optimizer/Quick Profile & Governor", true);
            sGovVerifySteps.describe("Measures 2-3s after each governor/DRS step and auto-reverts + parks the ladder if no median or p90 frame gain occurred.");

            sDrsEnabled = LiveSettings.toggle("vpo.drsEnabled", "Zero-Stutter Dynamic Resolution (DRS)", "Optimizer/Quick Profile & Governor", true);
            sDrsEnabled.describe("Pre-warms tiered FBOs and scales viewport + upscaler smoothly (100% -> 85% -> 75% -> 67%) on GPU spikes with shared TAA history.");

            sVramProtection = LiveSettings.toggle("vpo.vramProtection", "VRAM Pressure Protection", "Optimizer/Quick Profile & Governor", true);
            sVramProtection.describe("Watches driver VRAM free memory & evictions and tightens caches/FBOs before stuttering occurs.");

            // 2. Optimizer/Advanced > Character & CPU
            sCharPoseThin = LiveSettings.toggle("vpo.charPoseThin", "Distant Zombie Pose Thinning", "Optimizer/Advanced > Character & CPU", true);
            sCharPoseThin.describe("Reuses Viewpoint ModelCapture.Pose.LAST at staggered intervals for distant non-combat, non-highlighted zombies.");

            sCharPoseDist = LiveSettings.number("vpo.charPoseDist", "Zombie Pose Thin Distance", "Optimizer/Advanced > Character & CPU", 16.0f, 48.0f, 2.0f, 26.0f);
            sCharPoseDist.describe("Minimum tile distance before background zombies use staggered pose updates.");

            sSpeedCharCull = LiveSettings.toggle("vpo.speedCharCull", "Speed-Adaptive Character Range", "Optimizer/Advanced > Character & CPU", true);
            sSpeedCharCull.describe("Smoothly tightens Viewpoint character ModelCull.range (floor 55 tiles) while driving fast or CPU-bound.");

            sCpuStreamGov = LiveSettings.toggle("vpo.cpuStreamGov", "CPU Streaming Governor (Chunks/Far)", "Optimizer/Advanced > Character & CPU", true);
            sCpuStreamGov.describe("Temporarily scales ChunkBuilds & FarWorld main-thread budgets on MAIN spikes and restores your settings cleanly.");

            sMainFramePacing = LiveSettings.toggle("vpo.mainFramePacing", "MAIN Thread Spike Pacer (1% Low)", "Optimizer/Advanced > Character & CPU", true);
            sMainFramePacing.describe("Time-slices ChunkBuilds, cooked worker installs, and FarWorld maintenance per frame so background streaming bursts never cause 100ms+ spikes.");

            // 3. Optimizer/Advanced > Memory & Peak RAM
            sAdaptiveSoftHeap = LiveSettings.toggle("vpo.adaptiveSoftHeap", "Adaptive Peak-RAM Cap (SoftHeap)", "Optimizer/Advanced > Memory & Peak RAM", true);
            sAdaptiveSoftHeap.describe("Dynamically caps ShenandoahGC SoftMaxHeapSize during boot & gameplay using live post-GC heap measurements.");

            sGpuMipmaps = LiveSettings.toggle("vpo.gpuMipmaps", "GPU Mipmaps (Skip CPU Mip RAM)", "Optimizer/Advanced > Memory & Peak RAM", true);
            sGpuMipmaps.describe("Generates premultiplied + max-alpha mipmaps via GLSL compute shader on GPU and skips CPU mipmap buffer allocation.");

            sRamWatchdog = LiveSettings.toggle("vpo.ramWatchdog", "Live-Delta RAM Watchdog", "Optimizer/Advanced > Memory & Peak RAM", true);
            sRamWatchdog.describe("Monitors Shenandoah live-delta heap & physical free RAM and triggers concurrent uncommit.");

            sCombatGcDeferral = LiveSettings.toggle("vpo.combatGcDeferral", "Combat/Driving GC Stutter Deferral", "Optimizer/Advanced > Memory & Peak RAM", true);
            sCombatGcDeferral.describe("Defers non-emergency watchdog GC up to 15s during high p99 combat/driving spikes.");

            sAutoReleaseIsoFbo = LiveSettings.toggle("vpo.autoReleaseIsoFbo", "Auto-Release Idle 2D FBOs (3D View)", "Optimizer/Advanced > Memory & Peak RAM", true);
            sAutoReleaseIsoFbo.describe("Frees unused 2D chunk FBOs (200-350 MiB VRAM) after hardware-tiered idle delay in 3D view.");

            sDetailedTelemetry = LiveSettings.toggle("vpo.detailedTelemetry", "Detailed Per-Pass Telemetry Log", "Optimizer/Advanced > Memory & Peak RAM", true);
            sDetailedTelemetry.describe("Logs per-pass GPU/RCPU ms, 1% low FPS, cache stats, and pool metrics every 1 second.");

            // 4. Optimizer/Advanced > VRAM & DRS Tuning
            int defDrsMin = DrsController.defaultMinScaleForGpuTier(OptimizerConfig.activeSnapshot.gpuTier);
            int defDrsIdx = (defDrsMin >= 85) ? 0 : (defDrsMin <= 67 ? 2 : 1);
            sAtlasCompression = LiveSettings.toggle("vpo.atlasCompression", "2D Atlas GPU Compression (BC7/BC3)", "Optimizer/Advanced > VRAM & DRS Tuning", true);
            sAtlasCompression.describe("GPU-compresses read-only >=512px 2D sprite/tileset atlases to BC7/BC3 at upload (~3-4x less VRAM, better L2 cache hit rate).");

            sAtlasDiskCache = LiveSettings.toggle("vpo.atlasDiskCache", "2D Atlas BC7/BC3 Disk Cache", "Optimizer/Advanced > VRAM & DRS Tuning", true);
            sAtlasDiskCache.describe("Caches compressed BC7/BC3 2D atlases asynchronously to Zomboid/ViewpointOptimizerCache/atlas_bc so warm launches upload straight to VRAM.");

            sFloorCompression = LiveSettings.toggle("vpo.floorCompression", "Floor Page GPU Compression (BC7/BC3)", "Optimizer/Advanced > VRAM & DRS Tuning", true);
            sFloorCompression.describe("Compresses baked 3D floor slice array pages in GLSL Compute after bake (~4x less floor VRAM, restart/re-bake to change).");

            sShellQuantization = LiveSettings.toggle("vpo.shellQuantization", "Shell Vertex Compression (40B -> 28B)", "Optimizer/Advanced > VRAM & DRS Tuning", true);
            sShellQuantization.describe("Quantizes distant building shell vertices from 40B to 28B using int16/half-float attributes (~30% less shell VRAM).");

            sDrsMinScale = LiveSettings.choice("vpo.drsMinScale", "DRS Min Scale Floor", "Optimizer/Advanced > VRAM & DRS Tuning", DRS_MIN_SCALE_OPTIONS, defDrsIdx);
            sDrsMinScale.describe("Lowest render scale tier DRS is allowed to drop to when protecting Target FPS.");

            sDrsFrameGenSafe = LiveSettings.toggle("vpo.drsFrameGenSafe", "Guard FrameGen / Vulkan Rebuilds", "Optimizer/Advanced > VRAM & DRS Tuning", true);
            sDrsFrameGenSafe.describe("When FrameGen or native Vulkan DLSS/XeSS/FSR3 is active, freezes DRS during FrameGen or rate-limits steps to avoid swapchain hitches.");

            // 5. Optimizer/Advanced > Universal Cache & Culling
            sUniversalCache = LiveSettings.toggle("vpo.universalCache", "Universal Local Cache & Compression", "Optimizer/Advanced > Universal Cache & Culling", true);
            sUniversalCache.describe("Compiles & caches ALL Viewpoint 3D packs locally into BC7/BC3 + 3-tier LOD for fast warm loads and 4x lower VRAM.");

            sGpuCompute = LiveSettings.toggle("vpo.gpuCompute", "GPU Compute Culling & 3-Tier LOD", "Optimizer/Advanced > Universal Cache & Culling", true);
            sGpuCompute.describe("Uses OpenGL 4.3 compute frustum culling and smooth 3-tier LOD across ALL 3D packs.");

            sRoomOcclusion = LiveSettings.toggle("vpo.roomOcclusion", "Room Occlusion (Window/Door Safe)", "Optimizer/Advanced > Universal Cache & Culling", true);
            sRoomOcclusion.describe("Skips gathering hidden deep interior 3D props while preserving perimeter rooms visible through windows/doors.");

            sShadowCulling = LiveSettings.toggle("vpo.shadowCulling", "Shadow Prop Culling & LOD", "Optimizer/Advanced > Universal Cache & Culling", true);
            sShadowCulling.describe("Culls tiny, off-frustum, or distant 3D props from shadow cascades.");

            sSubPixelCulling = LiveSettings.toggle("vpo.subPixelCulling", "Sub-Pixel Micro-Prop Culling", "Optimizer/Advanced > Universal Cache & Culling", true);
            sSubPixelCulling.describe("Culls tiny distant clutter beyond LOD1 (protects fences, windows, railings, and lit lamps).");

            sOutlineOpt = LiveSettings.toggle("vpo.outlineOpt", "Outline Pass Optimization", "Optimizer/Advanced > Universal Cache & Culling", true);
            sOutlineOpt.describe("Skips off-frustum outline FBO draws and uses half-res mask FBO on low GPUs.");

            sFarOutlineCulling = LiveSettings.toggle("vpo.farOutlineCulling", "Far & Micro-Prop Outline Culling", "Optimizer/Advanced > Universal Cache & Culling", true);
            sFarOutlineCulling.describe("Prunes silhouette outline blur passes on distant/tiny non-targeted props while keeping close, player, and aimed outlines crisp.");

            sTexCompression = LiveSettings.choice("vpo.texCompression", "Texture Compression", "Optimizer/Advanced > Universal Cache & Culling", COMPRESS_OPTIONS, 0);
            sTexCompression.describe("Auto uses BC7 Mode-6 (4x less VRAM, sharp voxel art) with BC3 fallback; Fast BC3 is quicker on cold builds.");

            sTexSizeCap = LiveSettings.choice("vpo.texSizeCap", "Max Texture Size Cap", "Optimizer/Advanced > Universal Cache & Culling", TEX_CAP_OPTIONS, 0);
            sTexSizeCap.describe("Caps >1024px 3D textures automatically on <=16GB RAM or low-VRAM GPUs while preserving normalized UV coordinates.");

            sRuntimeLod = LiveSettings.toggle("vpo.runtimeLod", "Runtime 3-Tier LOD Generation", "Optimizer/Advanced > Universal Cache & Culling", true);
            sRuntimeLod.describe("Generates LOD1 and alpha-aware LOD2 meshes cleanly on background workers.");

            sLod2BoxProxies = LiveSettings.toggle("vpo.lod2BoxProxies", "Far Solid Box Proxies (LOD2 Cubes)", "Optimizer/Advanced > Universal Cache & Culling", false);
            sLod2BoxProxies.describe("Optional Potato-GPU boost: replaces distant solid rectangular furniture with 12-tri box proxies (foliage/bushes always stay detailed; OFF keeps full silhouettes everywhere).");

            sDiskCacheQuota = LiveSettings.number("vpo.diskCacheQuotaMiB", "Disk Cache Quota (MiB)", "Optimizer/Advanced > Universal Cache & Culling", 256.0f, 2048.0f, 128.0f, (float) OptimizerConfig.diskCacheQuotaMiB);
            sDiskCacheQuota.describe("Maximum local disk space used under Zomboid/ViewpointOptimizerCache.");

            sClearDiskCache = LiveSettings.toggle("vpo.clearDiskCache", "Clear Local Disk Cache Now", "Optimizer/Advanced > Universal Cache & Culling", false);
            sClearDiskCache.describe("Flip ON to delete cached UCACHE files in the background (re-builds cleanly on demand).");

            // 6. Optimizer/Advanced > LOD & Distance
            sMinPackRing = LiveSettings.number("vpo.minPackRing", "3D Model Ring (chunks)", "Optimizer/Advanced > LOD & Distance", 2.0f, 8.0f, 1.0f, (float) OptimizerConfig.baseMinPackRing);
            sMinPackRing.describe("Chunk radius around the player rendering 3D models.");

            sLod0Distance = LiveSettings.number("vpo.lod0Distance", "LOD0 Full Detail Distance (tiles)", "Optimizer/Advanced > LOD & Distance", 5.0f, 72.0f, 1.0f, OptimizerConfig.baseLod0Distance);
            sLod0Distance.describe("Distance in tiles for full-detail LOD0 geometry.");

            sLod1Distance = LiveSettings.number("vpo.lod1Distance", "LOD1 Simplified 3D Distance (tiles)", "Optimizer/Advanced > LOD & Distance", 10.0f, 160.0f, 2.0f, OptimizerConfig.baseLod1Distance);
            sLod1Distance.describe("Distance in tiles for LOD1 geometry; set high (120-160) to disable far LOD2 switching live.");

            sLockLodDistances = LiveSettings.toggle("vpo.lockLodDistances", "Lock Manual LOD Distances", "Optimizer/Advanced > LOD & Distance", false);
            sLockLodDistances.describe("Prevents BottleneckGovernor from lowering your custom LOD0/LOD1 distances during FPS drops.");

            sShadowMaxDistance = LiveSettings.number("vpo.shadowMaxDistance", "Shadow Max Distance (tiles)", "Optimizer/Advanced > LOD & Distance", 8.0f, 64.0f, 2.0f, OptimizerConfig.baseShadowMaxDistance);
            sShadowMaxDistance.describe("Maximum distance for 3D model props casting sun shadows.");

            sShadowMinPropSize = LiveSettings.number("vpo.shadowMinPropSize", "Shadow Min Prop Size", "Optimizer/Advanced > LOD & Distance", 0.15f, 1.50f, 0.05f, OptimizerConfig.baseShadowMinPropSize);
            sShadowMinPropSize.describe("Smallest bounding extent in meters that casts 3D prop shadows.");

            // 7. Optimizer/Advanced > Compatibility & Extended
            sAmdGuard = LiveSettings.toggle("vpo.amdGuard", "Auto AMD Shader/Pose Guard", "Optimizer/Advanced > Compatibility & Extended", true);
            sAmdGuard.describe("Active ONLY on AMD/Radeon GPUs: adds pose compute barriers and safe sampler switches (0% cost on NVIDIA/Intel).");

            sExtendedGovernor = LiveSettings.toggle("vpo.extendedGovernor", "Extended Governor Mode (Grass/Corpses)", "Optimizer/Advanced > Compatibility & Extended", false);
            sExtendedGovernor.describe("Opt-in: allows the governor as a last resort to temporarily lower grass quality & corpse cap during heavy GPU drops.");

            int savedMode = sProfileMode.get();
            lastProfileMode = savedMode;
            OptimizerConfig.targetFps = Math.max(30, sTargetFps.getInt());
            OptimizerConfig.lockLodDistances = (sLockLodDistances != null) && sLockLodDistances.get();
            if (OptimizerConfig.lockLodDistances) {
                float savedLod0 = sLod0Distance.get();
                float savedLod1 = sLod1Distance.get();
                OptimizerConfig.baseLod0Distance = OptimizerConfig.targetLod0Distance = OptimizerConfig.lod0Distance = savedLod0;
                OptimizerConfig.baseLod1Distance = OptimizerConfig.targetLod1Distance = OptimizerConfig.lod1Distance = OptimizerConfig.lodDistance = savedLod1;
            }
            if (savedMode != OptimizerConfig.selectedProfileMode) {
                OptimizerConfig.setProfileMode(savedMode);
            }
            pushProfileBaselineToSliders();
            lastVoxelModels = sVoxelModels.get();
            lastKeepModelsLowPreset = sKeepModelsLowPreset.get();
            OptimizerConfig.voxelModelsEnabled = lastVoxelModels;
            OptimizerConfig.keepModelsOnLowPreset = lastKeepModelsLowPreset;
            syncFromUi();

            System.out.println("[PZViewpointOptimizer] Registered v4.2.3 Universal settings in Viewpoint Delete window (tab: Optimizer)");
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed registering Viewpoint LiveSettings: " + t);
        }
    }

    public static void updateProfileDescription() {
        if (sProfileMode != null) {
            sProfileMode.describe("Auto detects 4 independent axes: " + OptimizerConfig.activeSnapshot.summary());
        }
    }

    public static void pushProfileBaselineToSliders() {
        if (!REGISTERED.get() || sMinPackRing == null) return;
        try {
            updateProfileDescription();
            sMinPackRing.set((float) OptimizerConfig.baseMinPackRing);
            if (!OptimizerConfig.lockLodDistances) {
                sLod0Distance.set(OptimizerConfig.baseLod0Distance);
                sLod1Distance.set(OptimizerConfig.baseLod1Distance);
            }
            sShadowMaxDistance.set(OptimizerConfig.baseShadowMaxDistance);
            sShadowMinPropSize.set(OptimizerConfig.baseShadowMinPropSize);
            sDiskCacheQuota.set((float) OptimizerConfig.diskCacheQuotaMiB);

            lastRing = sMinPackRing.getInt();
            lastLod0 = sLod0Distance.get();
            lastLod1 = sLod1Distance.get();
            lastShadowDist = sShadowMaxDistance.get();
            lastShadowSize = sShadowMinPropSize.get();
        } catch (Throwable ignored) {}
    }

    public static void setVoxelModelsFromUi(boolean val) {
        lastVoxelModels = val;
        if (sVoxelModels != null && sVoxelModels.get() != val) {
            sVoxelModels.set(val);
        }
    }

    public static void setKeepModelsOnLowPresetFromUi(boolean val) {
        lastKeepModelsLowPreset = val;
        if (sKeepModelsLowPreset != null && sKeepModelsLowPreset.get() != val) {
            sKeepModelsLowPreset.set(val);
        }
    }

    public static void syncFromUi() {
        if (!REGISTERED.get() || sVoxelModels == null) return;
        try {
            boolean uiVm = sVoxelModels.get();
            if (uiVm != lastVoxelModels) {
                lastVoxelModels = uiVm;
                OptimizerConfig.voxelModelsEnabled = uiVm;
                try { Graphics.MODEL_PACKS.set(uiVm); } catch (Throwable ignored) {}
                ModelPackController.requestRebindOnMainThread();
            }

            if (sKeepModelsLowPreset != null) {
                boolean uiKeepLow = sKeepModelsLowPreset.get();
                if (uiKeepLow != lastKeepModelsLowPreset) {
                    lastKeepModelsLowPreset = uiKeepLow;
                    OptimizerConfig.keepModelsOnLowPreset = uiKeepLow;
                    ModelPackController.requestRebindOnMainThread();
                }
            }

            OptimizerConfig.universalCacheEnabled = sUniversalCache.get();
            OptimizerConfig.gpuComputeEnabled = sGpuCompute.get();
            OptimizerConfig.roomOcclusionEnabled = sRoomOcclusion.get();
            OptimizerConfig.shadowCullingEnabled = sShadowCulling.get();
            OptimizerConfig.subPixelCullingEnabled = sSubPixelCulling.get();
            OptimizerConfig.outlineOptEnabled = sOutlineOpt.get();
            if (sFarOutlineCulling != null) {
                OptimizerConfig.farOutlineCullingEnabled = sFarOutlineCulling.get();
            }

            boolean prevGov = OptimizerConfig.dynamicFpsGovernorEnabled;
            boolean newGov = sFpsGovernor.get();
            OptimizerConfig.dynamicFpsGovernorEnabled = newGov;
            if (prevGov && !newGov) {
                BottleneckGovernor.resetToProfileBaseline();
                OptimizerConfig.lod0Distance = OptimizerConfig.targetLod0Distance = OptimizerConfig.baseLod0Distance;
                OptimizerConfig.lod1Distance = OptimizerConfig.targetLod1Distance = OptimizerConfig.baseLod1Distance;
                OptimizerConfig.lodDistance = OptimizerConfig.baseLod1Distance;
                OptimizerConfig.shadowMaxDistance = OptimizerConfig.targetShadowMaxDistance = OptimizerConfig.baseShadowMaxDistance;
                OptimizerConfig.shadowMinPropSize = OptimizerConfig.targetShadowMinPropSize = OptimizerConfig.baseShadowMinPropSize;
                OptimizerConfig.subPixelCullRatio = OptimizerConfig.targetSubPixelCullRatio = OptimizerConfig.baseSubPixelCullRatio;
                OptimizerConfig.minPackRing = OptimizerConfig.baseMinPackRing;
            }

            OptimizerConfig.targetFps = Math.max(30, sTargetFps.getInt());
            OptimizerConfig.extendedGovernorEnabled = sExtendedGovernor.get();
            OptimizerConfig.governorVerifyStepsEnabled = sGovVerifySteps.get();
            OptimizerConfig.vramProtectionEnabled = sVramProtection.get();

            OptimizerConfig.texCompressionMode = sTexCompression.get();
            OptimizerConfig.texSizeCapMode = sTexSizeCap.get();
            OptimizerConfig.runtimeLodEnabled = sRuntimeLod.get();
            if (sLod2BoxProxies != null) {
                OptimizerConfig.lod2BoxProxiesEnabled = sLod2BoxProxies.get();
            }
            if (sLockLodDistances != null) {
                OptimizerConfig.lockLodDistances = sLockLodDistances.get();
            }
            OptimizerConfig.diskCacheQuotaMiB = Math.max(256, sDiskCacheQuota.getInt());

            if (sClearDiskCache.get()) {
                sClearDiskCache.set(false);
                UniversalCacheManager.clearDiskCacheAsync();
            }

            boolean prevSoftHeap = OptimizerConfig.adaptiveSoftHeapEnabled;
            boolean newSoftHeap = sAdaptiveSoftHeap.get();
            OptimizerConfig.adaptiveSoftHeapEnabled = newSoftHeap;
            if (prevSoftHeap && !newSoftHeap) {
                AdaptiveSoftHeap.restoreFullMaxHeap();
            }
            OptimizerConfig.gpuMipmapsEnabled = sGpuMipmaps.get();
            OptimizerConfig.ramWatchdogEnabled = sRamWatchdog.get();
            OptimizerConfig.combatGcDeferralEnabled = sCombatGcDeferral.get();
            OptimizerConfig.autoReleaseIsoFboEnabled = sAutoReleaseIsoFbo.get();
            OptimizerConfig.detailedTelemetryEnabled = sDetailedTelemetry.get();

            OptimizerConfig.atlasCompressionEnabled = sAtlasCompression.get();
            if (sAtlasDiskCache != null) {
                OptimizerConfig.atlasDiskCacheEnabled = sAtlasDiskCache.get();
            }
            OptimizerConfig.floorCompressionEnabled = sFloorCompression.get();
            OptimizerConfig.shellQuantizationEnabled = sShellQuantization.get();

            boolean drsNow = sDrsEnabled.get();
            if (!drsNow && lastDrsEnabled) {
                DrsController.resetTo100();
            }
            lastDrsEnabled = drsNow;
            OptimizerConfig.drsEnabled = drsNow;
            int drsIdx = Math.max(0, Math.min(DRS_MIN_SCALE_VALUES.length - 1, sDrsMinScale.get()));
            OptimizerConfig.drsMinScalePct = DRS_MIN_SCALE_VALUES[drsIdx];
            OptimizerConfig.drsFrameGenSafe = sDrsFrameGenSafe.get();

            OptimizerConfig.characterPoseThinningEnabled = sCharPoseThin.get();
            OptimizerConfig.characterPoseMinDist = Math.max(16.0f, Math.min(48.0f, sCharPoseDist.get()));
            OptimizerConfig.speedCharCullEnabled = sSpeedCharCull.get();
            if (sMainFramePacing != null) {
                OptimizerConfig.mainFramePacingEnabled = sMainFramePacing.get();
            }
            boolean prevCpuStream = OptimizerConfig.cpuStreamingGovernorEnabled;
            boolean newCpuStream = sCpuStreamGov.get();
            OptimizerConfig.cpuStreamingGovernorEnabled = newCpuStream;
            if (prevCpuStream && !newCpuStream) {
                BottleneckGovernor.restoreMainStreamingIfDisabled();
            }

            OptimizerConfig.amdGpuProtectionEnabled = sAmdGuard.get();

            int uiMode = sProfileMode.get();
            if (uiMode != lastProfileMode) {
                lastProfileMode = uiMode;
                OptimizerConfig.lockLodDistances = false;
                if (sLockLodDistances != null && sLockLodDistances.get()) {
                    sLockLodDistances.set(false);
                }
                OptimizerConfig.setProfileMode(uiMode);
                pushProfileBaselineToSliders();
                return;
            }

            int uiRing = sMinPackRing.getInt();
            if (uiRing != lastRing) {
                lastRing = uiRing;
                OptimizerConfig.baseMinPackRing = uiRing;
                OptimizerConfig.minPackRing = uiRing;
            }

            float uiLod0 = sLod0Distance.get();
            if (Math.abs(uiLod0 - lastLod0) > 0.01f) {
                lastLod0 = uiLod0;
                OptimizerConfig.baseLod0Distance = uiLod0;
                OptimizerConfig.targetLod0Distance = uiLod0;
                OptimizerConfig.lod0Distance = uiLod0;
                if (sLockLodDistances != null && !sLockLodDistances.get()) {
                    sLockLodDistances.set(true);
                    OptimizerConfig.lockLodDistances = true;
                }
            }

            float uiLod1 = sLod1Distance.get();
            if (Math.abs(uiLod1 - lastLod1) > 0.01f) {
                lastLod1 = uiLod1;
                OptimizerConfig.baseLod1Distance = uiLod1;
                OptimizerConfig.targetLod1Distance = uiLod1;
                OptimizerConfig.lod1Distance = uiLod1;
                OptimizerConfig.lodDistance = uiLod1;
                if (sLockLodDistances != null && !sLockLodDistances.get()) {
                    sLockLodDistances.set(true);
                    OptimizerConfig.lockLodDistances = true;
                }
            }

            float uiShadow = sShadowMaxDistance.get();
            if (Math.abs(uiShadow - lastShadowDist) > 0.01f) {
                lastShadowDist = uiShadow;
                OptimizerConfig.baseShadowMaxDistance = uiShadow;
                OptimizerConfig.targetShadowMaxDistance = uiShadow;
                OptimizerConfig.shadowMaxDistance = uiShadow;
            }

            float uiShSize = sShadowMinPropSize.get();
            if (Math.abs(uiShSize - lastShadowSize) > 0.01f) {
                lastShadowSize = uiShSize;
                OptimizerConfig.baseShadowMinPropSize = uiShSize;
                OptimizerConfig.targetShadowMinPropSize = uiShSize;
                OptimizerConfig.shadowMinPropSize = uiShSize;
            }
        } catch (Throwable ignored) {}
    }

    private OptimizerLiveSettings() {}
}
