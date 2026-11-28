package pz.viewpoint.optimizer;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;
import pz.viewpoint.optimizer.cache.UniversalCacheManager;
import pz.viewpoint.optimizer.cpu.CharacterCpuOptimizer;
import pz.viewpoint.optimizer.gpu.DrsController;
import pz.viewpoint.optimizer.gpu.GlBackend;
import pz.viewpoint.optimizer.gpu.GpuBcCompressor;
import pz.viewpoint.optimizer.gpu.ShellQuantizer;
import pz.viewpoint.optimizer.gpu.UniversalGpuUploader;
import pz.viewpoint.optimizer.hw.AdaptiveSoftHeap;
import pz.viewpoint.optimizer.hw.BottleneckGovernor;
import pz.viewpoint.optimizer.hw.HardwareProfiler;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.core.utils.DirectBufferAllocator;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/**
 * Thread-safe 1-second forensic memory, VRAM, universal cache, hardware-axis & frame-time logger.
 */
public final class MemoryTelemetry {

    private static final long MIB = 1048576L;
    private static final long INTERVAL_MS = 1000L;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile boolean logFileInitialized = false;
    private static final Path TELEMETRY_LOG_PATH = Path.of(
        System.getProperty("user.home", "."),
        "Zomboid",
        "PZViewpointOptimizer_telemetry.log"
    );

    private static volatile boolean reflectionReady = false;
    private static Method mWinMemProcess;
    private static Field fVidAvailable, fVidFreeKib, fVidTotalKib, fVidCount, fVidEvictedKib;
    private static Field fPoolAll, fPoolName;
    private static Method mPoolUsed, mPoolCap;
    private static Method mPackArenaBytes, mPackArenaPages;
    private static Method mPackArtBytes, mPackArtPages;
    private static Method mIsoHeldMiB;
    private static Field fIsoToggleOn;
    private static Method mToggleGet;

