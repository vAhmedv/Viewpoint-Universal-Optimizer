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

    // Axis 1: memTier (0..4) tables (0 = Viewpoint unlimited; floors >= Viewpoint Potato preset)
    public static final int MIN_RELIEF_POOL_MIB   = 192;
    public static final int[] SHELL_POOL_MIB      = { 160,  256,  384,  0,    0    };
    public static final int[] FLOOR_POOL_MIB      = { 128,  256,  512,  0,    0    };
    public static final int[] CORPSE_POOL_MIB     = { 128,  192,  256,  0,    0    };
    public static final int[] MODEL_MESH_POOL_MIB = { 160,  192,  256,  0,    0    };
    public static final int[] STAGING_MB          = { 16,   32,   64,   128,  192  };
    public static final int[] DISK_CACHE_QUOTA_MB = { 384,  512,  1024, 1536, 2048 };
    public static final long[] WATCHDOG_HEAP_MIB  = { 2048, 2600, 3400, 4600, 6144 };
    public static final long[] WATCHDOG_DELTA_MIB = { 768,  1024, 1536, 2304, 3072 };
    public static final long[] WATCHDOG_PHYS_MIB  = { 1500, 2200, 3000, 4000, 5500 };

    // v4.1+ Dynamic SoftMaxHeapSize & Off-Heap Viewpoint Pool caps (Axis 1: memTier 0..4)
    public static final int[] BOOT_SOFT_HEAP_MIB     = { 2048, 2560, 3072, 4096, 5120 };
    public static final int[] SOFT_HEAP_HEADROOM_MIB = { 512,  640,  768,  1024, 1280 };
    public static final int[] SOFT_HEAP_FLOOR_MIB    = { 2048, 2560, 3072, 3584, 4096 };
    public static final int[] SOFT_HEAP_CEIL_MIB     = { 3584, 4608, 6144, 8192, 10240 };
    public static final int[] CPU_POOL_MIB           = { 128,  192,  256,  384,  512  };
    public static final int[] FAR_POOL_MIB           = { 96,   128,  192,  256,  320  };
    public static final int[] RELIEF_POOL_MIB        = { 192,  192,  224,  256,  256  };
    public static final int[] TEXPACK_POOL_MIB       = { 256,  384,  512,  0,    0    };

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

    private static String normalizeGpuName(String gpuName) {
        if (gpuName == null) return "";
        return gpuName.toUpperCase(Locale.ROOT)
            .replace("(R)", "")
            .replace("(TM)", "")
            .replaceAll("\\s+", " ")
            .trim();
    }

    public static boolean detectIntegrated(String gpuName) {
        String up = normalizeGpuName(gpuName);
        if (up.isEmpty()) {
            return false;
        }
        if (up.contains("APPLE M1") || up.contains("APPLE M2")
            || up.contains("APPLE M3") || up.contains("APPLE M4")) {
            return true;
        }
        // Handheld & Linux Mesa RADV / RadeonSI APUs (Steam Deck VanGogh, ROG Ally Z1E/Phoenix, Strix, etc.)
        if (up.contains("CUSTOM GPU 0405") || up.contains("CUSTOM GPU 0932")
            || up.contains("VANGOGH") || up.contains("AERITH") || up.contains("SEPHIROTH")
            || up.contains("JUPITER") || up.contains("GALILEO")) {
            return true;
        }
        boolean hasDiscreteRx = up.matches(".*\\bRX\\s*\\d{3,4}.*");
        boolean hasDiscreteVega = up.contains("VEGA 56") || up.contains("VEGA 64")
            || up.contains("VEGA FRONTIER") || up.contains("RADEON VII");
        boolean amdMesaContext = up.contains("RADEON") || up.contains("RADV")
            || up.contains("RADEONSI") || up.contains("AMD");
        if (amdMesaContext && !hasDiscreteRx && !hasDiscreteVega) {
            if (up.contains("RADEON GRAPHICS") || up.contains("PHOENIX")
                || up.contains("HAWK_POINT") || up.contains("HAWK POINT")
                || up.contains("REMBRANDT") || up.contains("CEZANNE")
                || up.contains("RENOIR") || up.contains("BARCELO")
                || up.contains("MENDOCINO") || up.contains("Z1 EXTREME")
                || up.contains("Z1") || up.contains("VEGA")
                || ((up.contains("RADEONSI") || up.contains("RADV")) && up.contains("STRIX"))
                || up.matches(".*\\b(660|680|740|760|780|880|890)M\\b.*")
                || up.matches(".*\\b80[456]0S\\b.*")) {
                return true;
            }
        }
        // Intel iGPUs, including Core Ultra "Intel Arc Graphics" / "Arc 130V/140V/140T" (distinct from discrete Arc A/B cards)
        if (up.contains("INTEL")) {
            boolean discreteArc = up.matches(".*\\bARC\\s*(?:PRO\\s*)?[AB]\\d{3}\\b.*");
            if (!discreteArc) {
                return true;
            }
        }
        ensureGpuScoreReflection();
        if (mGpuScoreIntegrated != null) {
            try {
                return (boolean) mGpuScoreIntegrated.invoke(null, gpuName);
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static double lookupExtendedGpuScore(String up) {
        if (up.isEmpty()) return Double.NaN;
        // Steam Deck & modern AMD RDNA2/3/3.5 APUs (Windows + Mesa RadeonSI/RADV strings)
        if (up.contains("8060S")) return 0.95;
        if (up.contains("8050S")) return 0.75;
        if (up.contains("8040S")) return 0.55;
        if (up.contains("890M") || ((up.contains("RADEONSI") || up.contains("RADV")) && up.contains("STRIX"))) return 0.48;
        if (up.contains("880M")) return 0.44;
        if (up.contains("780M") || up.contains("PHOENIX") || up.contains("HAWK_POINT")
            || up.contains("HAWK POINT") || up.contains("CUSTOM GPU 0932") || up.contains("Z1 EXTREME")) {
            return 0.38;
        }
        if (up.contains("680M") || up.contains("REMBRANDT") || up.contains("760M")) return 0.30;
        if (up.contains("VANGOGH") || up.contains("CUSTOM GPU 0405")
            || up.contains("AERITH") || up.contains("SEPHIROTH")) {
            return 0.26;
        }
        if (up.contains("660M") || up.contains("740M") || up.contains("Z1")) return 0.22;

        // Intel Core Ultra Arc iGPUs (distinct from discrete Arc A/B series)
        if (up.contains("INTEL") && up.contains("ARC") && !up.matches(".*\\bARC\\s*(?:PRO\\s*)?[AB]\\d{3}\\b.*")) {
            if (up.contains("130V")) return 0.30;
            return 0.38; // Arc 140V / 140T / Arc(TM) Graphics
        }

        // Apple Silicon GPUs
        if (up.contains("APPLE M4")) return up.contains("MAX") ? 1.45 : up.contains("PRO") ? 0.90 : 0.48;
        if (up.contains("APPLE M3")) return up.contains("MAX") ? 1.25 : up.contains("PRO") ? 0.78 : 0.42;
        if (up.contains("APPLE M2")) return up.contains("MAX") ? 1.00 : up.contains("PRO") ? 0.65 : 0.34;
        if (up.contains("APPLE M1")) return up.contains("MAX") ? 0.85 : up.contains("PRO") ? 0.55 : 0.28;

        // Discrete GPUs missing from Viewpoint GpuScore tables
        if (up.contains("GTX 1650 TI")) return up.contains("MAX-Q") ? 0.38 : 0.46;
        if (up.contains("GTX 1650 MAX-Q")) return 0.35;
        if (up.contains("RTX 3050 TI")) return (up.contains("LAPTOP") || up.contains("MAX-Q")) ? 0.62 : 0.78;
        return Double.NaN;
    }

    public static double computeRawGpuScore(String gpuName, long vramMiB, boolean integrated) {
        String up = normalizeGpuName(gpuName);
        double extended = lookupExtendedGpuScore(up);
        if (Double.isFinite(extended) && extended > 0.0) {
            return extended;
        }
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
            return 0.16;
        }
        if (vramMiB >= 14500L) return 1.90;
        if (vramMiB >= 10000L) return 1.45;
        if (vramMiB >= 7500L)  return 1.00;
        if (vramMiB >= 5500L)  return 0.65;
        if (vramMiB >= 3500L)  return 0.40;
        return 0.28;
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
        String normName = normalizeGpuName(safeName);
        int w = Math.max(640, screenW);
        int h = Math.max(480, screenH);
        int fps = Math.max(30, targetFps);
        int threads = Math.max(2, cpuThreads);

        boolean integrated = detectIntegrated(safeName);
        double rawScore = computeRawGpuScore(safeName, vramMiB, integrated);
        // Windows drivers often expose modern AMD Ryzen 7040/8040/Z1E iGPUs generically as "AMD Radeon(TM) Graphics".
        // Avoid scoring 12-16 thread APUs like legacy dual-core iGPUs when exact codename was stripped.
        if (integrated && rawScore <= 0.16 && normName.contains("RADEON GRAPHICS") && threads >= 12 && ramMiB >= 11_000L) {
            rawScore = 0.34;
        }

        // Axis 1: System Physical RAM + APU unified safety + extreme-low JVM heap guard.
        // Viewpoint pools are native/off-heap, so stock PZ -Xmx3072m/-Xmx4096m must NOT clamp RAM tiers down to POTATO.
        int memTier;
        if (ramMiB <= 8_500L) {
            memTier = TIER_POTATO;
        } else if (ramMiB <= 12_500L) {
            memTier = TIER_LOW;
        } else if (ramMiB <= 22_500L) {
            memTier = TIER_BALANCED;
        } else if (ramMiB <= 36_864L) {
            memTier = TIER_HIGH;
        } else {
            memTier = TIER_ULTRA;
        }
        if (integrated) {
            if (ramMiB <= 10_000L) {
                memTier = TIER_POTATO;
            } else if (ramMiB <= 14_000L) {
                memTier = Math.min(memTier, TIER_LOW);
            } else if (ramMiB <= 20_500L) {
                memTier = Math.min(memTier, TIER_BALANCED);
            }
        }
        if (heapMaxMiB > 0L) {
            if (heapMaxMiB <= 1_900L) {
                memTier = Math.min(memTier, TIER_POTATO);
            } else if (heapMaxMiB <= 2_900L) {
                memTier = Math.min(memTier, TIER_LOW);
            } else if (heapMaxMiB <= 4_200L) {
                memTier = Math.min(memTier, TIER_HIGH);
            }
        }

        // Axis 2: VRAM tier (handles unified APUs & unreadable driver VRAM cleanly without false ULTRA/BALANCED assumptions)
        int vramTier;
        if (integrated) {
            long umaMiB = (vramMiB > 0L && vramMiB <= 8_192L) ? vramMiB : 0L;
            long unifiedMiB = ramMiB + umaMiB;
            if (unifiedMiB <= 9_500L) {
                vramTier = TIER_POTATO;
            } else if (unifiedMiB <= 20_500L) {
                vramTier = TIER_LOW;
            } else {
                vramTier = TIER_BALANCED;
            }
        } else if (vramMiB <= 0L) {
            if (rawScore >= 1.35 && memTier >= TIER_HIGH) {
                vramTier = TIER_HIGH;
            } else if (rawScore >= 0.70 && memTier >= TIER_BALANCED) {
                vramTier = TIER_BALANCED;
            } else if (rawScore >= 0.35) {
                vramTier = TIER_LOW;
            } else {
                vramTier = TIER_POTATO;
            }
        } else if (vramMiB <= 4_600L) {
            vramTier = TIER_POTATO;
        } else if (vramMiB <= 6_600L) {
            vramTier = TIER_LOW;
        } else if (vramMiB <= 9_600L) {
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
        ensureGraphicsMemoryStarted();
        long ramMiB = readTotalPhysicalMemoryMiB();
        long heapMaxMiB = Math.max(1024L, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax() >> 20);
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());

        long vramMiB = 0L;
        String gpuName = "Unknown";
        Object[] oshi = readOshiGpuForRenderer(null);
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
            Object[] oshi = readOshiGpuForRenderer(gpuName);
            if (oshi != null && (long) oshi[1] > 0L) {
                vramMiB = (long) oshi[1];
            } else if (latestSnapshot.vramMiB > 0L) {
                vramMiB = latestSnapshot.vramMiB;
            } else {
                vramMiB = GlBackend.queryDriverFreeVramMiB();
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

    private static void ensureGraphicsMemoryStarted() {
        try {
            Class<?> gmCls = Class.forName("viewpoint.platform.GraphicsMemory");
            Method mStart = gmCls.getDeclaredMethod("start");
            mStart.setAccessible(true);
            mStart.invoke(null);
            Method mDone = gmCls.getDeclaredMethod("done");
            mDone.setAccessible(true);
            long deadline = System.nanoTime() + 300_000_000L; // max 300ms wait for OSHI adapter scan at boot
            while (!(boolean) mDone.invoke(null) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
        } catch (Throwable ignored) {}
    }

    private static Object[] readOshiGpuForRenderer(String preferredRenderer) {
        try {
            Class<?> gmCls = Class.forName("viewpoint.platform.GraphicsMemory");
            Field fCards = gmCls.getDeclaredField("cards");
            fCards.setAccessible(true);
            Object cardsObj = fCards.get(null);
            if (cardsObj instanceof List<?> list && !list.isEmpty()) {
                long matchedBytes = 0L;
                String matchedName = null;
                if (preferredRenderer != null && !preferredRenderer.isEmpty() && !"Unknown".equals(preferredRenderer)) {
                    try {
                        Method mMatch = gmCls.getDeclaredMethod("match", String.class, List.class);
                        mMatch.setAccessible(true);
                        int matchedMiB = (int) mMatch.invoke(null, preferredRenderer, list);
                        if (matchedMiB > 0) {
                            matchedBytes = (long) matchedMiB << 20;
                            matchedName = preferredRenderer;
                        }
                    } catch (Throwable ignored) {}
                }
                if (matchedBytes > 0L) {
                    return new Object[] { matchedName, matchedBytes >> 20 };
                }

                long bestBytes = 0L;
                String bestName = null;
                for (Object card : list) {
                    Method mName = card.getClass().getDeclaredMethod("name");
                    Method mBytes = card.getClass().getDeclaredMethod("bytes");
                    mName.setAccessible(true);
                    mBytes.setAccessible(true);
                    long bytes = (long) mBytes.invoke(card);
                    String name = (String) mName.invoke(card);
                    String up = (name != null) ? name.toUpperCase(Locale.ROOT) : "";
                    boolean virtualAdapter = up.contains("MICROSOFT BASIC") || up.contains("LLVMPIPE");
                    if (!virtualAdapter && (bytes > bestBytes || bestName == null)) {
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
