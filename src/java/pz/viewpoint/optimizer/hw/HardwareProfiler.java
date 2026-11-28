package pz.viewpoint.optimizer.hw;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import pz.viewpoint.optimizer.gpu.GlBackend;

/**
 * 4-Axis Independent Hardware Capability Profiler (Memory, VRAM, Resolution-Normalized GPU, CPU).
 * Scores each hardware axis on a 0..4 scale (POTATO, LOW, BALANCED, HIGH, ULTRA) so asymmetric PCs
 * (e.g. 32 GB RAM + 4 GB laptop GPU, or 16 GB RAM + 12 GB 1440p GPU) never waste capacity or OOM.
 */
public final class HardwareProfiler {

    public static final int TIER_POTATO = 0;
    public static final int TIER_LOW = 1;
    public static final int TIER_BALANCED = 2;
    public static final int TIER_HIGH = 3;
    public static final int TIER_ULTRA = 4;

    private static final String[] TIER_NAMES = { "POTATO", "LOW", "BAL", "HIGH", "ULTRA" };

    // Axis 1: memTier (0..4) tables
    public static final int[] SHELL_POOL_MIB      = { 96,   128,  256,  0,    0    }; // 0 = Viewpoint unlimited
    public static final int[] FLOOR_POOL_MIB      = { 64,   96,   160,  0,    0    };
    public static final int[] CORPSE_POOL_MIB     = { 96,   128,  192,  0,    0    };
    public static final int[] MODEL_MESH_POOL_MIB = { 96,   128,  192,  0,    0    };
    public static final int[] STAGING_MB          = { 16,   32,   64,   128,  192  };
    public static final int[] DISK_CACHE_QUOTA_MB = { 384,  512,  1024, 1536, 2048 };
    public static final long[] WATCHDOG_HEAP_MIB  = { 2048, 2600, 3400, 4600, 6144 };
    public static final long[] WATCHDOG_DELTA_MIB = { 768,  1024, 1536, 2304, 3072 };
    public static final long[] WATCHDOG_PHYS_MIB  = { 1500, 2200, 3000, 4000, 5500 };

    // v4.1 Dynamic SoftMaxHeapSize & Off-Heap Viewpoint Pool caps (Axis 1: memTier 0..4)
    public static final int[] BOOT_SOFT_HEAP_MIB     = { 2048, 2560, 3072, 4096, 5120 };
    public static final int[] SOFT_HEAP_HEADROOM_MIB = { 512,  640,  768,  1024, 1280 };
    public static final int[] SOFT_HEAP_FLOOR_MIB    = { 2048, 2560, 3072, 3584, 4096 };
    public static final int[] SOFT_HEAP_CEIL_MIB     = { 3584, 4608, 6144, 8192, 10240 };
    public static final int[] CPU_POOL_MIB           = { 96,   128,  192,  256,  320  };
    public static final int[] FAR_POOL_MIB           = { 64,   96,   128,  192,  192  };
    public static final int[] RELIEF_POOL_MIB        = { 64,   96,   128,  192,  192  };
    public static final int[] TEXPACK_POOL_MIB       = { 96,   128,  192,  256,  256  };

    // Axis 2: vramTier (0..4) tables (v4.2: raised HIGH/ULTRA WALLS pool to 224-256M)
    public static final int[] PACKS_POOL_MIB      = { 192,  320,  512,  768,  1024 };
    public static final int[] WALLS_POOL_MIB      = { 64,   112,  160,  224,  256  };
    public static final int[] MAX_TEX_DIM         = { 512,  1024, 2016, 2016, 2016 };
    public static final int[] ISO_FBO_DELAY_SEC   = { 5,    8,    10,   12,   15   };
    public static final int[] VRAM_FREE_FLOOR_MIB = { 450,  650,  850,  1100, 1500 };

    // Axis 3: gpuTier (0..4) tables
    public static final float[] BASE_LOD0_DIST    = { 8.0f,  10.0f, 13.0f, 16.0f, 22.0f };
    public static final float[] MIN_LOD0_DIST     = { 5.0f,  6.0f,  8.0f,  10.0f, 12.0f };
    public static final float[] BASE_LOD1_DIST    = { 16.0f, 22.0f, 28.0f, 38.0f, 48.0f };
    public static final float[] MIN_LOD1_DIST     = { 10.0f, 14.0f, 18.0f, 24.0f, 28.0f };
    public static final float[] BASE_SHADOW_DIST  = { 14.0f, 18.0f, 26.0f, 36.0f, 48.0f };
    public static final float[] MIN_SHADOW_DIST   = { 8.0f,  10.0f, 14.0f, 18.0f, 22.0f };
    public static final float[] BASE_SHADOW_SIZE  = { 0.85f, 0.65f, 0.45f, 0.28f, 0.20f };
    public static final float[] MAX_SHADOW_SIZE   = { 1.30f, 1.10f, 0.90f, 0.70f, 0.60f };
    public static final float[] BASE_SUBPIXEL     = { 0.018f,0.014f,0.011f,0.008f,0.006f };
    public static final float[] MAX_SUBPIXEL      = { 0.028f,0.022f,0.018f,0.015f,0.013f };
    public static final int[]   BASE_PACK_RING    = { 2,     3,     4,     5,     6     };

