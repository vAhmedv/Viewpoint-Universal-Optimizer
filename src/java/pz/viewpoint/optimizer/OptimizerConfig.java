package pz.viewpoint.optimizer;

import java.lang.management.ManagementFactory;
import pz.viewpoint.optimizer.gpu.GlBackend;
import pz.viewpoint.optimizer.hw.AdaptiveSoftHeap;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import pz.viewpoint.optimizer.hw.HardwareProfiler;
import pz.viewpoint.optimizer.hw.HardwareProfiler.HardwareSnapshot;
import viewpoint.core.View;
import viewpoint.platform.Pool;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.SpriteDetails.IsoFlagType;

/**
 * Central runtime configuration and 4-axis hardware-adaptive pool/tuning controller for
 * PZViewpointOptimizer v3.0.0 Universal.
 */
public final class OptimizerConfig {

    // Profile selection modes in Delete -> Optimizer UI:
    // 0 = Auto (4-Axis independent scoring), 1..5 = manual uniform tier overrides (Potato..Ultra)
    public static final int PROFILE_AUTO = 0;
    public static final int PROFILE_POTATO = 1;
    public static final int PROFILE_LOW = 2;
    public static final int PROFILE_BALANCED = 3;
    public static final int PROFILE_HIGH = 4;
    public static final int PROFILE_ULTRA = 5;

    // Master & feature toggles
    public static volatile boolean voxelModelsEnabled = true;
    public static volatile boolean keepModelsOnLowPreset = true;
    public static volatile boolean universalCacheEnabled = true;
    public static volatile boolean runtimeLodEnabled = true;
    public static volatile boolean lod2BoxProxiesEnabled = false;
    public static volatile boolean lockLodDistances = false;
    public static volatile boolean gpuComputeEnabled = true;
    public static volatile boolean roomOcclusionEnabled = true;
    public static volatile boolean shadowCullingEnabled = true;
    public static volatile boolean subPixelCullingEnabled = true;
    public static volatile boolean outlineOptEnabled = true;
    public static volatile boolean farOutlineCullingEnabled = true;
    public static volatile boolean mainFramePacingEnabled = true;

    // v4.0 VRAM Revolution & Zero-Stutter DRS
    public static volatile boolean atlasCompressionEnabled = true;
    public static volatile boolean atlasDiskCacheEnabled = true;
    public static volatile boolean floorCompressionEnabled = true;
    public static volatile boolean shellQuantizationEnabled = true;
    public static volatile boolean drsEnabled = true;
    public static volatile int drsMinScalePct = 75;
    public static volatile boolean drsFrameGenSafe = true;

    // v4.1 Universal: Character CPU, Streaming Governor, Auto AMD Guard, Prewarm & Peak-RAM Controls
    public static volatile boolean adaptiveSoftHeapEnabled = true;
    public static volatile boolean gpuMipmapsEnabled = true;
    public static volatile boolean characterPoseThinningEnabled = true;
    public static volatile float characterPoseMinDist = 26.0f;
    public static volatile boolean speedCharCullEnabled = true;
    public static volatile boolean cpuStreamingGovernorEnabled = true;
    public static volatile boolean governorVerifyStepsEnabled = true;
    public static volatile boolean amdGpuProtectionEnabled = true;

    public static volatile boolean dynamicFpsGovernorEnabled = true;
    public static volatile boolean extendedGovernorEnabled = false; // Opt-in default OFF
    public static volatile boolean vramProtectionEnabled = true;
    public static volatile boolean ramWatchdogEnabled = true;
    public static volatile boolean combatGcDeferralEnabled = true;
    public static volatile boolean autoReleaseIsoFboEnabled = true;
    public static volatile boolean detailedTelemetryEnabled = true;

    // Compression / cache controls (0=Auto BC7/BC3, 1=Fast BC3, 2=Off RGBA8)
    public static volatile int texCompressionMode = 0;
    // Texture size cap mode (0=Auto from vramTier, 1=512, 2=1024, 3=2048)
    public static volatile int texSizeCapMode = 0;
    public static volatile int diskCacheQuotaMiB = 1024;

