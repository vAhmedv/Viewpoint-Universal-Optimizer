# PZViewpointOptimizer (v4.2.4 Universal)

Open-source, zero-asset **Java 25 + OpenGL 4.3 Compute + ByteBuddy (ZombieBuddy)** performance, VRAM, peak-RAM, and CPU optimization layer for **Project Zomboid Build 42** + **Project Viewpoint**.

> **Load Order (Client-Side Only):** `ZombieBuddy` -> `Viewpoint` -> `PZViewpointOptimizer`  
> Works cleanly without bundling any third-party models or textures, and accelerates all installed Viewpoint 3D model packs automatically at runtime.

---

## Table of Contents

- [Architecture Overview](#architecture-overview)
- [Core Subsystems](#core-subsystems)
- [In-Game UI Controls (`Delete` -> `Optimizer`)](#in-game-ui-controls-delete---optimizer)
- [Repository Structure](#repository-structure)
- [Building from Source](#building-from-source)
- [Forensic Telemetry Log](#forensic-telemetry-log)
- [Version History (v4.x)](#version-history-v4x)
- [Türkçe Özet / Kılavuz](#türkçe-özet--kılavuz)
- [License](#license)

---

## Architecture Overview

```mermaid
flowchart LR
    PZ["Project Zomboid B42 + Viewpoint"] --> ZB["ZombieBuddy Agent (@Patch)"]
    ZB --> MEM["Peak-RAM & Pools<br/>AdaptiveSoftHeap + 4-Axis Pools"]
    ZB --> VRAM["VRAM Revolution<br/>GL 4.3 Premul/Max-Alpha Mips + BC7/BC3 + 28B Shell"]
    ZB --> CACHE["Universal Cache<br/>Warm UCACHE + 3-Tier Runtime LOD"]
    ZB --> GPU["GPU & Culling<br/>Compute Frustum/LOD + DRS + Room/Shadow Cull"]
    ZB --> CPU["CPU & Governor<br/>Zombie Pose Thinning + Do-No-Harm Governor"]
    ZB --> UI["Native Viewpoint UI<br/>Preset Quick Toggles + Per-Pack Manager"]
```

---

## Core Subsystems

### 1. Peak-RAM & GC Management (`hw/`, `cache/`, `gpu/`)
- **3-Phase Adaptive `SoftMaxHeapSize` (`AdaptiveSoftHeap.java`):**
  - Instead of leaving Shenandoah/GC `SoftMaxHeapSize` wide open at `-Xmx` during startup garbage spikes, dynamically adjusts `SoftMaxHeapSize` via `HotSpotDiagnosticMXBean`:
    1. **`BOOT`:** Tight memory-tier cap (`2048` / `2560` / `3072` / `4096` / `5120 MiB`).
    2. **`WORLD_LOAD`:** Temporary `+1024 MiB` headroom for 15 seconds while world geometry/packs load.
    3. **`STEADY`:** Listens to real `GarbageCollectorMXBean` (`NotificationEmitter`) post-GC heap measurements and computes `clamp(liveBase * 1.45 + headroom, floor, ceil)` with `256 MiB` hysteresis. Never shrinks during active combat or driving stutters (`isRecentStutterActive()`), unless physical RAM falls into emergency territory.
- **4-Axis Hardware Profiler (`HardwareProfiler.java`, `OptimizerConfig.java`):**
  - Evaluates **Memory**, **VRAM**, **Resolution/FPS-Normalized GPU**, and **CPU Threads** independently on a `0..4` scale (`POTATO`, `LOW`, `BAL`, `HIGH`, `ULTRA`).
  - Tunes Viewpoint off-heap pools (`Pool.PACKS`, `Pool.WALLS`, `Pool.SHELL`, `Pool.FLOORS`, `Pool.CORPSES`, `Pool.MODEL_MESHES`, `Pool.CPU`, `Pool.FAR`, `Pool.RELIEF`, `Pool.TEXTURE_PACKS`).
- **Watchdog Low-Reclaim Stutter Shield & Java-Native Fallback (`BottleneckGovernor.java`, `UniversalHooks.java`):**
  - Tracks Watchdog uncommit effectiveness; if 2 consecutive Watchdog GCs reclaim `< 128 MiB` committed heap (e.g., fixed `-Xms` or unexpired uncommit delay), backs off Watchdog `System.gc()` for 10 minutes unless a pool shrink, critical `< 512 MiB` physical RAM emergency, or `>= 1.5x` live-delta spike occurs. Off-heap `DrsTargetPool` eviction and staging cache sweeps still run immediately with zero GC pause.
  - Detects in-world state (`IsoPlayer.hasInstance()` + `IsoWorld.instance.currentCell`) purely from Java so `WORLD_LOAD -> STEADY`, upload micro-budgeting, and the 2s Governor/DRS loop still execute automatically even when joining saves or MP servers whose mod list omitted the Lua entrypoint.
- **Reusable Native Buffers & Idle FBO Cleanup (`NativeScratchPool.java`, `UniversalStagingCache.java`, `Patch_IsoChunkTextures.java`):**
  - Eliminates repeated per-second `ATI_meminfo` native allocations via thread-local buffers (`NativeScratchPool.int4()`).
  - Automatically releases idle vanilla 2D chunk FBOs (`IsoChunkTextures.release()`) after hardware-tiered delays (`5–15s`) in 3D mode.

### 2. Zero-Loss GPU Mipmaps & BC7/BC3 VRAM Compression (`gpu/`, `shaders/`, `patches/`)
- **Early GL Context Probing (`Patch_RenderThread.java`, `GlBackend.java`):**
  - Probes OpenGL 4.3+ / 4.5 DSA, `ARB_texture_compression_bptc` (BC7), `EXT_texture_compression_s3tc` (BC3), and vendor capabilities right on `RenderThread.init()`, refusing to lock `initialized = true` if no current GL context exists yet.
- **Skip CPU Mipmap RAM + GPU Compute Premul & Max-Alpha Mipmaps (`Patch_ImageData.java`, `atlas_mip_premul.comp`, `GpuBcCompressor.java`, `AtlasTextureCompressor.java`):**
  - Skips duplicate CPU `ImageData.initMipMaps()` buffers on eligible `>= 512x512` (multiple-of-4) world/sprite atlases while safely excluding fonts, masks, LUTs, noise, FBOs, and UI icons (`isExcludedPath`).
  - Uses `GL42.glTexStorage2D` + OpenGL 4.3 compute shader `atlas_mip_premul.comp`:
    - Pass 0: in-place alpha premultiplication when `preMultipliedAlphaDone == false` (prevents dark halos).
    - Pass 1: 2x2 **Max-Alpha** preservation on mip levels 1–2 so thin wire fences, railings, and foliage stay crisp at distance.
    - Pass 2: 2x2 box average on deeper mip levels `3..N`.
- **On-GPU BC7 Mode-6 / BC3 Atlas & Floor Compression (`bc_compress.comp`, `FloorCompressionBridge.java`, `Patch_TextureID.java`, `Patch_FloorCompression.java`):**
  - Compresses 512px+ sprite atlases and Viewpoint baked 3D floor slices directly on the GPU via compute shaders and PBO transfers (zero CPU encoding overhead, zero GPU->CPU readbacks), cutting atlas & floor VRAM by ~3.5x–4x.
- **28-Byte Quantized `ShellArena` (`ShellQuantizer.java`, `Patch_ShellArena.java`, `Patch_Shaders.java`):**
  - Compresses distant building shell vertices from `40` bytes to `28` bytes (`int16` normalized position + half-float UVs/fill + int8 normals + bitpacked flags) and patches `far_shell.vert` / `iris/far_shell_vertex.glsl` at runtime (~30% shell VRAM saved).

### 3. Universal Disk Cache, 3-Tier Runtime LOD & Upload Pacing (`cache/`, `gpu/`)
- **Warm `UCACHE` + PVNV Compatibility (`UniversalCacheManager.java`, `UniversalAssetCompiler.java`, `RuntimeLodBuilder.java`):**
  - Compiles all loaded Viewpoint 3D packs cleanly in background worker threads with CRC32-verified local disk caching under `%USERPROFILE%\Zomboid\ViewpointOptimizerCache`, building `LOD0 / LOD1 / LOD2` geometry on the fly without modifying source mod files.
  - Automatically skips custom virtual-path mods (`pvnv://` / `NearVegetation`) so external hooks remain intact.
- **Frame-Budgeted GPU Upload (`UniversalGpuUploader.java`, `UniversalHooks.java`):**
  - Enforces target-FPS & recent-stutter-aware nanosecond and byte budgets during in-world streaming so 3D model uploads do not spike `1% Low` frame times.

### 4. GPU Frustum/LOD Compute Culling, DRS & Occlusion (`gpu/`, `shaders/`, `patches/`)
- **Compute Culling (`pack_cull.comp`, `GpuCullDispatcher.java`, `GpuLodTable.java`):**
  - GPU frustum/distance culling & 3-tier LOD selection with smooth `lod0Distance` / `lod1Distance` transitions.
- **Zero-Stutter Dynamic Resolution Scaling (`DrsController.java`, `DrsTargetPool.java`, `Patch_Drs.java`):**
  - Pre-warms tiered FBOs (`100% -> 85% -> 75% -> 67%`) with shared TAA history; locks scale cleanly when native Vulkan upscalers (DLSS / XeSS / FSR3 / FrameGen) are active to prevent `glFinish()` rebuild hitches.
- **Window/Door-Safe Room Occlusion & Shadow Clamping (`OptimizerConfig.shouldCull`, `Patch_PackGather.java`, `Patch_PackDraws.java`):**
  - Skips occluded deep interior 3D props while outside buildings (strictly sparing perimeter rooms and window/door tiles) and trims tiny far props during shadow passes.

### 5. Zombie/Character CPU Optimization & "Do-No-Harm" Governor (`cpu/`, `hw/`)
- **Distant Zombie Pose Thinning (`CharacterCpuOptimizer.java`, `Patch_CharacterCpu.java`):**
  - Staggers background zombie `ModelCapture.Pose.LAST` reuse beyond configurable tile distance (`26` tiles default), keeping close zombies, player, vehicles, ragdolls, combat/attack/hit-reaction states, and highlighted targets updating every frame.
- **Speed & CPU-Adaptive Character Range (`CharacterRate.begin`):**
  - Leaves walking/combat untouched (`<= 5.5 tiles/s`) and smoothly tightens Viewpoint's `ModelCull.range` (hard floor `55` tiles) while driving fast or CPU-bound.
- **Do-No-Harm Closed-Loop Governor (`BottleneckGovernor.java`, `FrameTimeTelemetry.java`):**
  - Independently tunes `GPU`, `RCPU` (draw calls), `MAIN` (`chunks.buildMaxMs`, `chunks.buildBudgetMs`, `chunks.cookingMax`, `far.budgetMs`, `far.cellJobs`), and `VRAM` pressure ladders.
  - Caps target FPS to display refresh rate (`FrameCaps.refreshRate()`) and game FPS lock; suppresses cuts during isometric view (`View.enabled == false`) and the first `3s` world warm-up; verifies every non-VRAM step after `2–3s` and automatically reverts + parks (`30s` -> `120s`) if neither median nor p90 frame times improved.

### 6. Automatic AMD GPU Compatibility Guard (`gpu/AmdGpuGuard.java`, `Patch_AmdPoseSync.java`)
- Activates **only** when `GlBackend.isAmdGpu()` detects an `ATI` / `AMD` / `Radeon` GPU (**0% overhead on NVIDIA / Intel**):
  - Issues `GL_SHADER_STORAGE_BARRIER_BIT` after `BakedPoseGpu.blendFar` to prevent distant skeletal pose flickering.
  - Rewrites non-constant dynamic sampler array indexing (`uAtlases[expr]` / `uTextures[expr]`) in custom GLSL shaders into balanced `switch(clamp(...))` blocks.

### 7. Preset Quick Controls & Per-Pack 3D Model Manager (`packs/ModelPackController.java`, `Patch_GraphicsPage.java`, `Patch_ModelPacks.java`)
- **Graphics -> Preset Card Integration:**
  - Adds **`All 3D Model Packs`** and **`Keep 3D Models on Low Preset`** checkboxes right beside Viewpoint's Preset selector (so 3D models stay usable even on Low/Potato preset), plus a quick **`Open Optimizer -> 3D Model Packs`** shortcut button.
- **Mod-Grouped Per-Pack Toggles (`Delete -> Optimizer -> 3D Model Packs`):**
  - `[Enable All]` / `[Disable All]` and collapsible per-mod/per-pack toggles (e.g., keep `3D Fences` enabled while turning `3D Doors` off live).
  - Properly deduplicates packs, clears `PackModels.RETIRING` on re-enable, defers `ModelPacks.rebind()` safely onto the Main Thread, and persists selections to `%USERPROFILE%\Zomboid\PZViewpointOptimizer_packs.properties`.

---

## In-Game UI Controls (`Delete` -> `Optimizer`)

All optimizer controls live natively inside Project Viewpoint's `Delete`-key ImGui window (persisted in `viewpoint-live.properties`) organized cleanly into **2 main cards + 1 collapsible `Advanced` card**:

1. **`3D Model Packs`** — Master toggle, Low-Preset keep toggle, `[Enable All]` / `[Disable All]`, and mod-grouped per-pack checkboxes.
2. **`Quick Profile & Governor`** — Hardware Profile (`Auto (4-Axis)` / `Potato..Ultra`), Bottleneck-Aware Auto-Tuner, Target FPS, Verify Steps / Rollback (Do No Harm), Zero-Stutter DRS, and VRAM Pressure Protection.
3. **`Advanced` (Collapsible Sub-Sections):**
   - `Character & CPU`
   - `Memory & Peak RAM`
   - `VRAM & DRS Tuning`
   - `Universal Cache & Culling`
   - `LOD & Distance`
   - `Compatibility & Extended`

---

## Repository Structure

```text
Viewpoint-Universal-Optimizer/
├── LICENSE
├── README.md
├── .gitignore
├── scripts/
│   └── build.ps1                          # Portable JDK 25 build & Workshop packaging script
└── src/
    ├── java/pz/viewpoint/optimizer/
    │   ├── DdsHelper.java
    │   ├── FrameTimeTelemetry.java        # Per-pass & 1% low frame-time + bottleneck diagnosis
    │   ├── MemoryTelemetry.java           # 1s forensic telemetry + [JVM] flag header + Java fallback trigger
    │   ├── OptimizerConfig.java           # Central config, 4-axis budgets, room occlusion & GC runner
    │   ├── OptimizerLiveSettings.java     # Native Viewpoint Delete->Optimizer ImGui UI registration
    │   ├── UniversalHooks.java            # Runtime facade + Java-native world/governor fallback
    │   ├── cache/                         # Bc3Encoder, Bc7Mode6Encoder, RuntimeLodBuilder, UCACHE
    │   ├── cpu/                           # CharacterCpuOptimizer (zombie pose thinning & speed cull)
    │   ├── gpu/                           # GpuBcCompressor, AtlasTextureCompressor, DrsController, ShellQuantizer, AmdGpuGuard, GlBackend, NativeScratchPool...
    │   ├── hw/                            # HardwareProfiler (4-axis), AdaptiveSoftHeap, BottleneckGovernor
    │   ├── packs/                         # ModelPackController (mod-grouped live pack manager)
    │   └── patches/                       # ZombieBuddy @Patch advice hooks (Pack*, DRS, SoftHeap, Profile, ImageData, TextureID...)
    ├── lua/client/
    │   └── PZViewpointOptimizer.lua       # Client boot / MainMenu / InGame tick hooks
    └── resources/
        ├── shaders/
        │   ├── atlas_mip_premul.comp      # GL 4.3 premultiply + Max-Alpha mip1-2 + box-avg compute shader
        │   ├── bc_compress.comp           # GL 4.3 GPU BC7 Mode-6 / BC3 block compressor
        │   └── pack_cull.comp             # GL 4.3 GPU frustum & 3-tier LOD compute culling shader
        └── workshop/
            ├── poster.png                 # 512x512 mod poster
            ├── preview.png                # 512x512 Workshop cover image
            └── workshop.txt               # Workshop metadata template
```

---

## Building from Source

### Prerequisites
- **Project Zomboid Build 42** (contains `projectzomboid.jar` and bundled Java 25 runtime / `jdk25`)
- **JDK 25** (`javac.exe` & `jar.exe` — can also point `-JdkBin` to any JDK 25 installation)
- **ZombieBuddy (`ZombieBuddy.jar`)** and **Project Viewpoint (`Viewpoint.jar`)** (auto-detected from local Steam Workshop folders `3619862853` and `3809306528`, or via `raw_sources/` / explicit parameters)

### Build Command (Windows PowerShell)
```powershell
.\scripts\build.ps1
```
Optional parameters if your Steam/JDK paths are non-standard:
```powershell
.\scripts\build.ps1 `
  -GameDir "D:\SteamLibrary\steamapps\common\ProjectZomboid" `
  -ZomboidUserDir "$env:USERPROFILE\Zomboid" `
  -JdkBin "C:\Path\To\jdk-25\bin"
```
This compiles `src/java` with Java 25, bundles `src/resources/shaders/*.comp` into `PZViewpointOptimizer.jar`, outputs the ready-to-enable mod into `%USERPROFILE%\Zomboid\mods\PZViewpointOptimizer\`, and stages the Steam Workshop package under `%USERPROFILE%\Zomboid\Workshop\PZViewpointOptimizer\`.

---

## Forensic Telemetry Log

Every run writes a live, asynchronous zero-stutter diagnostic log to `%USERPROFILE%\Zomboid\PZViewpointOptimizer_telemetry.log` (all disk I/O runs on a dedicated background writer thread):
- `[HW]` — 4-Axis hardware profile (`RAM`, `VRAM`, `GPU@Res/Hz`, `CPU`, active BC7/BC3 format, DSA).
- `[JVM]` — Active Java garbage collector (`Shenandoah` / `G1`) and active JVM heap/GC launch flags.
- `[MODS]` / `[MODS-LIST]` — Active mod count & full mod ID list (emitted only when loaded mods or Viewpoint 3D pack states change), Viewpoint active pack/model counts, startup texture baseline (`bootTex`), and live texture totals (`liveTex`).
- `[TELEMETRY]` — Working Set (`osWS`), Commit (`commit`), free physical RAM, Java Heap (`used/committed`, `max`, `soft`), direct/ImageData buffers, Governor scales, `vramUsed`, `atlasBC`/`floorBC`/`shellQ` savings, `drs(...)`, `cpuOpt(...)`, `gpuMip`, `amd=Y/N`, and Viewpoint memory pools.
- `[PERF]` — Average FPS, `1% low`, `frameMs` (`p95`/`p99`/`max`, `h20`/`h50` hitches), bottleneck classifier (`GPU` / `RCPU` / `MAIN` / `BALANCED`), and top GPU/RCPU sub-passes.
- `[SESSION]` — Periodic (`15s`) + clean-shutdown one-line session rollup: active mods & 3D packs, session FPS (`avg`/`min`/`max`), `1% low` (`avg`/`min`), `mainMs`/`rcpuMs`/`gpuMs`, total `h20`/`h50` hitches, peak frame/draw counts, bottleneck second totals (`MAIN`/`RCPU`/`GPU`/`BAL`), peak OS RAM/Commit/Heap, peak VRAM/Textures, and total VRAM saved.

---

## Version History (v4.x)

- **v4.2.4 (Current):**
  - **Thread-Safe VRAM Pressure Protection (`DrsTargetPool`, `BottleneckGovernor`):** Fixed crashes triggered when `VRAM Pressure Protection` or low-RAM sweeps evicted `DrsTargetPool` textures/FBOs from the `MAIN` tick thread instead of the OpenGL `RenderThread`; added atomic eviction deferral (`requestEvictInactiveTiers` -> `flushPendingEvictOnGlThread`) and `POOL_LOCK` synchronization.
  - **Isometric View / `VPIsometricLighting` Shadows & AO Compatibility (`GpuCullDispatcher`, `DrsController`, `DrsTargetPool`):** Disabled `uShadowCullEnabled` in isometric mode (`!View.enabled`) so small/distant props keep shadows, and locked DRS effective render scale to native `100%` in isometric mode so screen-space `uOcclusion` (`IndirectPass`) stays pixel-aligned with `Somber` and native isometric passes.
  - **Custom ShaderPack-Safe `ShellQuantizer`:** Replaced rigid string matching in `patchFarShellVertexShader()` with whitespace/CRLF-tolerant regex and custom-pack `fetchFarShell`/`main` scaling, plus automatic fail-safe disable back to `40B` vertices if a shader cannot be verified (preventing 256x scaled far buildings/fences).
- **v4.2.3:**
  - **Terrain Relief (`Pool.RELIEF`) & Viewpoint Pool Compatibility Fixes:** Fixed `Pool.RELIEF` getting capped down to `64–96 MiB` on low/APU tiers (which caused `viewpoint.far.Relief` to reject the `~96 MiB` map relief field and deactivate **Terrain relief** in-game). Enforced a `>= 192 MiB` minimum floor (`{ 192, 192, 224, 256, 256 }`) and raised `Pool.TEXTURE_PACKS`, `Pool.FLOORS`, `Pool.SHELL`, `Pool.CORPSES`, `Pool.MODEL_MESHES`, `Pool.CPU`, and `Pool.FAR` to meet Viewpoint's minimums and preserve dynamic `Pool.raise()` headroom for 300+ modlists.
  - **Upgraded 4-Axis Hardware Profiler (`HardwareProfiler.java`, `GlBackend.java`):**
    - Fixed stock PZ `-Xmx3072m` / `-Xmx4096m` JVM heaps forcing `16–32 GB` PCs into `TIER_POTATO` (`512px` textures / tiny pools).
    - Added proper detection and realistic GPU scoring for handheld APUs & Linux Mesa (`radeonsi`, `RADV`, `AMD Custom GPU 0405` / `VANGOGH` Steam Deck, `PHOENIX` / `HAWK_POINT` / `780M` / `890M` ROG Ally / Z1 Extreme, Intel Core Ultra `Arc Graphics` / `140V`, Apple Silicon `M1–M4`, plus `GTX 1650 Ti` / `RTX 3050 Ti`).
    - Replaced the blanket `integrated -> POTATO` rule on `memTier`/`vramTier` with unified-memory sizing (`12–16 GB` handhelds/APUs now score `TIER_LOW`/`TIER_BALANCED` with crisp `1024px` 3D textures instead of `512px` Potato caps), added OSHI renderer-name matching on multi-GPU laptops plus `GL_ATI_meminfo` fallback, and eliminated the `vramMiB == 0 -> TIER_ULTRA` false classification.
- **v4.2.2:**
  - **Isometric VP Plus & Furniture/Cabinet UV+Polygon Integrity:** Added isometric view awareness (`!View.enabled`) to `GpuCullDispatcher` (`effLod0 >= 160`, `effLod1 >= 220`, sub-pixel culling off) and `RoomOcclusion` (`shouldAllowRoomOcclusion`), stopped `RuntimeLodBuilder` from clustering furniture `<= 240` tris, added normal-quadrant & `64.0f` UV-island bucketing + representative UV preservation on higher-poly `LOD1`/`LOD2` meshes (bumping `.umesh` v2 -> v3 cleanly), and respected `GL_NEAREST_MIPMAP_LINEAR` on nearest-filtered mipmapped atlases.
  - **Zero-Cube Foliage & Building-Exit LOD Lock Persistence:** Exempted `FLAG_FOLIAGE` / `FLAG_ALPHA_CUTOUT` meshes from coarse `4x4x4` `LOD2` clustering, expanded foliage keyword heuristics, preserved locked LOD distances across game startup and `GL-Ready` probes, and auto-engaged `Lock Manual LOD Distances` whenever custom `LOD0`/`LOD1` sliders are adjusted.
  - **Latent Fixes from Deep Audit:** Fixed `CharacterCpuOptimizer` one-way `ModelCull.range` ratchet bug so character cull range cleanly restores after driving/CPU spikes, fixed cross-pack texture dedup `artKey` refcounting in `UniversalGpuUploader`, and cached `PackLoads.load` / `PackRoots.of` reflection handles in `UniversalHooks`.
- **v4.2.1:**
  - **Foliage & Shared-Texture Bush Cube Fix:** Fixed `RuntimeLodBuilder` + `UniversalAssetCompiler` turning shared-texture bushes and dense foliage into solid 12-tri green AABB cubes at LOD2; added `TEX_ALPHA_BY_HASH`, 4-point UV alpha checks, foliage hints, and boxy-furniture checks.
  - **New LOD Controls:** Added `Far Solid Box Proxies (LOD2 Cubes)` (default **OFF**; bumps `.umesh` v1 -> v2 so existing cube caches refresh automatically without re-compressing `.utex` textures), expanded `LOD0/LOD1` sliders to `72/160` tiles, and added `Lock Manual LOD Distances` to stop the governor overriding custom distances.
- **v4.2.0:**
  - **2D Atlas BC7/BC3 Disk Cache (`AtlasDiskCache`):** Asynchronously caches GPU-compressed 2D atlas mip chains (`ABCC` v1 with 64-sample content fingerprinting + CRC32 + quota pruning) under `%USERPROFILE%\Zomboid\ViewpointOptimizerCache\atlas_bc\`, allowing warm launches to upload pre-compressed textures straight to `GL_TEXTURE_2D`.
  - **Far & Micro-Prop Outline Culling (`OutlineOptimizer` + `pack_cull.comp`):** Suppresses silhouette FBO clears/draws/Gaussian blurs for distant small/non-targeted props while strictly preserving close (<14 tiles), player (`SELF`), and aimed/hovered (`TARGET`) outlines.
  - **MAIN Thread Intra-Frame Spike Pacer (`MainFramePacer`):** Time-slices `ChunkBuilds.buildBudget`, worker-cooked `ChunkBuilds.installCooked` bursts, and `FarWorld.update` within dynamic per-frame budgets to flatten `1% low` FPS hitches without dropping chunks.
  - **16 GB RAM Smart `TexSizeCap` & Dynamic `Pool.WALLS` (`224–256M`):** `Auto (by RAM & VRAM)` automatically caps >1024px 3D textures on `<= 16 GB RAM` systems to cut RAM/commit pressure by 75%, while High/Ultra systems scale `Pool.WALLS` up to `224–256 MiB` dynamically when wall allocations exceed 85%.
- **v4.1.4:**
  - Fixed `KeptShell` + `ShellCache` 28-byte quantized shell disk cache compatibility (`cells`, `bytes`, `read`, plus distinct 28B `ShellCache.key` fingerprint), eliminating the `ArrayIndexOutOfBoundsException: length 512` error so far-world shell blocks persist cleanly to disk across loads.
  - Added non-negative floor & VRAM limit protection for `Pool.PACKS` / `Pool.WALLS` (`applyPoolFloor`) so preset switches never produce negative `Pool.PACKS.cap()`.
  - Added non-blocking async buffered disk telemetry (`PZViewpointOptimizer-LogWriter`), delta-only `[MODS]`/`[MODS-LIST]` tracking, and zero-overhead `[SESSION]` rollups (`FPS avg/min/max`, `1% low`, `h20/h50`, bottleneck seconds, and RAM/Heap/VRAM/Texture peaks) in `PZViewpointOptimizer_telemetry.log`.
- **v4.1.3:**
  - Pure Java-native world-load, `SoftHeap` (`WORLD_LOAD -> STEADY`), upload hitch-shield, and 2s `BottleneckGovernor` / `DRS` fallback when joining saves or MP servers whose mod list omitted the Lua entrypoint.
  - Low-reclaim Watchdog GC stutter shield (`10` min backoff after 2 consecutive `< 128 MiB` committed heap reclaims; single-pass Watchdog `System.gc()`).
  - Added `[JVM]` collector/flag diagnostic header line to telemetry logs.
- **v4.1.1:** Preset-page quick 3D controls, mod-grouped per-pack live 3D manager, 2-card + collapsible Advanced UI simplification.
- **v4.1.0:** 3-phase Adaptive `SoftMaxHeapSize`, GL 4.3 Premul + Max-Alpha mipmap compute shader, Distant Zombie Pose Thinning & Speed-Adaptive Character Range, CPU Streaming Governor, Do-No-Harm Rollback/Parking, Auto AMD GPU Guard, early `RenderThread.init()` GL probe.

---

## Türkçe Özet / Kılavuz

**PZViewpointOptimizer (v4.2.4 Universal)**, **Project Zomboid Build 42 + Project Viewpoint** için hiçbir üçüncü parti model/doku barındırmadan çalışma anında çalışan, açık kaynaklı kapsamlı bir **RAM / VRAM / CPU / FPS optimizasyon modudur**.

- **Kurulum Sırası (Yalnızca Client):** `ZombieBuddy` -> `Viewpoint` -> `PZViewpointOptimizer`
- **Öne Çıkan Özellikler:**
  - **Akıllı RAM Kontrolü (`SoftMaxHeapSize` + `Watchdog`):** Açılışta ve dünya yüklenirken Java heap zirvesini (`BOOT -> WORLD_LOAD -> STEADY`) donanımınıza göre otomatik sınırlar; dövüş/sürüş takılmalarında belleği daraltmaz; heap'i küçültemeyen sistemlerde gereksiz Watchdog Full GC stutter'ını önler.
  - **Kayıpsız GPU Mipmap + BC7/BC3 Sıkıştırma:** Büyük sprite atlasları ve baked zemin katmanları CPU'da ekstra mipmap belleği harcamadan doğrudan ekran kartında (`OpenGL 4.3 Compute`) **Max-Alpha korumalı** (tel çit/yaprak erimesiz) BC7/BC3 formatına sıkıştırılır (~3.5–4x VRAM tasarrufu).
  - **Save / MP Lua Bağımsız Java Desteği:** Girdiğiniz mevcut kayıt veya MP sunucu mod listesinde unutulsa bile Java katmanı Governor, DRS ve SoftHeap fazlarını otomatik çalıştırır.
  - **Low Presette 3D Koruma & Tekil Paket Yöneticisi:** Viewpoint'in **Graphics -> Preset** ekranında hızlı aç/kapa kutucukları; **`Delete -> Optimizer -> 3D Model Packs`** menüsünde modlara göre gruplanmış tekil paket anahtarları (ör. *3D Fences açık, 3D Doors kapalı*).
  - **Do-No-Harm Governor & DRS:** GPU, RCPU, MAIN (`ChunkBuilds`/`FarWorld`) ve VRAM eksenlerini ayrı ayrı yönetir; işe yaramayan optimizasyon adımını `2–3s` sonra otomatik geri alıp park eder.
  - **Otomatik AMD GPU Koruması:** Sadece AMD/Radeon kartlarda pose senkron bariyeri ve dinamik sampler düzeltmesi uygular (NVIDIA/Intel'de sıfır ek yük).

---

## License

Released under the [MIT License](LICENSE).