    // Axis 4: cpuTier (0..4) tables
    public static final int[]   WORKER_THREADS    = { 2,    3,    4,    6,    8     };
    public static final int[]   MAX_IN_FLIGHT     = { 12,   16,   24,   32,   48    };
    public static final float[] UPLOAD_BUDGET_MUL = { 0.80f,0.90f,1.00f,1.15f,1.25f };

    public static final class HardwareSnapshot {
        public final long ramMiB;
        public final long heapMaxMiB;
        public final long vramMiB;
        public final int cpuThreads;
        public final String gpuName;
        public final int screenW;
        public final int screenH;
        public final int targetFps;
        public final boolean integrated;
        public final double rawGpuScore;
        public final double effectiveGpuScore;
        public final int memTier;
        public final int vramTier;
        public final int gpuTier;
        public final int cpuTier;

        public HardwareSnapshot(
            long ramMiB, long heapMaxMiB, long vramMiB, int cpuThreads,
            String gpuName, int screenW, int screenH, int targetFps,
            boolean integrated, double rawGpuScore, double effectiveGpuScore,
            int memTier, int vramTier, int gpuTier, int cpuTier
        ) {
            this.ramMiB = ramMiB;
            this.heapMaxMiB = heapMaxMiB;
            this.vramMiB = vramMiB;
            this.cpuThreads = cpuThreads;
            this.gpuName = gpuName;
            this.screenW = screenW;
            this.screenH = screenH;
            this.targetFps = targetFps;
            this.integrated = integrated;
            this.rawGpuScore = rawGpuScore;
            this.effectiveGpuScore = effectiveGpuScore;
            this.memTier = clampTier(memTier);
            this.vramTier = clampTier(vramTier);
            this.gpuTier = clampTier(gpuTier);
            this.cpuTier = clampTier(cpuTier);
        }

        public HardwareSnapshot withUniformTier(int uniformTier) {
            int t = clampTier(uniformTier);
            return new HardwareSnapshot(
                ramMiB, heapMaxMiB, vramMiB, cpuThreads, gpuName, screenW, screenH, targetFps,
                integrated, rawGpuScore, effectiveGpuScore, t, t, t, t
            );
        }

        public String summary() {
            return String.format(
                Locale.ROOT,
                "RAM=%dM(%s) VRAM=%dM(%s) GPU=%s@%dx%d/%dfps(raw=%.2f,eff=%.2f,%s) CPU=%dT(%s)",
                ramMiB, tierName(memTier),
                vramMiB, tierName(vramTier),
                gpuName, screenW, screenH, targetFps, rawGpuScore, effectiveGpuScore, tierName(gpuTier),
                cpuThreads, tierName(cpuTier)
            );
        }

        public String compactAxes() {
            return String.format(
                Locale.ROOT,
                "mem=%d/%s vram=%d/%s gpu=%d/%s cpu=%d/%s eff=%.2f",
                memTier, tierName(memTier),
                vramTier, tierName(vramTier),
                gpuTier, tierName(gpuTier),
                cpuTier, tierName(cpuTier),
                effectiveGpuScore
            );
        }
    }

    private static volatile HardwareSnapshot latestSnapshot = evaluate(
        16384L, 6144L, 8192L, 8, "Unknown", 1920, 1080, 60
    );

    // Cached reflection for Viewpoint GpuScore
    private static volatile boolean vpScoreLookedUp = false;
    private static Method mGpuScoreOf;
    private static Method mGpuScoreIntegrated;

    private static void ensureGpuScoreReflection() {
        if (vpScoreLookedUp) return;
        vpScoreLookedUp = true;
        try {
            Class<?> cls = Class.forName("viewpoint.platform.GpuScore");
            mGpuScoreOf = cls.getDeclaredMethod("of", String.class);
            mGpuScoreOf.setAccessible(true);
            mGpuScoreIntegrated = cls.getDeclaredMethod("integrated", String.class);
            mGpuScoreIntegrated.setAccessible(true);
        } catch (Throwable ignored) {}
    }

    public static HardwareSnapshot getLatest() {
        return latestSnapshot;
    }

    public static String tierName(int tier) {
        return TIER_NAMES[clampTier(tier)];
    }

