package pz.viewpoint.optimizer;

import java.io.BufferedWriter;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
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
import pz.viewpoint.optimizer.packs.ModelPackController;
import zombie.ZomboidFileSystem;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.core.utils.DirectBufferAllocator;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/**
 * Thread-safe, non-blocking 1-second forensic memory, VRAM, texture, mod-pack, and FPS summary logger.
 * All disk I/O runs asynchronously on a dedicated daemon writer thread so telemetry never stutters the game.
 */
public final class MemoryTelemetry {

    private static final long MIB = 1048576L;
    private static final long INTERVAL_MS = 1000L;
    private static final int SESSION_SUMMARY_EVERY_SEC = 15;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean WRITER_STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean LOG_HEADER_QUEUED = new AtomicBoolean(false);
    private static final ArrayBlockingQueue<String> LOG_QUEUE = new ArrayBlockingQueue<>(512);
    private static final String SHUTDOWN_FLUSH_SENTINEL = new String("FLUSH");

    private static final Path TELEMETRY_LOG_PATH = Path.of(
        System.getProperty("user.home", "."),
        "Zomboid",
        "PZViewpointOptimizer_telemetry.log"
    );

    // Session peak trackers & mod/pack change cache (O(1) primitives, 0 per-frame cost)
    private static long sessMaxWsMiB = 0L;
    private static long sessMaxCmMiB = 0L;
    private static long sessMinFreePhysMiB = Long.MAX_VALUE;
    private static long sessMaxHeapUsedMiB = 0L;
    private static long sessMaxHeapCommitMiB = 0L;
    private static long sessMaxVramMiB = 0L;
    private static int bootTexCount = 0;
    private static long bootTexMiB = 0L;
    private static int sessMaxTexCount = 0;
    private static long sessMaxTexMiB = 0L;
    private static int lastModCount = -1;
    private static long lastModHash = 0L;
    private static long lastPackSig = -1L;
    private static int tickCounterSec = 0;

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

