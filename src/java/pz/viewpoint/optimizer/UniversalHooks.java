package pz.viewpoint.optimizer;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import pz.viewpoint.optimizer.cache.UniversalAssetCompiler;
import pz.viewpoint.optimizer.cache.UniversalCacheManager;
import pz.viewpoint.optimizer.cache.UniversalStagingCache;
import pz.viewpoint.optimizer.cache.UniversalStagingCache.StagedUniversalModel;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import pz.viewpoint.optimizer.hw.HardwareProfiler;
import pz.viewpoint.optimizer.packs.ModelPackController;
import viewpoint.packs.ModelPacks;
import viewpoint.packs.PackLoads;
import viewpoint.platform.Graphics;
import viewpoint.render.PackData;
import viewpoint.render.PackModel;
import viewpoint.render.PackModels;

/**
 * Public static facade invoked by thin @Advice patches and Lua hooks.
 * Coordinates universal warm-cache loading, background multi-threaded compilation, adaptive GL upload
 * micro-budgets with hitch protection, tier-adaptive 2D FBO eviction, and 4-axis hardware init.
 */
public final class UniversalHooks {

    private static final long PACK_MODELS_LOOP_LIMIT = 4_194_304L; // Viewpoint PackModels.UPLOAD_BYTES

    private static volatile boolean initialized = false;
    private static volatile boolean glInitialized = false;
    private static volatile boolean worldLoaded = false;
    private static volatile long firstInWorldObservedMs = 0L;
    private static volatile long lastLuaGovernorTickMs = 0L;
    private static volatile long lastJavaGovernorTickMs = 0L;

    private static final AtomicBoolean loggedShaderPatch = new AtomicBoolean(false);
    private static final AtomicBoolean startupGcTriggered = new AtomicBoolean(false);
    private static final AtomicBoolean worldLoadGcTriggered = new AtomicBoolean(false);

    // Per-worker thread handoff between @OnEnter and @OnExit of PackLoads.load
    private static final ThreadLocal<PackData> TLS_WARM_DATA = new ThreadLocal<>();

    // Render-thread upload pacing counters
    private static long uploadFrameStartNanos = 0L;
    private static int uploadFrameModels = 0;
    private static long uploadFrameBytes = 0L;
    private static int uploadFrameSweepCounter = 0;

    // 3D idle isometric FBO release tracking
    private static Method mIsoRelease = null;
    private static boolean isoReleaseLookupDone = false;
    private static long isoIn3dStartNanos = 0L;
    private static boolean isoReleasedThisStay = false;

    // PackLoads.frame() reflection handles for extra concurrency pump
    private static volatile boolean packLoadsRefReady = false;
    private static ThreadPoolExecutor packLoadsWorker;
    private static java.util.ArrayDeque<?> packLoadsAsked;
    private static Method mPackLoadsLoad;
    private static Method mPackRootsOf;