    public static int clampTier(int tier) {
        return Math.max(TIER_POTATO, Math.min(TIER_ULTRA, tier));
    }

    public static boolean detectIntegrated(String gpuName) {
        ensureGpuScoreReflection();
        if (mGpuScoreIntegrated != null && gpuName != null) {
            try {
                return (boolean) mGpuScoreIntegrated.invoke(null, gpuName);
            } catch (Throwable ignored) {}
        }
        String up = (gpuName == null) ? "" : gpuName.toUpperCase(Locale.ROOT);
        boolean intelIgpu = up.contains("INTEL") && !up.contains("ARC");
        boolean amdApu = up.contains("RADEON") && !up.contains("RX")
            && (up.contains("GRAPHICS") || up.contains("VEGA") || up.matches(".*\\b\\d{3}M\\b.*"));
        return intelIgpu || amdApu;
    }

    public static double computeRawGpuScore(String gpuName, long vramMiB, boolean integrated) {
        ensureGpuScoreReflection();
        double score = Double.NaN;
        if (mGpuScoreOf != null && gpuName != null) {
            try {
                score = (double) mGpuScoreOf.invoke(null, gpuName);
            } catch (Throwable ignored) {}
        }
        if (Double.isFinite(score) && score > 0.0) {
            return score;
        }
        // Clean fallback for unknown/unlisted GPUs
        if (integrated) {
            return 0.15;
        }
        if (vramMiB >= 14500L) return 1.90;
        if (vramMiB >= 10000L) return 1.45;
        if (vramMiB >= 7500L)  return 1.00;
        if (vramMiB >= 5500L)  return 0.65;
        if (vramMiB >= 3500L)  return 0.40;
        return 0.25;
    }

    /**
     * Pure deterministic 4-axis hardware evaluator (used both at runtime and in unit tests).
     */
    public static HardwareSnapshot evaluate(
        long ramMiB,
        long heapMaxMiB,
        long vramMiB,
        int cpuThreads,
        String gpuName,
        int screenW,
        int screenH,
        int targetFps
    ) {
        String safeName = (gpuName != null && !gpuName.isEmpty()) ? gpuName.replaceAll("/.*", "").trim() : "Unknown";
        int w = Math.max(640, screenW);
        int h = Math.max(480, screenH);
        int fps = Math.max(30, targetFps);
        int threads = Math.max(2, cpuThreads);

        boolean integrated = detectIntegrated(safeName);
        double rawScore = computeRawGpuScore(safeName, vramMiB, integrated);

        // Axis 1: System RAM + JVM Heap + iGPU shared-RAM safety
        int memTier;
        if (ramMiB <= 10_500L || (heapMaxMiB > 0L && heapMaxMiB <= 4_096L) || (integrated && ramMiB <= 16_500L)) {
            memTier = TIER_POTATO;
        } else if (ramMiB <= 14_500L || (heapMaxMiB > 0L && heapMaxMiB <= 6_144L)) {
            memTier = TIER_LOW;
        } else if (ramMiB <= 22_500L) {
            memTier = TIER_BALANCED;
        } else if (ramMiB <= 36_864L) {
            memTier = TIER_HIGH;
        } else {
            memTier = TIER_ULTRA;
        }

        // Axis 2: VRAM tier
        int vramTier;
        if (integrated || (vramMiB > 0L && vramMiB <= 4_600L)) {
            vramTier = TIER_POTATO;
        } else if (vramMiB > 0L && vramMiB <= 6_600L) {
            vramTier = TIER_LOW;
        } else if (vramMiB == 0L || vramMiB <= 9_600L) {
            vramTier = TIER_BALANCED;
        } else if (vramMiB <= 14_800L) {
            vramTier = TIER_HIGH;
        } else {
            vramTier = TIER_ULTRA;
        }

        // Axis 3: Resolution & Target-FPS normalized effective GPU score
        double pixelScale = Math.max(0.5, ((double) w * h) / (1920.0 * 1080.0));
        double fpsScale = Math.max(0.75, fps / 60.0);
        double effectiveGpu = rawScore / (Math.pow(pixelScale, 0.75) * Math.pow(fpsScale, 0.55));
        int gpuTier;
        if (effectiveGpu < 0.35) {
            gpuTier = TIER_POTATO;
        } else if (effectiveGpu < 0.65) {
            gpuTier = TIER_LOW;
        } else if (effectiveGpu < 1.15) {
            gpuTier = TIER_BALANCED;
        } else if (effectiveGpu < 1.85) {
            gpuTier = TIER_HIGH;
        } else {
            gpuTier = TIER_ULTRA;
        }

        // Axis 4: Logical CPU cores/threads
        int cpuTier;
        if (threads <= 4) {
            cpuTier = TIER_POTATO;
        } else if (threads <= 6) {
            cpuTier = TIER_LOW;
        } else if (threads <= 8) {
            cpuTier = TIER_BALANCED;
        } else if (threads <= 14) {
            cpuTier = TIER_HIGH;
        } else {
            cpuTier = TIER_ULTRA;
        }

        return new HardwareSnapshot(
            ramMiB, heapMaxMiB, vramMiB, threads, safeName, w, h, fps,
            integrated, rawScore, effectiveGpu, memTier, vramTier, gpuTier, cpuTier
        );
    }