        long vramUsedMiB = -1L;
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
                    vramUsedMiB = Math.max(0, totalMiB - freeMiB);
                    vramPart = String.format("vramUsed=%d/%dM(free=%dM,evict=%d/%dM)",
                        vramUsedMiB, totalMiB, freeMiB, evCount, evKib / 1024L);
                }
            }
        } catch (Throwable ignored) {}

        updateSessionPeaks(
            privWsMiB, privCommitMiB, freePhysMiB,
            heapUsedMiB, heapCommitMiB, vramUsedMiB,
            texCount, texMemMiB
        );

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
            "[PZViewpointOptimizer][TELEMETRY][%s][%s] %s | %s | tex=%d(%dM) | arena=%dM(%dp) art=%dM(%dp) | %s | %s | %s | vramRev(%s,%s,%s) | %s | cpuOpt(poseSkip=%d,cullR=%.0f,streamM=%d,%s) | memOpt(soft=%dM,gpuMip=%d,amd=%s) | pools:[%s]",
            timeStr, safeTag, vramPart, isoPart, texCount, texMemMiB,
            arenaMiB, arenaPages, artMiB, artPages,
            UniversalGpuUploader.telemetrySummary(),
            UniversalCacheManager.telemetrySummary(),
            pz.viewpoint.optimizer.gpu.AtlasDiskCache.telemetrySummary(),
            GpuBcCompressor.telemetrySummary(),
            ShellQuantizer.telemetrySummary(),
            pz.viewpoint.optimizer.gpu.OutlineOptimizer.telemetrySummary(),
            DrsController.telemetrySummary(),
            CharacterCpuOptimizer.getPosesThinned(),
            CharacterCpuOptimizer.getAppliedCullRange(),
            BottleneckGovernor.getMainThrottleLevel(),
            pz.viewpoint.optimizer.hw.MainFramePacer.telemetrySummary(),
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

        boolean isOneSec = "1s".equals(safeTag);
        String modsLines = null;
        if (isOneSec || "Init".equals(safeTag) || "GL-Ready".equals(safeTag) || "PostWorldLoad-AFTER-GC".equals(safeTag)) {
            if (isOneSec) tickCounterSec++;
            if (!isOneSec || tickCounterSec == 1 || (tickCounterSec % 5) == 0) {
                modsLines = buildModAndPackDeltaLines(timeStr, texCount, texMemMiB);
            }
        }
        String sessionLine = null;
        if ("PostWorldLoad-AFTER-GC".equals(safeTag)
            || (isOneSec && UniversalHooks.isWorldLoaded() && (tickCounterSec % SESSION_SUMMARY_EVERY_SEC) == 0)) {
            sessionLine = buildSessionSummaryLine(timeStr);
        }
        enqueueTelemetryBlock(line1, line2, perfLines, modsLines, sessionLine);
    }

    private static void updateSessionPeaks(
            long wsMiB, long cmMiB, long freePhysMiB,
            long heapUsedMiB, long heapCommitMiB, long vramUsedMiB,
            int texCount, long texMemMiB) {
        if (wsMiB > sessMaxWsMiB) sessMaxWsMiB = wsMiB;
        if (cmMiB > sessMaxCmMiB) sessMaxCmMiB = cmMiB;
        if (freePhysMiB >= 0L && freePhysMiB < sessMinFreePhysMiB) sessMinFreePhysMiB = freePhysMiB;
        if (heapUsedMiB > sessMaxHeapUsedMiB) sessMaxHeapUsedMiB = heapUsedMiB;
        if (heapCommitMiB > sessMaxHeapCommitMiB) sessMaxHeapCommitMiB = heapCommitMiB;
        if (vramUsedMiB > sessMaxVramMiB) sessMaxVramMiB = vramUsedMiB;
        if (!UniversalHooks.isWorldLoaded() && texCount > bootTexCount) {
            bootTexCount = texCount;
            bootTexMiB = texMemMiB;
        }
        if (texCount > sessMaxTexCount) sessMaxTexCount = texCount;
        if (texMemMiB > sessMaxTexMiB) sessMaxTexMiB = texMemMiB;
    }

    private static String buildModAndPackDeltaLines(String timeStr, int texCount, long texMemMiB) {
        try {
            List<String> modIds = (ZomboidFileSystem.instance != null) ? ZomboidFileSystem.instance.getModIDs() : null;
            int modCount = (modIds != null) ? modIds.size() : -1;
            long modHash = 0L;
            if (modIds != null) {
                for (int i = 0; i < modIds.size(); i++) {
                    String id = modIds.get(i);
                    modHash = modHash * 1315423911L + (id != null ? id.hashCode() : 0);
                }
            }

            int[] packStats = ModelPackController.snapshotPackStats();
            long packSig = (((long) packStats[0]) << 48)
                ^ (((long) packStats[1]) << 32)
                ^ (((long) packStats[2]) << 16)
                ^ (long) packStats[3];

            boolean modsChanged = (modCount >= 0) && (modCount != lastModCount || modHash != lastModHash);
            boolean packsChanged = (packStats[0] > 0) && (packSig != lastPackSig);
            if (!modsChanged && !packsChanged) {
                return null;
            }

            lastPackSig = packSig;
            StringBuilder out = new StringBuilder(512);
            out.append("[PZViewpointOptimizer][MODS][").append(timeStr).append("] active=")
               .append(modCount >= 0 ? modCount : lastModCount)
               .append(" | vpPacks=").append(packStats[1]).append('/').append(packStats[0])
               .append("(models=").append(packStats[3]).append('/').append(packStats[2]).append(')')
               .append(" | bootTex=").append(bootTexCount).append('(').append(bootTexMiB).append("M)")
               .append(" liveTex=").append(texCount).append('(').append(texMemMiB).append("M)\n");

            if (modsChanged && modIds != null) {
                lastModCount = modCount;
                lastModHash = modHash;
                out.append("[PZViewpointOptimizer][MODS-LIST][").append(timeStr).append("] ");
                for (int i = 0; i < modIds.size(); i++) {
                    if (i > 0) out.append(", ");
                    out.append(modIds.get(i));
                }
                out.append('\n');
            }
            return out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String buildSessionSummaryLine(String timeStr) {
        int[] packStats = ModelPackController.snapshotPackStats();
        long freeMin = (sessMinFreePhysMiB == Long.MAX_VALUE) ? -1L : sessMinFreePhysMiB;
        int mods = Math.max(0, lastModCount);
        return String.format(
            Locale.ROOT,
            "[PZViewpointOptimizer][SESSION][%s] mods=%d vpPacks=%d/%d(models=%d/%d) | %s | memPeaks(ws=%dM,cm=%dM,freeMin=%dM,heap=%d/%dM) | gfxPeaks(vram=%dM,bootTex=%d/%dM,texMax=%d/%dM) | vramSaved(%s,%s,%s,%s,%s,gpuMip=%d)",
            timeStr,
            mods, packStats[1], packStats[0], packStats[3], packStats[2],
            FrameTimeTelemetry.formatSessionPerfSummary(),
            sessMaxWsMiB, sessMaxCmMiB, freeMin, sessMaxHeapUsedMiB, sessMaxHeapCommitMiB,
            sessMaxVramMiB, bootTexCount, bootTexMiB, sessMaxTexCount, sessMaxTexMiB,
            GpuBcCompressor.telemetrySummary(), ShellQuantizer.telemetrySummary(),
            pz.viewpoint.optimizer.gpu.AtlasDiskCache.telemetrySummary(),
            pz.viewpoint.optimizer.gpu.OutlineOptimizer.telemetrySummary(),
            pz.viewpoint.optimizer.hw.MainFramePacer.telemetrySummary(),
            GpuBcCompressor.getGpuMipsGenerated()
        );
    }

    private static void ensureAsyncWriterStarted() {
        if (!WRITER_STARTED.compareAndSet(false, true)) {
            return;
        }
        Thread writer = new Thread(() -> {
            BufferedWriter bw = null;
            boolean headerWritten = false;
            try {
                while (true) {
                    String first = LOG_QUEUE.poll(1, TimeUnit.SECONDS);
                    if (first == null) {
                        if (bw != null) {
                            try { bw.flush(); } catch (Throwable ignored) {}
                        }
                        continue;
                    }
                    if (bw == null) {
                        Path parent = TELEMETRY_LOG_PATH.getParent();
                        if (parent != null) Files.createDirectories(parent);
                        bw = Files.newBufferedWriter(
                            TELEMETRY_LOG_PATH,
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE
                        );
                        headerWritten = true;
                    }
                    if (first != SHUTDOWN_FLUSH_SENTINEL) {
                        bw.write(first);
                    }
                    String next;
                    while ((next = LOG_QUEUE.poll()) != null) {
                        if (next != SHUTDOWN_FLUSH_SENTINEL) {
                            bw.write(next);
                        }
                    }
                    bw.flush();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
            } finally {
                if (bw != null && headerWritten) {
                    try { bw.flush(); bw.close(); } catch (Throwable ignored) {}
                }
            }
        }, "PZViewpointOptimizer-LogWriter");
        writer.setDaemon(true);
        writer.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                if (LOG_HEADER_QUEUED.get()) {
                    LOG_QUEUE.offer(buildSessionSummaryLine(LocalTime.now().format(TIME_FMT)) + "\n");
                    LOG_QUEUE.offer(SHUTDOWN_FLUSH_SENTINEL);
                    for (int i = 0; i < 40 && !LOG_QUEUE.isEmpty(); i++) {
                        Thread.sleep(5L);
                    }
                    Thread.sleep(10L);
                }
            } catch (Throwable ignored) {}
        }, "PZViewpointOptimizer-TelemetryFlush"));
    }

    private static void enqueueTelemetryBlock(
            String line1, String line2, String[] perfLines, String modsLines, String sessionLine) {
        ensureAsyncWriterStarted();
        StringBuilder sb = new StringBuilder(1024);
        if (LOG_HEADER_QUEUED.compareAndSet(false, true)) {
            sb.append("=== PZViewpointOptimizer v4.2.0 Universal Forensic Telemetry (")
              .append(LocalTime.now().format(TIME_FMT))
              .append(") ===\n")
              .append("[HW] ").append(OptimizerConfig.activeSnapshot.summary())
              .append(" fmt=").append(GlBackend.formatName(OptimizerConfig.getEffectiveTexFormat()))
              .append(" dsa=").append(GlBackend.initialized ? Boolean.toString(GlBackend.dsaSupported) : "pending").append('\n')
              .append(buildJvmTelemetryLine()).append('\n');
        }
        if (modsLines != null && !modsLines.isEmpty()) sb.append(modsLines);
        sb.append(line1).append('\n').append(line2).append('\n');
        if (perfLines != null) for (String pl : perfLines) sb.append(pl).append('\n');
        if (sessionLine != null && !sessionLine.isEmpty()) sb.append(sessionLine).append('\n');
        LOG_QUEUE.offer(sb.toString());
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