    public static volatile int targetFps = 60;
    public static volatile int selectedProfileMode = PROFILE_AUTO;
    public static volatile HardwareSnapshot activeSnapshot = HardwareProfiler.getLatest();

    // Detected hardware legacy-compatible summary fields
    public static volatile long detectedRamMiB = 16384L;
    public static volatile long detectedVramMiB = 0L;
    public static volatile String detectedGpuName = "Unknown";

    // Profile baselines (ceiling) & governor floors
    public static volatile float baseLod0Distance = 13.0f;
    public static volatile float baseLod1Distance = 28.0f;
    public static volatile float minLod0Distance = 8.0f;
    public static volatile float minLod1Distance = 18.0f;
    public static volatile float baseShadowMaxDistance = 26.0f;
    public static volatile float minShadowMaxDistance = 14.0f;
    public static volatile float baseShadowMinPropSize = 0.45f;
    public static volatile float maxShadowMinPropSize = 0.90f;
    public static volatile float baseSubPixelCullRatio = 0.011f;
    public static volatile float maxSubPixelCullRatio = 0.018f;
    public static volatile int baseMinPackRing = 4;

    // Target values set by BottleneckGovernor (lerped smoothly into live values per frame)
    public static volatile float targetLod0Distance = 13.0f;
    public static volatile float targetLod1Distance = 28.0f;
    public static volatile float targetShadowMaxDistance = 26.0f;
    public static volatile float targetShadowMinPropSize = 0.45f;
    public static volatile float targetSubPixelCullRatio = 0.011f;

    // Live active values read every frame by GpuCullDispatcher & ModelPacks.ring()
    public static volatile float lod0Distance = 13.0f;
    public static volatile float lod1Distance = 28.0f;
    public static volatile float lodDistance = 28.0f;
    public static volatile float shadowMaxDistance = 26.0f;
    public static volatile float shadowMinPropSize = 0.45f;
    public static volatile float subPixelCullRatio = 0.011f;
    public static volatile int minPackRing = 4;

    // Per-axis derived runtime budgets & settings
    public static volatile int workerThreads = 4;
    public static volatile int maxInFlightModels = 24;
    public static volatile long stagingBudgetBytes = 64L << 20;
    public static volatile int isoFboReleaseDelaySec = 10;
    public static volatile int vramFreeFloorMiB = 850;
    public static volatile boolean outlineHalfRes = false;

    // RAM Watchdog thresholds (MiB)
    public static volatile long watchdogHeapThresholdMiB = 3400L;
    public static volatile long watchdogDeltaMiB = 1536L;
    public static volatile long watchdogFreePhysFloorMiB = 3000L;

    static {
        initHardwareProfile();
    }

    public static void initHardwareProfile() {
        try {
            HardwareSnapshot probed = HardwareProfiler.probeEarly(targetFps);
            applySnapshot(probed, false);
            System.out.println(String.format(
                "[PZViewpointOptimizer][HW] Boot probe: %s | packPool=%dM wallPool=%dM worker=%dT",
                activeSnapshot.summary(),
                getDynamicPoolCapBytes() >> 20,
                getWallPoolCapBytes() >> 20,
                workerThreads
            ));
            applyMemoryGuard();
        } catch (Throwable t) {
            System.out.println("[PZViewpointOptimizer] Early probe fallback: " + t);
        }
    }