    public static void start() {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(INTERVAL_MS);
                    UniversalHooks.tickJavaLifecycleFallback();
                    logSnapshot("1s");
                    BottleneckGovernor.checkRamPressure();
                } catch (InterruptedException ie) {
                    return;
                } catch (Throwable ignored) {}
            }
        }, "PZViewpointOptimizer-Telemetry");
        t.setDaemon(true);
        t.start();
    }

    private static void ensureReflection() {
        if (reflectionReady) return;
        synchronized (MemoryTelemetry.class) {
            if (reflectionReady) return;
            try {
                Class<?> winCls = Class.forName("viewpoint.platform.WindowsMemory");
                mWinMemProcess = winCls.getDeclaredMethod("process");
                mWinMemProcess.setAccessible(true);
            } catch (Throwable ignored) {}

            try {
                Class<?> vidCls = Class.forName("viewpoint.platform.VideoMemory");
                fVidAvailable = vidCls.getDeclaredField("available");
                fVidAvailable.setAccessible(true);
                fVidFreeKib = vidCls.getDeclaredField("freeKib");
                fVidFreeKib.setAccessible(true);
                fVidTotalKib = vidCls.getDeclaredField("totalKib");
                fVidTotalKib.setAccessible(true);
                fVidCount = vidCls.getDeclaredField("count");
                fVidCount.setAccessible(true);
                fVidEvictedKib = vidCls.getDeclaredField("evictedKib");
                fVidEvictedKib.setAccessible(true);
            } catch (Throwable ignored) {}

            try {
                Class<?> poolCls = Class.forName("viewpoint.platform.Pool");
                fPoolAll = poolCls.getDeclaredField("ALL");
                fPoolAll.setAccessible(true);
                fPoolName = poolCls.getDeclaredField("name");
                fPoolName.setAccessible(true);
                mPoolUsed = poolCls.getDeclaredMethod("used");
                mPoolUsed.setAccessible(true);
                mPoolCap = poolCls.getDeclaredMethod("cap");
                mPoolCap.setAccessible(true);
            } catch (Throwable ignored) {}

            try {
                Class<?> paCls = Class.forName("viewpoint.render.PackArena");
                mPackArenaBytes = paCls.getDeclaredMethod("bytes");
                mPackArenaBytes.setAccessible(true);
                mPackArenaPages = paCls.getDeclaredMethod("pages");
                mPackArenaPages.setAccessible(true);
            } catch (Throwable ignored) {}

            try {
                Class<?> partCls = Class.forName("viewpoint.render.PackArt");
                mPackArtBytes = partCls.getDeclaredMethod("bytes");
                mPackArtBytes.setAccessible(true);
                mPackArtPages = partCls.getDeclaredMethod("pages");
                mPackArtPages.setAccessible(true);
            } catch (Throwable ignored) {}

            try {
                Class<?> isoCls = Class.forName("viewpoint.game.IsoChunkTextures");
                mIsoHeldMiB = isoCls.getDeclaredMethod("heldMiB");
                mIsoHeldMiB.setAccessible(true);
                fIsoToggleOn = isoCls.getDeclaredField("ON");
                fIsoToggleOn.setAccessible(true);
                mToggleGet = fIsoToggleOn.getType().getDeclaredMethod("get");
                mToggleGet.setAccessible(true);
            } catch (Throwable ignored) {}

            reflectionReady = true;
        }
    }

    public static synchronized void logSnapshot(String tag) {
        ensureReflection();
        String timeStr = LocalTime.now().format(TIME_FMT);
        String safeTag = (tag != null && !tag.isEmpty()) ? tag : "1s";

        long privWsMiB = -1L, privCommitMiB = -1L;
        try {
            if (mWinMemProcess != null) {
                long[] proc = (long[]) mWinMemProcess.invoke(null);
                if (proc != null && proc.length >= 2) {
                    privWsMiB = proc[0];
                    privCommitMiB = proc[1];
                }
            }
        } catch (Throwable ignored) {}

        long freePhysMiB = -1L, freeCommitMiB = -1L, vmCommitMiB = -1L;
        try {
            com.sun.management.OperatingSystemMXBean osBean =
                (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            vmCommitMiB = osBean.getCommittedVirtualMemorySize() / MIB;
            freePhysMiB = osBean.getFreeMemorySize() / MIB;
            freeCommitMiB = osBean.getFreeSwapSpaceSize() / MIB;
        } catch (Throwable ignored) {}
        if (privCommitMiB < 0L) privCommitMiB = vmCommitMiB;

        long heapUsedMiB = 0L, heapCommitMiB = 0L, heapMaxMiB = 0L;
        try {
            MemoryUsage hu = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            heapUsedMiB = hu.getUsed() / MIB;
            heapCommitMiB = hu.getCommitted() / MIB;
            heapMaxMiB = hu.getMax() / MIB;
        } catch (Throwable ignored) {}

        long softMaxMiB = -1L;
        try {
            com.sun.management.HotSpotDiagnosticMXBean diag =
                ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            if (diag != null) {
                softMaxMiB = Long.parseLong(diag.getVMOption("SoftMaxHeapSize").getValue()) / MIB;
            }
        } catch (Throwable ignored) {}

        long directUsedMiB = 0L;
        try {
            for (BufferPoolMXBean bp : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
                if ("direct".equals(bp.getName())) {
                    directUsedMiB = bp.getMemoryUsed() / MIB;
                    break;
                }
            }
        } catch (Throwable ignored) {}

        long imgBufMiB = 0L;
        try { imgBufMiB = DirectBufferAllocator.getBytesAllocated() / MIB; } catch (Throwable ignored) {}

        int texCount = 0;
        long texMemMiB = 0L;
        try {
            texCount = Texture.totalTextureID;
            texMemMiB = (long) TextureID.totalMemUsed / MIB;
        } catch (Throwable ignored) {}

        String vramPart = "vram=N/A";
        try {
            if (fVidAvailable != null && Boolean.TRUE.equals(fVidAvailable.get(null))) {
                int totalKib = fVidTotalKib.getInt(null);
                int freeKib = fVidFreeKib.getInt(null);
                int evCount = fVidCount.getInt(null);
                long evKib = fVidEvictedKib.getLong(null);
                if (totalKib > 0) {
                    int totalMiB = totalKib / 1024;
                    int freeMiB = freeKib / 1024;
                    vramPart = String.format("vramUsed=%d/%dM(free=%dM,evict=%d/%dM)",
                        Math.max(0, totalMiB - freeMiB), totalMiB, freeMiB, evCount, evKib / 1024L);
                }
            }
        } catch (Throwable ignored) {}

        String isoPart = "isoFbo=N/A";
        try {
            if (FBORenderChunkManager.instance != null && mIsoHeldMiB != null && fIsoToggleOn != null && mToggleGet != null) {
                int isoMiB = (int) mIsoHeldMiB.invoke(null);
                boolean relOn = (boolean) mToggleGet.invoke(fIsoToggleOn.get(null));
                isoPart = String.format("isoFbo=%dM(vp=%s,auto=%s/%ds)",
                    isoMiB, relOn, OptimizerConfig.autoReleaseIsoFboEnabled, OptimizerConfig.isoFboReleaseDelaySec);
            }
        } catch (Throwable ignored) {}

        long arenaMiB = 0L, artMiB = 0L;
        int arenaPages = 0, artPages = 0;
        try {
            if (mPackArenaBytes != null) arenaMiB = ((long) mPackArenaBytes.invoke(null)) / MIB;
            if (mPackArenaPages != null) arenaPages = (int) mPackArenaPages.invoke(null);
        } catch (Throwable ignored) {}
        try {
            if (mPackArtBytes != null) artMiB = ((long) mPackArtBytes.invoke(null)) / MIB;
            if (mPackArtPages != null) artPages = (int) mPackArtPages.invoke(null);
        } catch (Throwable ignored) {}

        StringBuilder poolsSb = new StringBuilder();
        try {
            if (fPoolAll != null) {
                Object allPools = fPoolAll.get(null);
                int len = Array.getLength(allPools);
                for (int i = 0; i < len; i++) {
                    Object pool = Array.get(allPools, i);
                    long used = (long) mPoolUsed.invoke(pool);
                    if (used >= MIB) {
                        String name = ((String) fPoolName.get(pool)).replace(' ', '_');
                        long cap = (long) mPoolCap.invoke(pool);
                        if (poolsSb.length() > 0) poolsSb.append(' ');
                        poolsSb.append(name).append('=').append(used / MIB).append('/').append(cap / MIB).append('M');
                    }
                }
            }
        } catch (Throwable ignored) {}

        String line1 = String.format(
            "[PZViewpointOptimizer][TELEMETRY][%s][%s] osWS=%dM commit=%dM(freePhys=%dM,commitLeft=%dM) | heap=%d/%dM(max=%dM,soft=%dM) direct=%dM imgBuf=%dM | %s",
            timeStr, safeTag, privWsMiB, privCommitMiB, freePhysMiB, freeCommitMiB,
            heapUsedMiB, heapCommitMiB, heapMaxMiB, softMaxMiB, directUsedMiB, imgBufMiB,
            BottleneckGovernor.telemetrySummary()
        );
        String line2 = String.format(
            "[PZViewpointOptimizer][TELEMETRY][%s][%s] %s | %s | tex=%d(%dM) | arena=%dM(%dp) art=%dM(%dp) | %s | %s | vramRev(%s,%s) | %s | cpuOpt(poseSkip=%d,cullR=%.0f,streamM=%d) | memOpt(soft=%dM,gpuMip=%d,amd=%s) | pools:[%s]",
            timeStr, safeTag, vramPart, isoPart, texCount, texMemMiB,
            arenaMiB, arenaPages, artMiB, artPages,
            UniversalGpuUploader.telemetrySummary(),
            UniversalCacheManager.telemetrySummary(),
            GpuBcCompressor.telemetrySummary(),
            ShellQuantizer.telemetrySummary(),
            DrsController.telemetrySummary(),
            CharacterCpuOptimizer.getPosesThinned(),
            CharacterCpuOptimizer.getAppliedCullRange(),
            BottleneckGovernor.getMainThrottleLevel(),
            AdaptiveSoftHeap.getAppliedSoftHeapMiB(),
            GpuBcCompressor.getGpuMipsGenerated(),
            GlBackend.isAmdGpu() ? "Y" : "N",
            poolsSb.length() > 0 ? poolsSb.toString() : "none"
        );

        System.out.println(line1);
        System.out.println(line2);

        String[] perfLines = "1s".equals(safeTag) ? FrameTimeTelemetry.drainAndFormatLines(timeStr, safeTag) : null;
        if (perfLines != null) {
            for (String pl : perfLines) {
                System.out.println(pl);
            }
        }
        writeToTelemetryFile(line1, line2, perfLines);
    }

    private static void writeToTelemetryFile(String line1, String line2, String[] perfLines) {
        try {
            Path parent = TELEMETRY_LOG_PATH.getParent();
            if (parent != null) Files.createDirectories(parent);
            StringBuilder sb = new StringBuilder(1024);
            if (!logFileInitialized) {
                logFileInitialized = true;
                sb.append("=== PZViewpointOptimizer v4.1.3 Universal Forensic Telemetry (")
                  .append(LocalTime.now().format(TIME_FMT))
                  .append(") ===\n")
                  .append("[HW] ").append(OptimizerConfig.activeSnapshot.summary())
                  .append(" fmt=").append(GlBackend.formatName(OptimizerConfig.getEffectiveTexFormat()))
                  .append(" dsa=").append(GlBackend.initialized ? Boolean.toString(GlBackend.dsaSupported) : "pending").append('\n')
                  .append(buildJvmTelemetryLine()).append('\n');
                sb.append(line1).append('\n').append(line2).append('\n');
                if (perfLines != null) for (String pl : perfLines) sb.append(pl).append('\n');
                Files.writeString(
                    TELEMETRY_LOG_PATH, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE
                );
            } else {
                sb.append(line1).append('\n').append(line2).append('\n');
                if (perfLines != null) for (String pl : perfLines) sb.append(pl).append('\n');
                Files.writeString(
                    TELEMETRY_LOG_PATH, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE
                );
            }
        } catch (Throwable ignored) {}
    }

    private static String buildJvmTelemetryLine() {
        StringBuilder gcs = new StringBuilder();
        try {
            for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (gcs.length() > 0) gcs.append(',');
                gcs.append(gc.getName());
            }
        } catch (Throwable ignored) {}
        StringBuilder flags = new StringBuilder();
        try {
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (arg.startsWith("-Xm")
                    || arg.contains("GC")
                    || arg.contains("Shenandoah")
                    || arg.contains("SoftMaxHeap")
                    || arg.contains("PreTouch")
                    || arg.equals("-XX:+UnlockExperimentalVMOptions")) {
                    if (flags.length() > 0) flags.append(' ');
                    flags.append(arg);
                }
            }
        } catch (Throwable ignored) {}
        return "[JVM] gc=[" + (gcs.length() > 0 ? gcs : "unknown") + "] flags=[" + (flags.length() > 0 ? flags : "none") + "]";
    }

    private MemoryTelemetry() {}
}