    public static HardwareSnapshot probeEarly(int targetFps) {
        long ramMiB = readTotalPhysicalMemoryMiB();
        long heapMaxMiB = Math.max(1024L, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax() >> 20);
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());

        long vramMiB = 0L;
        String gpuName = "Unknown";
        Object[] oshi = readOshiBestGpu();
        if (oshi != null) {
            gpuName = (String) oshi[0];
            vramMiB = (long) oshi[1];
        }
        int[] res = readScreenDimensions();
        latestSnapshot = evaluate(ramMiB, heapMaxMiB, vramMiB, threads, gpuName, res[0], res[1], targetFps);
        return latestSnapshot;
    }

    public static HardwareSnapshot probeOnGlReady(int targetFps) {
        GlBackend.probeOnGlThread();

        long ramMiB = readTotalPhysicalMemoryMiB();
        long heapMaxMiB = Math.max(1024L, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax() >> 20);
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());

        String gpuName = (!"Unknown".equals(GlBackend.glRenderer)) ? GlBackend.glRenderer : latestSnapshot.gpuName;
        long vramMiB = GlBackend.queryDriverTotalVramMiB();
        if (vramMiB <= 0L) {
            Object[] oshi = readOshiBestGpu();
            if (oshi != null && (long) oshi[1] > 0L) {
                vramMiB = (long) oshi[1];
            } else {
                vramMiB = latestSnapshot.vramMiB;
            }
        }
        int[] res = readScreenDimensions();
        latestSnapshot = evaluate(ramMiB, heapMaxMiB, vramMiB, threads, gpuName, res[0], res[1], targetFps);
        return latestSnapshot;
    }

    public static long readTotalPhysicalMemoryMiB() {
        try {
            com.sun.management.OperatingSystemMXBean osBean =
                (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            long bytes = osBean.getTotalMemorySize();
            if (bytes > 0L) {
                return bytes >> 20;
            }
        } catch (Throwable ignored) {}
        return 16_384L;
    }

    private static Object[] readOshiBestGpu() {
        try {
            Class<?> gmCls = Class.forName("viewpoint.platform.GraphicsMemory");
            Field fCards = gmCls.getDeclaredField("cards");
            fCards.setAccessible(true);
            Object cardsObj = fCards.get(null);
            if (cardsObj instanceof List<?> list && !list.isEmpty()) {
                long bestBytes = 0L;
                String bestName = null;
                for (Object card : list) {
                    Method mName = card.getClass().getDeclaredMethod("name");
                    Method mBytes = card.getClass().getDeclaredMethod("bytes");
                    mName.setAccessible(true);
                    mBytes.setAccessible(true);
                    long bytes = (long) mBytes.invoke(card);
                    String name = (String) mName.invoke(card);
                    if (bytes > bestBytes) {
                        bestBytes = bytes;
                        bestName = name;
                    }
                }
                if (bestBytes > 0L || bestName != null) {
                    return new Object[] { bestName != null ? bestName : "Unknown", bestBytes >> 20 };
                }
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> vmCls = Class.forName("viewpoint.platform.VideoMemory");
            Field fTotal = vmCls.getDeclaredField("totalKib");
            fTotal.setAccessible(true);
            int totalKib = fTotal.getInt(null);
            if (totalKib > 0) {
                return new Object[] { "Unknown", (long) (totalKib / 1024) };
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int[] readScreenDimensions() {
        try {
            Class<?> coreCls = Class.forName("zombie.core.Core");
            Method mGetInst = coreCls.getDeclaredMethod("getInstance");
            Object core = mGetInst.invoke(null);
            if (core != null) {
                Method mW = coreCls.getDeclaredMethod("getScreenWidth");
                Method mH = coreCls.getDeclaredMethod("getScreenHeight");
                int w = (int) mW.invoke(core);
                int h = (int) mH.invoke(core);
                if (w >= 640 && h >= 480) {
                    return new int[] { w, h };
                }
            }
        } catch (Throwable ignored) {}
        return new int[] { 1920, 1080 };
    }

    public static String telemetrySummary() {
        return latestSnapshot.compactAxes();
    }

    private HardwareProfiler() {}
}