    public static void refreshOnGlReady() {
        try {
            HardwareSnapshot probed = HardwareProfiler.probeOnGlReady(targetFps);
            if (selectedProfileMode == PROFILE_AUTO) {
                applySnapshot(probed, true);
            } else {
                applySnapshot(probed.withUniformTier(selectedProfileMode - 1), true);
            }
            System.out.println(String.format(
                "[PZViewpointOptimizer][HW] GL-Ready 4-Axis: %s | GL4.5_DSA=%s BPTC=%s S3TC=%s Compute=%s fmt=%s",
                activeSnapshot.summary(),
                GlBackend.dsaSupported,
                GlBackend.bptcSupported,
                GlBackend.s3tcSupported,
                GlBackend.computeSupported,
                GlBackend.formatName(getEffectiveTexFormat())
            ));
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] GL probe refresh error: " + t);
        }
    }

    public static void setProfileMode(int mode) {
        HardwareSnapshot base = HardwareProfiler.getLatest();
        if (mode <= PROFILE_AUTO || mode > PROFILE_ULTRA) {
            selectedProfileMode = PROFILE_AUTO;
            applySnapshot(base, true);
        } else {
            selectedProfileMode = mode;
            applySnapshot(base.withUniformTier(mode - 1), true);
        }
    }

    public static void setHardwareProfile(int profile) {
        setProfileMode(profile);
    }

    private static void applySnapshot(HardwareSnapshot snap, boolean applyPoolsNow) {
        activeSnapshot = snap;
        detectedRamMiB = snap.ramMiB;
        detectedVramMiB = snap.vramMiB;
        detectedGpuName = snap.gpuName;

        int mem = snap.memTier;
        int vram = snap.vramTier;
        int gpu = snap.gpuTier;
        int cpu = snap.cpuTier;

        // Axis 1: Memory
        stagingBudgetBytes = (long) HardwareProfiler.STAGING_MB[mem] << 20;
        diskCacheQuotaMiB = HardwareProfiler.DISK_CACHE_QUOTA_MB[mem];
        watchdogHeapThresholdMiB = HardwareProfiler.WATCHDOG_HEAP_MIB[mem];
        watchdogDeltaMiB = HardwareProfiler.WATCHDOG_DELTA_MIB[mem];
        watchdogFreePhysFloorMiB = HardwareProfiler.WATCHDOG_PHYS_MIB[mem];

        // Axis 2: VRAM
        isoFboReleaseDelaySec = HardwareProfiler.ISO_FBO_DELAY_SEC[vram];
        vramFreeFloorMiB = HardwareProfiler.VRAM_FREE_FLOOR_MIB[vram];

        // Axis 3: GPU
        boolean keepLockedLod = lockLodDistances;
        float savedBaseLod0 = baseLod0Distance;
        float savedBaseLod1 = baseLod1Distance;
        baseLod0Distance = keepLockedLod ? savedBaseLod0 : HardwareProfiler.BASE_LOD0_DIST[gpu];
        minLod0Distance = HardwareProfiler.MIN_LOD0_DIST[gpu];
        baseLod1Distance = keepLockedLod ? savedBaseLod1 : HardwareProfiler.BASE_LOD1_DIST[gpu];
        minLod1Distance = HardwareProfiler.MIN_LOD1_DIST[gpu];
        baseShadowMaxDistance = HardwareProfiler.BASE_SHADOW_DIST[gpu];
        minShadowMaxDistance = HardwareProfiler.MIN_SHADOW_DIST[gpu];
        baseShadowMinPropSize = HardwareProfiler.BASE_SHADOW_SIZE[gpu];
        maxShadowMinPropSize = HardwareProfiler.MAX_SHADOW_SIZE[gpu];
        baseSubPixelCullRatio = HardwareProfiler.BASE_SUBPIXEL[gpu];
        maxSubPixelCullRatio = HardwareProfiler.MAX_SUBPIXEL[gpu];
        baseMinPackRing = HardwareProfiler.BASE_PACK_RING[gpu];
        outlineHalfRes = (gpu <= HardwareProfiler.TIER_LOW);
        drsMinScalePct = pz.viewpoint.optimizer.gpu.DrsController.defaultMinScaleForGpuTier(gpu);

        // Axis 4: CPU
        workerThreads = HardwareProfiler.WORKER_THREADS[cpu];
        maxInFlightModels = HardwareProfiler.MAX_IN_FLIGHT[cpu];

        // Set live and target values to profile baseline
        lod0Distance = targetLod0Distance = baseLod0Distance;
        lod1Distance = targetLod1Distance = baseLod1Distance;
        lodDistance = baseLod1Distance;
        shadowMaxDistance = targetShadowMaxDistance = baseShadowMaxDistance;
        shadowMinPropSize = targetShadowMinPropSize = baseShadowMinPropSize;
        subPixelCullRatio = targetSubPixelCullRatio = baseSubPixelCullRatio;
        minPackRing = baseMinPackRing;

        BottleneckGovernor.resetToProfileBaseline();
        if (applyPoolsNow) {
            applyViewpointHardwarePools();
        }
    }

    public static int getEffectiveTexFormat() {
        return GlBackend.resolveEffectiveTexFormat(texCompressionMode);
    }

    public static int getEffectiveMaxTexDim() {
        return switch (texSizeCapMode) {
            case 1 -> 512;
            case 2 -> 1024;
            case 3 -> 2016;
            default -> {
                int vramCap = HardwareProfiler.MAX_TEX_DIM[activeSnapshot.vramTier];
                // Smart 16 GB RAM protection: cap >1024px 3D textures on <=16 GB RAM (TIER_BALANCED)
                // to save 75% texture/staging commit regardless of GPU VRAM size.
                int memCap = (activeSnapshot.memTier <= HardwareProfiler.TIER_POTATO) ? 512
                    : (activeSnapshot.memTier <= HardwareProfiler.TIER_BALANCED) ? 1024
                    : 2016;
                yield Math.min(vramCap, memCap);
            }
        };
    }

    public static long getDynamicPoolCapBytes() {
        return (long) HardwareProfiler.PACKS_POOL_MIB[activeSnapshot.vramTier] << 20;
    }

    public static long getWallPoolCapBytes() {
        int baseMiB = HardwareProfiler.WALLS_POOL_MIB[activeSnapshot.vramTier];
        // Scale Wall pool to 224-256M when system RAM >= 32GB (HIGH/ULTRA) & VRAM >= 8GB
        if (activeSnapshot.memTier >= HardwareProfiler.TIER_HIGH
            && activeSnapshot.vramTier >= HardwareProfiler.TIER_BALANCED) {
            int ramBoostMiB = (activeSnapshot.memTier >= HardwareProfiler.TIER_ULTRA
                || activeSnapshot.vramTier >= HardwareProfiler.TIER_ULTRA) ? 256 : 224;
            baseMiB = Math.max(baseMiB, ramBoostMiB);
        }
        return (long) baseMiB << 20;
    }

    /**
     * Dynamically raises Pool.WALLS by +32 MiB up to hardware-safe 256 MiB ceiling if runtime
     * wall-face allocation pressure exceeds 85% and VRAM is healthy.
     */
    public static void maybeGrowWallPoolDynamically() {
        try {
            if (Pool.WALLS == null || BottleneckGovernor.isVramEmergency()) {
                return;
            }
            long cap = Pool.WALLS.cap();
            long used = Pool.WALLS.used();
            if (cap <= 0L || used * 100L < cap * 85L) {
                return;
            }
            long maxTargetMiB = (activeSnapshot.memTier >= HardwareProfiler.TIER_ULTRA
                || activeSnapshot.vramTier >= HardwareProfiler.TIER_ULTRA) ? 256L
                : (activeSnapshot.memTier >= HardwareProfiler.TIER_HIGH
                    || activeSnapshot.vramTier >= HardwareProfiler.TIER_HIGH) ? 224L
                : 192L;
            long maxTargetBytes = maxTargetMiB << 20;
            if (cap < maxTargetBytes) {
                long nextCap = Math.min(maxTargetBytes, cap + (32L << 20));
                applyPoolFloor(Pool.WALLS, nextCap, false);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Scales a Viewpoint pool upward when chosen < target, never passing a negative raise()
     * offset that would produce a negative cap() if a preset later lowers chosen.
     */
    private static void applyPoolFloor(Pool pool, long targetCapBytes, boolean clampLimit) {
        if (pool == null) {
            return;
        }
        long clamped = Math.max(0L, targetCapBytes);
        long chosen = Math.max(0L, pool.chosen());
        pool.raise(chosen < clamped ? (clamped - chosen) : 0L);
        if (clampLimit) {
            pool.limit(clamped > 0L ? clamped : Long.MAX_VALUE);
        }
    }

    private static void applyPoolLimitFromMiB(Pool pool, int limitMiB) {
        if (pool == null) {
            return;
        }
        pool.limit(limitMiB > 0 ? ((long) limitMiB << 20) : Long.MAX_VALUE);
    }

    /**
     * Dynamically scales Viewpoint memory pools along independent Memory & VRAM axes without
     * clobbering user config files. Raises Pool.WALLS to prevent 64 MiB wall-face pool saturation,
     * and enforces a hard safe floor on Pool.RELIEF so Terrain Relief (~96 MiB) never fails to load.
     */
    public static void applyViewpointHardwarePools() {
        try {
            HardwareSnapshot s = activeSnapshot;
            applyPoolFloor(Pool.PACKS, getDynamicPoolCapBytes(), true);
            applyPoolFloor(Pool.WALLS, getWallPoolCapBytes(), false);

            int m = s.memTier;
            applyPoolLimitFromMiB(Pool.SHELL, HardwareProfiler.SHELL_POOL_MIB[m]);
            applyPoolLimitFromMiB(Pool.FLOORS, HardwareProfiler.FLOOR_POOL_MIB[m]);
            applyPoolLimitFromMiB(Pool.CORPSES, HardwareProfiler.CORPSE_POOL_MIB[m]);
            applyPoolLimitFromMiB(Pool.MODEL_MESHES, HardwareProfiler.MODEL_MESH_POOL_MIB[m]);
            applyPoolLimitFromMiB(Pool.CPU, HardwareProfiler.CPU_POOL_MIB[m]);
            applyPoolLimitFromMiB(Pool.FAR, HardwareProfiler.FAR_POOL_MIB[m]);

            int reliefMiB = Math.max(HardwareProfiler.MIN_RELIEF_POOL_MIB, HardwareProfiler.RELIEF_POOL_MIB[m]);
            applyPoolFloor(Pool.RELIEF, (long) reliefMiB << 20, true);
            applyPoolLimitFromMiB(Pool.TEXTURE_PACKS, HardwareProfiler.TEXPACK_POOL_MIB[m]);

            System.out.println(String.format(
                "[PZViewpointOptimizer] Applied pools [%s]: PACKS=%dM WALLS=%dM RELIEF=%dM TEXPACKS=%s isoFboDelay=%ds watchdogHeap=%dM",
                s.compactAxes(),
                Pool.PACKS.cap() >> 20,
                Pool.WALLS.cap() >> 20,
                Pool.RELIEF.cap() >> 20,
                HardwareProfiler.TEXPACK_POOL_MIB[m] > 0 ? (Pool.TEXTURE_PACKS.cap() >> 20) + "M" : "unlim",
                isoFboReleaseDelaySec,
                watchdogHeapThresholdMiB
            ));
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed to apply Viewpoint pools: " + t);
        }
    }

    public static String getEffectiveProfileName() {
        if (selectedProfileMode == PROFILE_AUTO) {
            return "Auto (" + activeSnapshot.compactAxes() + ")";
        }
        return HardwareProfiler.tierName(selectedProfileMode - 1);
    }

    public static String getShortProfileName() {
        if (selectedProfileMode == PROFILE_AUTO) {
            HardwareSnapshot s = activeSnapshot;
            return HardwareProfiler.tierName(s.gpuTier) + "/" + HardwareProfiler.tierName(s.vramTier);
        }
        return HardwareProfiler.tierName(selectedProfileMode - 1);
    }

    public static synchronized void applyMemoryGuard() {
        if (adaptiveSoftHeapEnabled) {
            AdaptiveSoftHeap.applyBootCap();
        } else {
            AdaptiveSoftHeap.restoreFullMaxHeap();
        }
    }

    public static void triggerUncommitGcAsync(String reason) {
        String safeReason = (reason != null && !reason.isEmpty()) ? reason : "Manual";
        Thread t = new Thread(() -> {
            try {
                long beforeCommitMiB = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getCommitted() >> 20;
                MemoryTelemetry.logSnapshot(safeReason + "-BEFORE-GC");
                boolean doublePass = "MainMenu".equals(safeReason) || "PostWorldLoad".equals(safeReason);
                System.gc();
                if (doublePass) {
                    Thread.sleep(300L);
                    System.gc();
                    Thread.sleep(350L);
                } else {
                    Thread.sleep(250L);
                }
                var afterUsage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                long afterCommitMiB = afterUsage.getCommitted() >> 20;
                long afterUsedMiB = afterUsage.getUsed() >> 20;
                BottleneckGovernor.onGcCompleted(safeReason, beforeCommitMiB, afterCommitMiB, afterUsedMiB);
                MemoryTelemetry.logSnapshot(safeReason + "-AFTER-GC");
            } catch (Throwable err) {
                System.err.println("[PZViewpointOptimizer] UncommitGC (" + safeReason + ") error: " + err);
            }
        }, "PZViewpointOptimizer-UncommitGC-" + safeReason);
        t.setDaemon(true);
        t.start();
    }

    public static boolean shouldAllowRoomOcclusion(boolean roomOcclusionOn, boolean vpFirstPersonEnabled) {
        return roomOcclusionOn && vpFirstPersonEnabled;
    }

    private static boolean isViewFirstPersonEnabled() {
        try {
            return View.enabled;
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Window/Door-Safe CPU Room Occlusion Culling (v3.0).
     * Never culls props in Isometric mode (cutaway roofs expose interiors), exterior squares,
     * squares with windows/doors, or perimeter squares directly adjacent to the outside.
     */
    public static boolean shouldCull(IsoObject obj) {
        if (obj == null || !shouldAllowRoomOcclusion(roomOcclusionEnabled, isViewFirstPersonEnabled())) {
            return false;
        }
        IsoGridSquare sq = obj.getSquare();
        if (sq == null || sq.getRoom() == null) {
            return false;
        }

        IsoPlayer player = IsoPlayer.hasInstance() ? IsoPlayer.getInstance() : null;
        if (player == null && IsoPlayer.players != null && IsoPlayer.players.length > 0) {
            player = IsoPlayer.players[0];
        }
        if (player == null) {
            return false;
        }

        IsoGridSquare playerSq = player.getCurrentSquare();
        if (playerSq != null && playerSq.getRoom() == null) {
            float dx = sq.x - player.getX();
            float dy = sq.y - player.getY();
            if ((dx * dx + dy * dy) > 16.0f && !sq.getCanSee(0)) {
                if (isNearPerimeterOrOpening(sq)) {
                    return false;
                }
                return true;
            }
        }
        return false;
    }

    private static boolean isNearPerimeterOrOpening(IsoGridSquare sq) {
        if (hasOpeningFlag(sq)) {
            return true;
        }
        IsoGridSquare n = sq.getN();
        IsoGridSquare s = sq.getS();
        IsoGridSquare e = sq.getE();
        IsoGridSquare w = sq.getW();
        return (n != null && (n.getRoom() == null || hasOpeningFlag(n)))
            || (s != null && (s.getRoom() == null || hasOpeningFlag(s)))
            || (e != null && (e.getRoom() == null || hasOpeningFlag(e)))
            || (w != null && (w.getRoom() == null || hasOpeningFlag(w)));
    }

    private static boolean hasOpeningFlag(IsoGridSquare sq) {
        return sq.has(IsoFlagType.windowN)
            || sq.has(IsoFlagType.windowW)
            || sq.has(IsoFlagType.doorN)
            || sq.has(IsoFlagType.doorW);
    }

    private OptimizerConfig() {}
}