    public static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (UniversalHooks.class) {
            if (initialized) {
                return;
            }
            initialized = true;

            OptimizerConfig.applyMemoryGuard();
            ModelPackController.loadPersistedState();
            OptimizerLiveSettings.ensureRegistered();
            MemoryTelemetry.start();
            MemoryTelemetry.logSnapshot("Init");
            OptimizerConfig.applyViewpointHardwarePools();
            scalePackLoadsWorker(OptimizerConfig.workerThreads);
            UniversalCacheManager.triggerPruneIfOverQuotaAsync();
        }
    }

    public static void onGlContextReady() {
        if (glInitialized) {
            return;
        }
        synchronized (UniversalHooks.class) {
            if (glInitialized) {
                return;
            }
            glInitialized = true;
            OptimizerConfig.refreshOnGlReady();
            OptimizerLiveSettings.pushProfileBaselineToSliders();
            scalePackLoadsWorker(OptimizerConfig.workerThreads);
            MemoryTelemetry.logSnapshot("GL-Ready");
        }
    }

    public static synchronized void scalePackLoadsWorker(int targetThreads) {
        try {
            ensurePackLoadsReflection();
            if (packLoadsWorker != null) {
                int clamped = Math.max(1, Math.min(8, targetThreads));
                if (packLoadsWorker.getMaximumPoolSize() != clamped || packLoadsWorker.getCorePoolSize() != clamped) {
                    if (clamped > packLoadsWorker.getMaximumPoolSize()) {
                        packLoadsWorker.setMaximumPoolSize(clamped);
                        packLoadsWorker.setCorePoolSize(clamped);
                    } else {
                        packLoadsWorker.setCorePoolSize(clamped);
                        packLoadsWorker.setMaximumPoolSize(clamped);
                    }
                    System.out.println("[PZViewpointOptimizer] Scaled PackLoads.WORKER pool to " + clamped + " threads");
                }
            }
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer] Failed scaling PackLoads.WORKER: " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void ensurePackLoadsReflection() throws Exception {
        if (packLoadsRefReady) return;
        Field fW = PackLoads.class.getDeclaredField("WORKER");
        fW.setAccessible(true);
        packLoadsWorker = (ThreadPoolExecutor) fW.get(null);
        Field fA = PackLoads.class.getDeclaredField("asked");
        fA.setAccessible(true);
        packLoadsAsked = (java.util.ArrayDeque<?>) fA.get(null);
        Method mLoad = PackLoads.class.getDeclaredMethod("load", File.class, Path.class);
        mLoad.setAccessible(true);
        mPackLoadsLoad = mLoad;
        Class<?> rootsCls = Class.forName("viewpoint.packs.PackRoots");
        Method mOf = rootsCls.getDeclaredMethod("of", File.class);
        mOf.setAccessible(true);
        mPackRootsOf = mOf;
        packLoadsRefReady = true;
    }

    /**
     * Pushes extra queued models from PackLoads.asked into the multi-threaded worker pool beyond
     * Viewpoint's hardcoded IN_FLIGHT=8 limit while respecting staging RAM headroom.
     */
    @SuppressWarnings("unchecked")
    public static void pumpExtraPackLoads() {
        try {
            ensureInitialized();
            ensurePackLoadsReflection();
            if (packLoadsAsked == null || packLoadsWorker == null || PackModels.full()) {
                return;
            }
            int limit = OptimizerConfig.maxInFlightModels;
            if (BottleneckGovernor.getMainThrottleLevel() >= 1) {
                limit = 8;
            }
            int reading = PackModels.onTheirWay();
            if (reading >= limit || packLoadsAsked.isEmpty()) {
                return;
            }
            long now = System.nanoTime();
            while (reading < limit && !packLoadsAsked.isEmpty() && !PackModels.full() && UniversalStagingCache.hasRoomFor(1024L * 1024L)) {
                final PackModel m = (PackModel) packLoadsAsked.poll();
                if (m == null) break;
                if (now - m.wanted() > 5_000_000_000L) {
                    PackModels.dropped(m);
                } else {
                    PackModels.onItsWay();
                    reading++;
                    packLoadsWorker.execute(() -> {
                        try {
                            Path root = (Path) mPackRootsOf.invoke(null, m.obj);
                            PackData d = (PackData) mPackLoadsLoad.invoke(null, m.obj, root);
                            m.read(d);
                        } catch (Throwable ex) {
                            m.failed();
                            PackModels.offItsWay();
                        }
                    });
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void onMainScreenEnter() {
        pz.viewpoint.optimizer.hw.AdaptiveSoftHeap.applyBootCapIfBootPhase();
        worldLoaded = false;
        firstInWorldObservedMs = 0L;
        lastJavaGovernorTickMs = 0L;
        worldLoadGcTriggered.set(false);
        isoIn3dStartNanos = 0L;
        isoReleasedThisStay = false;
    }

    /**
     * Skips ucache:// redirection for external mods whose PackLoads advice inspects PackData.art()
     * expecting a real file path (e.g. ProjectViewpointNearVegetation).
     */
    public static boolean isExternalManagedModel(File objFile, String artKey) {
        if (artKey != null && artKey.contains("://") && !artKey.startsWith("ucache://")) {
            return true;
        }
        if (objFile != null) {
            String lp = objFile.getPath().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            if (lp.contains("nearvegetation") || lp.contains("/pvnv/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Ensures Pool.WALLS keeps at least our hardware-profile floor even after Viewpoint applies a Potato preset.
     */
    public static void ensureWallPoolFloor() {
        try {
            long floor = OptimizerConfig.getWallPoolCapBytes();
            long chosen = viewpoint.platform.Pool.WALLS.chosen();
            long curCap = viewpoint.platform.Pool.WALLS.cap();
            if (curCap < floor) {
                viewpoint.platform.Pool.WALLS.raise(Math.max(0L, floor - chosen));
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Called at @OnEnter(skipOn=true) of PackLoads.load(File, Path) on a worker thread.
     * If warm disk cache hits, stages into off-heap buffer and stores sentinel PackData in TLS.
     */
    public static boolean tryWarmCacheLoad(File objFile) {
        ensureInitialized();
        if (!OptimizerConfig.universalCacheEnabled || objFile == null || isExternalManagedModel(objFile, null)) {
            return false;
        }
        StagedUniversalModel staged = UniversalCacheManager.tryLoadWarm(objFile, true);
        if (staged != null) {
            TLS_WARM_DATA.set(UniversalAssetCompiler.makeSentinelFromStaged(staged));
            return true;
        }
        return false;
    }

    /**
     * Called at @OnExit of PackLoads.load(File, Path).
     * Returns warm sentinel if skipped, or compiles + caches raw PackData if cold.
     */
    public static PackData onPackLoadExit(File objFile, Path root, PackData vanillaResult) {
        PackData warm = TLS_WARM_DATA.get();
        if (warm != null) {
            TLS_WARM_DATA.remove();
            return warm;
        }
        if (vanillaResult == null || !OptimizerConfig.universalCacheEnabled) {
            return vanillaResult;
        }
        return UniversalAssetCompiler.compileCold(objFile, root, vanillaResult);
    }

    public static void beginUploadFrame(long now) {
        ensureInitialized();
        onGlContextReady();
        uploadFrameStartNanos = System.nanoTime();
        uploadFrameModels = 0;
        uploadFrameBytes = 0L;
    }

    public static void endUploadFrame(long now) {
        if (uploadFrameModels > 0) {
            FrameTimeTelemetry.recordUploadNanos(System.nanoTime() - uploadFrameStartNanos);
        }
        if ((++uploadFrameSweepCounter & 31) == 0) {
            UniversalStagingCache.sweepExpired(now > 0L ? now : System.nanoTime());
        }
    }

    /**
     * Adaptive per-frame GL upload micro-budget (target-FPS & stutter-shield aware) protecting 1% Low FPS.
     */
    public static long accountUploadBytes(Object selfObj, long vanillaBytes) {
        if (!(selfObj instanceof PackData data) || !UniversalGpuUploader.isUniversalData(data)) {
            return vanillaBytes;
        }
        StagedUniversalModel staged = UniversalStagingCache.peek(data.art());
        long realBytes = (staged != null) ? Math.max(65_536L, staged.approxModelBytes()) : Math.max(65_536L, vanillaBytes);

        if (worldLoaded && uploadFrameModels > 0) {
            int tfps = OptimizerConfig.targetFps;
            long budgetNs = (tfps >= 110) ? 800_000L : (tfps >= 75) ? 1_200_000L : (tfps >= 55) ? 1_600_000L : 2_200_000L;
            long budgetB = (tfps >= 110) ? 1_048_576L : (tfps >= 75) ? 1_572_864L : (tfps >= 55) ? 2_097_152L : 3_145_728L;

            float cpuMul = HardwareProfiler.UPLOAD_BUDGET_MUL[OptimizerConfig.activeSnapshot.cpuTier];
            budgetNs = (long) (budgetNs * cpuMul);

            // Hitch shield & MAIN-bound protection
            if (FrameTimeTelemetry.isRecentStutterActive() || BottleneckGovernor.getMainThrottleLevel() > 0) {
                budgetNs = 500_000L;
                budgetB = 1_048_576L;
            }

            long elapsed = System.nanoTime() - uploadFrameStartNanos;
            if (elapsed >= budgetNs || uploadFrameBytes >= budgetB) {
                return PACK_MODELS_LOOP_LIMIT;
            }
        }
        uploadFrameModels++;
        uploadFrameBytes += realBytes;
        return realBytes;
    }

    public static int onIsoChunkTexturesUpdate(boolean in3D, int heldMiB) {
        if (!OptimizerConfig.autoReleaseIsoFboEnabled || !in3D) {
            isoIn3dStartNanos = 0L;
            isoReleasedThisStay = false;
            return heldMiB;
        }
        if (heldMiB <= 0 || isoReleasedThisStay) {
            return isoReleasedThisStay ? heldMiB : 0;
        }
        long now = System.nanoTime();
        if (isoIn3dStartNanos == 0L) {
            isoIn3dStartNanos = now;
            return heldMiB;
        }
        long delayNanos = (long) OptimizerConfig.isoFboReleaseDelaySec * 1_000_000_000L;
        if (BottleneckGovernor.isVramEmergency() || (now - isoIn3dStartNanos) >= delayNanos) {
            try {
                if (!isoReleaseLookupDone) {
                    isoReleaseLookupDone = true;
                    Class<?> isoCls = Class.forName("viewpoint.game.IsoChunkTextures");
                    mIsoRelease = isoCls.getDeclaredMethod("release");
                    mIsoRelease.setAccessible(true);
                }
                if (mIsoRelease != null) {
                    mIsoRelease.invoke(null);
                    isoReleasedThisStay = true;
                    System.out.println("[PZViewpointOptimizer] Auto-released ~" + heldMiB + " MiB idle 2D chunk FBOs (" + (BottleneckGovernor.isVramEmergency() ? "VRAM-emergency" : OptimizerConfig.isoFboReleaseDelaySec + "s") + ")");
                    return 0;
                }
            } catch (Throwable t) {
                isoReleasedThisStay = true;
            }
        }
        return heldMiB;
    }

    public static boolean putArena(PackModel model, PackData data, long budget) {
        return UniversalGpuUploader.uploadMesh(model, data, budget);
    }

    public static boolean freeArena(PackModel model) {
        return UniversalGpuUploader.freeMesh(model);
    }

    public static boolean putArt(PackModel model, PackData data, long budget) {
        return UniversalGpuUploader.uploadArt(model, data, budget);
    }

    public static boolean freeArt(PackModel model) {
        return UniversalGpuUploader.freeArt(model);
    }

    public static String patchShaderSource(String name, String src) {
        String result = src;
        if (result != null && name != null && name.endsWith("pack_model.glsl") && result.contains("| FLAG_SINGLE_SIDED")) {
            String patched = result.replace(" | FLAG_SINGLE_SIDED", "").replace("| FLAG_SINGLE_SIDED", "");
            if (loggedShaderPatch.compareAndSet(false, true)) {
                System.out.println("[PZViewpointOptimizer] Patched " + name + ": stripped FLAG_SINGLE_SIDED");
            }
            result = patched;
        } else {
            result = pz.viewpoint.optimizer.gpu.ShellQuantizer.patchFarShellVertexShader(name, result);
        }
        return pz.viewpoint.optimizer.gpu.AmdGpuGuard.patchDynamicSamplersIfAmd(name, result);
    }

    public static void onWorldEntered() {
        ensureInitialized();
        if (firstInWorldObservedMs == 0L) {
            firstInWorldObservedMs = System.currentTimeMillis();
        }
        BottleneckGovernor.onWorldEntered();
        pz.viewpoint.optimizer.hw.AdaptiveSoftHeap.onWorldLoadStart();
    }

    public static void markLuaGovernorTick() {
        lastLuaGovernorTickMs = System.currentTimeMillis();
    }

    public static void resetLifecycleForTest() {
        worldLoaded = false;
        firstInWorldObservedMs = 0L;
        lastLuaGovernorTickMs = 0L;
        lastJavaGovernorTickMs = 0L;
        worldLoadGcTriggered.set(false);
    }

    public static boolean isWorldLoaded() {
        return worldLoaded;
    }

    private static boolean isInWorldJava() {
        try {
            return zombie.characters.IsoPlayer.hasInstance()
                && zombie.iso.IsoWorld.instance != null
                && zombie.iso.IsoWorld.instance.currentCell != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void tickJavaLifecycleFallback() {
        if (!initialized) {
            return;
        }
        tickJavaLifecycleFallback(isInWorldJava(), System.currentTimeMillis(), FrameTimeTelemetry.getLatestAvgFps());
    }

    /**
     * Drives world-load SoftHeap transition, Upload Hitch-Shield, and 2s BottleneckGovernor/DRS
     * directly from Java whenever the save/server mod list omits the Lua entrypoint.
     */
    public static boolean tickJavaLifecycleFallback(boolean inWorld, long nowMs, double measuredFps) {
        if (!inWorld) {
            return false;
        }
        if (firstInWorldObservedMs == 0L) {
            firstInWorldObservedMs = nowMs;
            BottleneckGovernor.onWorldEntered();
            pz.viewpoint.optimizer.hw.AdaptiveSoftHeap.onWorldLoadStart();
        }
        if (!worldLoaded && (nowMs - firstInWorldObservedMs) >= 3_000L) {
            triggerWorldLoadGcOnce();
        }
        if ((nowMs - lastLuaGovernorTickMs) >= 3_500L && (nowMs - lastJavaGovernorTickMs) >= 2_000L) {
            lastJavaGovernorTickMs = nowMs;
            float sampleFps = (Double.isFinite(measuredFps) && measuredFps >= 5.0 && measuredFps <= 500.0)
                ? (float) measuredFps : 60.0f;
            BottleneckGovernor.onFpsSampleInternal(sampleFps, false);
            return true;
        }
        return false;
    }

    public static int guardPackRing(int vanillaRing) {
        OptimizerLiveSettings.syncFromUi();
        ModelPackController.flushPendingRebindIfNeeded();
        boolean vpPacksOn = true;
        try {
            vpPacksOn = Graphics.MODEL_PACKS.get();
        } catch (Throwable ignored) {}
        if (!OptimizerConfig.voxelModelsEnabled || !vpPacksOn) {
            return -1;
        }
        if (vanillaRing <= 0 && ModelPacks.any()) {
            return OptimizerConfig.keepModelsOnLowPreset ? OptimizerConfig.minPackRing : -1;
        }
        return vanillaRing;
    }

    public static void triggerStartupGcOnce() {
        OptimizerConfig.applyMemoryGuard();
        if (startupGcTriggered.compareAndSet(false, true)) {
            OptimizerConfig.triggerUncommitGcAsync("MainMenu");
        }
    }

    public static void triggerWorldLoadGcOnce() {
        worldLoaded = true;
        if (worldLoadGcTriggered.compareAndSet(false, true)) {
            OptimizerConfig.triggerUncommitGcAsync("PostWorldLoad");
        }
    }

    private UniversalHooks() {}
}
