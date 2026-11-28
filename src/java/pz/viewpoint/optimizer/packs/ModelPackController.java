package pz.viewpoint.optimizer.packs;

import imgui.ImGui;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import pz.viewpoint.optimizer.OptimizerConfig;
import pz.viewpoint.optimizer.OptimizerLiveSettings;
import viewpoint.platform.Graphics;
import viewpoint.platform.Owners;
import viewpoint.platform.SettingsWindow;
import viewpoint.render.PackModels;
import zombie.gameStates.ChooseGameInfo;

/**
 * Manages:
 * 1) Quick 3D Model Pack & Low-Preset controls directly inside Viewpoint's Preset card.
 * 2) Per-mod & per-pack live enable/disable toggles in Optimizer -> 3D Model Packs,
 *    with Main-Thread-safe ModelPacks.rebind(), PackModels.RETIRING cleanup on re-enable,
 *    and Zomboid/PZViewpointOptimizer_packs.properties persistence.
 */
public final class ModelPackController {

    private static final Path DEFAULT_STATE_PATH = Path.of(
        System.getProperty("user.home", "."),
        "Zomboid",
        "PZViewpointOptimizer_packs.properties"
    );

    private static final Set<String> disabledPackKeys = ConcurrentHashMap.newKeySet();
    private static final Set<String> previouslyActiveModIds = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean pendingRebind = new AtomicBoolean(false);
    private static volatile boolean stateLoaded = false;

    // Cached reflection into viewpoint.packs.ModelPacks, PackModels & SettingsPages
    private static volatile boolean packRefReady = false;
    private static Field fPacksList;
    private static Method mRebind;
    private static Field fPackModId, fPackManifest, fPackId, fPackName, fPackBinds, fPackModels, fPackGroups, fPackOn;
    private static Field fPackModelsRetiring;

    private static volatile boolean uiRefReady = false;
    private static Field fSettingsPagesShown;
    private static Method mGraphicsPageLeave;

    public static final class PackEntry {
        public final String key;
        public final String modId;
        public final String manifest;
        public final String displayName;
        public final int modelCount;
        public final int bindCount;
        public final boolean active;

        public PackEntry(String key, String modId, String manifest, String displayName, int modelCount, int bindCount, boolean active) {
            this.key = key;
            this.modId = modId;
            this.manifest = manifest;
            this.displayName = displayName;
            this.modelCount = modelCount;
            this.bindCount = bindCount;
            this.active = active;
        }
    }

    public static final class ModGroup {
        public final String modKey;
        public final String modName;
        public final List<PackEntry> packs;
        public final int activePacks;
        public final int totalModels;
        public final int totalBinds;

        public ModGroup(String modKey, String modName, List<PackEntry> packs, int activePacks, int totalModels, int totalBinds) {
            this.modKey = modKey;
            this.modName = modName;
            this.packs = packs;
            this.activePacks = activePacks;
            this.totalModels = totalModels;
            this.totalBinds = totalBinds;
        }

        public boolean anyActive() {
            return activePacks > 0;
        }

        public boolean allActive() {
            return !packs.isEmpty() && activePacks == packs.size();
        }
    }

    private static void ensurePackReflection() {
        if (packRefReady) {
            return;
        }
        synchronized (ModelPackController.class) {
            if (packRefReady) {
                return;
            }
            try {
                Class<?> mpCls = Class.forName("viewpoint.packs.ModelPacks");
                fPacksList = mpCls.getDeclaredField("packs");
                fPacksList.setAccessible(true);
                mRebind = mpCls.getDeclaredMethod("rebind");
                mRebind.setAccessible(true);

                Class<?> packCls = Class.forName("viewpoint.packs.ModelPacks$Pack");
                fPackModId = packCls.getDeclaredField("modId"); fPackModId.setAccessible(true);
                fPackManifest = packCls.getDeclaredField("manifest"); fPackManifest.setAccessible(true);
                fPackId = packCls.getDeclaredField("id"); fPackId.setAccessible(true);
                fPackName = packCls.getDeclaredField("name"); fPackName.setAccessible(true);
                fPackBinds = packCls.getDeclaredField("binds"); fPackBinds.setAccessible(true);
                fPackModels = packCls.getDeclaredField("models"); fPackModels.setAccessible(true);
                fPackGroups = packCls.getDeclaredField("groups"); fPackGroups.setAccessible(true);
                fPackOn = packCls.getDeclaredField("on"); fPackOn.setAccessible(true);
            } catch (Throwable t) {
                System.err.println("[PZViewpointOptimizer][Packs] Reflection init error: " + t.getMessage());
            }
            try {
                fPackModelsRetiring = PackModels.class.getDeclaredField("RETIRING");
                fPackModelsRetiring.setAccessible(true);
            } catch (Throwable t) {
                System.err.println("[PZViewpointOptimizer][Packs] PackModels.RETIRING reflection error: " + t.getMessage());
            }
            packRefReady = true;
        }
    }

    private static void ensureUiReflection() {
        if (uiRefReady) {
            return;
        }
        synchronized (ModelPackController.class) {
            if (uiRefReady) {
                return;
            }
            try {
                Class<?> spCls = Class.forName("viewpoint.platform.SettingsPages");
                fSettingsPagesShown = spCls.getDeclaredField("shown");
                fSettingsPagesShown.setAccessible(true);
                Class<?> gpCls = Class.forName("viewpoint.platform.GraphicsPage");
                mGraphicsPageLeave = gpCls.getDeclaredMethod("leave", Runnable.class);
                mGraphicsPageLeave.setAccessible(true);
            } catch (Throwable ignored) {}
            uiRefReady = true;
        }
    }

    public static String normalizeModKey(String modId) {
        String m = (modId != null) ? modId.trim().replace('\\', '/') : "";
        while (m.startsWith("/")) {
            m = m.substring(1);
        }
        return m;
    }

    public static String normalizePackKey(String modId, String id, String manifest) {
        String m = normalizeModKey(modId);
        String rawId = (id != null && !id.isBlank()) ? id.trim() : ((manifest != null) ? manifest.trim() : "");
        String i = rawId.replace('\\', '/');
        if (i.startsWith("media/")) {
            i = i.substring("media/".length());
        }
        if (!i.isEmpty() && !m.isEmpty() && i.startsWith(m + ":")) {
            return i;
        }
        return m.isEmpty() ? i : (i.isEmpty() ? m : (m + "::" + i));
    }

    public static boolean isPackKeyDisabled(String key) {
        return key != null && disabledPackKeys.contains(key);
    }

    public static void requestRebindOnMainThread() {
        pendingRebind.set(true);
    }

    public static boolean isRebindPending() {
        return pendingRebind.get();
    }

    /**
     * Executed on the game's Main Thread inside GuardPackRing so ModelPacks.rebind()
     * never races with PackGather/ChunkBuilds while toggling checkboxes in the ImGui render thread.
     */
    public static void flushPendingRebindIfNeeded() {
        if (pendingRebind.compareAndSet(true, false)) {
            triggerRebind();
        }
    }

    private static volatile int[] cachedPackStats = { 0, 0, 0, 0 };

    /**
     * Non-blocking snapshot of loaded Viewpoint 3D packs and models:
     * { totalPacks, activePacks, totalModels, activeModels }.
     * Falls back cleanly to last valid snapshot on ConcurrentModificationException.
     */
    @SuppressWarnings("unchecked")
    public static int[] snapshotPackStats() {
        ensurePackReflection();
        if (fPacksList == null || fPackModels == null || fPackOn == null) {
            return cachedPackStats;
        }
        try {
            Object rawList = fPacksList.get(null);
            if (!(rawList instanceof List<?> rawPacks)) {
                return cachedPackStats;
            }
            int totalPacks = 0, activePacks = 0, totalModels = 0, activeModels = 0;
            for (Object p : rawPacks) {
                if (p == null) continue;
                totalPacks++;
                Object rawModels = fPackModels.get(p);
                int models = (rawModels instanceof Map<?, ?> map) ? map.size() : 0;
                totalModels += models;
                if (fPackOn.getBoolean(p)) {
                    activePacks++;
                    activeModels += models;
                }
            }
            int[] snap = new int[] { totalPacks, activePacks, totalModels, activeModels };
            cachedPackStats = snap;
            return snap;
        } catch (ConcurrentModificationException ignored) {
            return cachedPackStats;
        } catch (Throwable ignored) {
            return cachedPackStats;
        }
    }

    public static void setPackEnabled(String key, boolean enabled, boolean persistAndRebind) {
        if (key == null || key.isBlank()) {
            return;
        }
        boolean changed = enabled ? disabledPackKeys.remove(key) : disabledPackKeys.add(key);
        if (changed && persistAndRebind) {
            savePersistedState();
            requestRebindOnMainThread();
        }
    }

    public static void setModEnabled(ModGroup group, boolean enabled) {
        if (group == null || group.packs.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (PackEntry p : group.packs) {
            boolean c = enabled ? disabledPackKeys.remove(p.key) : disabledPackKeys.add(p.key);
            changed |= c;
        }
        if (changed) {
            savePersistedState();
            requestRebindOnMainThread();
        }
    }

    public static void enableAllPacks() {
        enableAllPacks(true);
    }

    public static void enableAllPacks(boolean persistAndRebind) {
        boolean hadAny = !disabledPackKeys.isEmpty();
        disabledPackKeys.clear();
        if (persistAndRebind && hadAny) {
            savePersistedState();
            requestRebindOnMainThread();
        }
    }

    public static void disableAllPacks() {
        List<PackEntry> snapshot = snapshotPacks();
        boolean changed = false;
        for (PackEntry p : snapshot) {
            if (disabledPackKeys.add(p.key)) {
                changed = true;
            }
        }
        if (changed) {
            savePersistedState();
            requestRebindOnMainThread();
        }
    }

    public static void resetStateForTest() {
        disabledPackKeys.clear();
        previouslyActiveModIds.clear();
        pendingRebind.set(false);
        stateLoaded = false;
    }

    public static int getDisabledCount() {
        return disabledPackKeys.size();
    }

    public static void loadPersistedState() {
        if (stateLoaded) {
            return;
        }
        stateLoaded = true;
        loadFromPath(DEFAULT_STATE_PATH);
    }

    public static void savePersistedState() {
        saveToPath(DEFAULT_STATE_PATH);
    }

    public static void loadFromPath(Path path) {
        try {
            if (path == null || !Files.isRegularFile(path)) {
                return;
            }
            Properties props = new Properties();
            try (InputStream is = Files.newInputStream(path)) {
                props.load(is);
            }
            disabledPackKeys.clear();
            String raw = props.getProperty("disabledPacks", "");
            if (!raw.isEmpty()) {
                for (String token : raw.split("\\|\\|")) {
                    String t = token.trim();
                    if (!t.isEmpty()) {
                        disabledPackKeys.add(t);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void saveToPath(Path path) {
        try {
            if (path == null) {
                return;
            }
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Properties props = new Properties();
            List<String> sorted = new ArrayList<>(disabledPackKeys);
            sorted.sort(String::compareToIgnoreCase);
            props.setProperty("disabledPacks", String.join("||", sorted));
            try (OutputStream os = Files.newOutputStream(path)) {
                props.store(os, "PZViewpointOptimizer per-pack 3D model toggles");
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Removes a mod's owner token from PackModels.RETIRING so re-enabling a previously
     * disabled mod/pack loads and renders its GPU models cleanly without getting stuck retired.
     */
    @SuppressWarnings("unchecked")
    public static void clearRetiringForMod(String modId) {
        if (modId == null || modId.isEmpty()) {
            return;
        }
        ensurePackReflection();
        if (fPackModelsRetiring == null) {
            return;
        }
        try {
            Object raw = fPackModelsRetiring.get(null);
            if (raw instanceof Set<?> retiring) {
                retiring.remove(Owners.of(modId));
            }
        } catch (Throwable ignored) {}
    }

    /**
     * ByteBuddy @OnEnter(skipOn = true) on ModelPacks.put(Pack, ...).
     * Skips binding sprites for packs disabled by the user and clears Pack.on.
     */
    public static boolean shouldSkipPackInRebind(Object packObj) {
        if (packObj == null) {
            return false;
        }
        loadPersistedState();
        ensurePackReflection();
        try {
            String modId = (fPackModId != null) ? (String) fPackModId.get(packObj) : null;
            String id = (fPackId != null) ? (String) fPackId.get(packObj) : null;
            String manifest = (fPackManifest != null) ? (String) fPackManifest.get(packObj) : null;
            String key = normalizePackKey(modId, id, manifest);
            if (isPackKeyDisabled(key)) {
                if (fPackOn != null) {
                    fPackOn.setBoolean(packObj, false);
                }
                return true;
            }
            if (modId != null && !modId.isEmpty()) {
                previouslyActiveModIds.add(modId);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * ByteBuddy @OnExit on ModelPacks.rebind().
     * Clears RETIRING state for newly re-enabled mods and retires GPU models owned by
     * mods whose packs were all toggled OFF.
     */
    public static void onAfterRebind() {
        ensurePackReflection();
        if (fPacksList == null || fPackOn == null || fPackModId == null) {
            return;
        }
        try {
            Set<String> stillActiveMods = new HashSet<>();
            List<?> raw = (List<?>) fPacksList.get(null);
            if (raw != null) {
                for (int i = 0; i < raw.size(); i++) {
                    Object p = raw.get(i);
                    if (p != null && fPackOn.getBoolean(p)) {
                        String mid = (String) fPackModId.get(p);
                        if (mid != null && !mid.isEmpty()) {
                            stillActiveMods.add(mid);
                        }
                    }
                }
            }
            for (String activeMod : stillActiveMods) {
                clearRetiringForMod(activeMod);
                previouslyActiveModIds.add(activeMod);
            }

            if (previouslyActiveModIds.isEmpty()) {
                return;
            }
            List<String> toRetire = new ArrayList<>();
            for (String prevMod : previouslyActiveModIds) {
                if (!stillActiveMods.contains(prevMod)) {
                    toRetire.add(prevMod);
                }
            }
            for (String rm : toRetire) {
                previouslyActiveModIds.remove(rm);
                try {
                    PackModels.retire(Owners.of(rm));
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    public static void triggerRebind() {
        ensurePackReflection();
        if (mRebind == null) {
            return;
        }
        try {
            mRebind.invoke(null);
        } catch (Throwable t) {
            System.err.println("[PZViewpointOptimizer][Packs] ModelPacks.rebind() failed: " + t.getMessage());
        }
    }

    public static List<PackEntry> snapshotPacks() {
        loadPersistedState();
        ensurePackReflection();
        List<PackEntry> result = new ArrayList<>();
        if (fPacksList == null) {
            return result;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            result.clear();
            try {
                List<?> raw = (List<?>) fPacksList.get(null);
                if (raw == null || raw.isEmpty()) {
                    return result;
                }
                for (int i = 0; i < raw.size(); i++) {
                    Object p = raw.get(i);
                    if (p == null) continue;
                    String modId = safeStr((String) fPackModId.get(p));
                    String manifest = safeStr((String) fPackManifest.get(p));
                    String id = safeStr((String) fPackId.get(p));
                    String rawName = safeStr((String) fPackName.get(p));
                    Map<?, ?> models = (fPackModels != null) ? (Map<?, ?>) fPackModels.get(p) : null;
                    Map<?, ?> binds = (fPackBinds != null) ? (Map<?, ?>) fPackBinds.get(p) : null;
                    List<?> groups = (fPackGroups != null) ? (List<?>) fPackGroups.get(p) : null;
                    int modelCount = (models != null) ? models.size() : 0;
                    int bindCount = ((binds != null) ? binds.size() : 0) + ((groups != null) ? groups.size() : 0);
                    String key = normalizePackKey(modId, id, manifest);
                    boolean enabled = !isPackKeyDisabled(key);
                    String display = resolveDisplayName(modId, id, rawName, manifest);
                    result.add(new PackEntry(key, modId, manifest, display, modelCount, bindCount, enabled));
                }
                break;
            } catch (ConcurrentModificationException | IndexOutOfBoundsException retry) {
                // Concurrent pack registration; retry snapshot cleanly
            } catch (Throwable ignored) {
                break;
            }
        }
        return deduplicateEntries(result);
    }

    public static List<PackEntry> deduplicateEntries(List<PackEntry> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Map<String, PackEntry> unique = new LinkedHashMap<>(raw.size());
        for (PackEntry e : raw) {
            if (e == null || e.key == null || e.key.isEmpty()) continue;
            PackEntry prev = unique.get(e.key);
            if (prev == null || (e.modelCount + e.bindCount) > (prev.modelCount + prev.bindCount)) {
                unique.put(e.key, e);
            }
        }
        List<PackEntry> out = new ArrayList<>(unique.values());
        out.sort(Comparator.comparing(e -> e.displayName.toLowerCase(Locale.ROOT)));
        return out;
    }

    public static List<ModGroup> groupByMod(List<PackEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        Map<String, List<PackEntry>> grouped = new LinkedHashMap<>();
        for (PackEntry e : entries) {
            if (e == null) continue;
            String mKey = normalizeModKey(e.modId);
            if (mKey.isEmpty()) {
                mKey = e.key;
            }
            grouped.computeIfAbsent(mKey, k -> new ArrayList<>()).add(e);
        }
        List<ModGroup> out = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<PackEntry>> ge : grouped.entrySet()) {
            String mKey = ge.getKey();
            List<PackEntry> list = ge.getValue();
            list.sort(Comparator.comparing(e -> e.displayName.toLowerCase(Locale.ROOT)));
            int act = 0, mods = 0, bnds = 0;
            for (PackEntry p : list) {
                if (p.active) act++;
                mods += p.modelCount;
                bnds += p.bindCount;
            }
            String mName = resolveModDisplayName(mKey, list);
            out.add(new ModGroup(mKey, mName, list, act, mods, bnds));
        }
        out.sort(Comparator.comparing(g -> g.modName.toLowerCase(Locale.ROOT)));
        return out;
    }

    private static String resolveModDisplayName(String modKey, List<PackEntry> list) {
        try {
            ChooseGameInfo.Mod mod = ChooseGameInfo.getModDetails(modKey);
            if (mod == null && !modKey.startsWith("\\")) {
                mod = ChooseGameInfo.getModDetails("\\" + modKey);
            }
            if (mod != null && mod.getName() != null && !mod.getName().isBlank()) {
                return mod.getName().trim();
            }
        } catch (Throwable ignored) {}
        if (list.size() == 1) {
            return list.get(0).displayName;
        }
        String first = list.get(0).displayName;
        int comma = first.indexOf(',');
        if (comma > 3) {
            return first.substring(0, comma).trim();
        }
        return modKey;
    }

    private static String resolveDisplayName(String modId, String id, String rawName, String manifest) {
        String candidate = rawName;
        if (candidate.isEmpty() || candidate.equals(id) || candidate.contains(":") || candidate.contains("media/")) {
            try {
                ChooseGameInfo.Mod mod = ChooseGameInfo.getModDetails(modId);
                if (mod != null && mod.getName() != null && !mod.getName().isBlank()) {
                    candidate = mod.getName().trim();
                }
            } catch (Throwable ignored) {}
        }
        if (candidate.isEmpty()) {
            candidate = !modId.isEmpty() ? modId : (!id.isEmpty() ? id : manifest);
        }
        return candidate;
    }

    private static String safeStr(String s) {
        return (s != null) ? s.trim() : "";
    }

    /**
     * Drawn at @OnExit of viewpoint.platform.GraphicsPage.panel(...) inside Viewpoint's Preset card.
     */
    public static void drawGraphicsPresetQuickBox() {
        try {
            loadPersistedState();
            List<PackEntry> packs = snapshotPacks();
            int total = packs.size();
            int active = 0;
            for (PackEntry e : packs) {
                if (e.active) active++;
            }

            ImGui.spacing();
            ImGui.separator();
            ImGui.spacing();

            String title = (total > 0)
                ? ("Optimizer: 3D Model Packs (" + active + "/" + total + " active)")
                : "Optimizer: 3D Model Packs";
            ImGui.textUnformatted(title);

            boolean vpModelPacks = true;
            try { vpModelPacks = Graphics.MODEL_PACKS.get(); } catch (Throwable ignored) {}
            boolean allOn = OptimizerConfig.voxelModelsEnabled && vpModelPacks;
            if (ImGui.checkbox("All 3D Model Packs##vpo_all_packs", allOn)) {
                boolean next = !allOn;
                OptimizerConfig.voxelModelsEnabled = next;
                OptimizerLiveSettings.setVoxelModelsFromUi(next);
                try { Graphics.MODEL_PACKS.set(next); } catch (Throwable ignored) {}
                SettingsWindow.edited();
                requestRebindOnMainThread();
            }
            if (ImGui.isItemHovered()) {
                ImGui.setTooltip("Master switch to enable or disable all Viewpoint 3D model packs cleanly.");
            }

            boolean keepLow = OptimizerConfig.keepModelsOnLowPreset;
            if (ImGui.checkbox("Keep 3D Models on Low Preset##vpo_low_preset", keepLow)) {
                boolean next = !keepLow;
                OptimizerConfig.keepModelsOnLowPreset = next;
                OptimizerLiveSettings.setKeepModelsOnLowPresetFromUi(next);
                SettingsWindow.edited();
                requestRebindOnMainThread();
            }
            if (ImGui.isItemHovered()) {
                ImGui.setTooltip(
                    "Viewpoint's Low preset normally sets 3D model distance to 0 (all off).\n"
                        + "Keep this ON to still render 3D models on Low preset, or turn OFF to test Viewpoint's stock Low preset."
                );
            }

            ImGui.pushStyleColor(0, 0.72f, 0.76f, 0.82f, 1.0f);
            ImGui.textWrapped(
                "To toggle individual 3D mods/packs (e.g. 3D Fences ON, 3D Doors OFF), open 'Optimizer' in the left sidebar -> 3D Model Packs."
            );
            ImGui.popStyleColor();

            if (ImGui.smallButton("Open Optimizer -> 3D Model Packs##vpo_jump_opt")) {
                openOptimizerTab();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Drawn inside Delete -> Optimizer -> 3D Model Packs card.
     * Groups multi-pack mods under 1 master Mod checkbox + collapsible tree of sub-packs.
     */
    public static void drawOptimizerPackPanel() {
        try {
            loadPersistedState();
            List<PackEntry> packs = snapshotPacks();
            List<ModGroup> groups = groupByMod(packs);
            int total = packs.size();
            int active = 0;
            for (PackEntry e : packs) {
                if (e.active) active++;
            }

            ImGui.spacing();
            ImGui.separator();
            ImGui.spacing();

            ImGui.textUnformatted("3D Model Packs by Mod (" + active + "/" + total + " packs across " + groups.size() + " mods):");
            ImGui.sameLine();
            if (ImGui.smallButton("Enable All##vpo_packs_on")) {
                enableAllPacks(true);
                SettingsWindow.edited();
            }
            ImGui.sameLine();
            if (ImGui.smallButton("Disable All##vpo_packs_off")) {
                disableAllPacks();
                SettingsWindow.edited();
            }

            if (groups.isEmpty()) {
                ImGui.pushStyleColor(0, 0.72f, 0.76f, 0.82f, 1.0f);
                ImGui.textWrapped(
                    "No Viewpoint 3D model packs loaded yet. Enable 3D model pack mods (e.g. 3D Fences, 3D Doors) to toggle each mod or pack individually here."
                );
                ImGui.popStyleColor();
                return;
            }

            for (ModGroup g : groups) {
                if (g.packs.size() == 1) {
                    PackEntry p = g.packs.get(0);
                    boolean cur = p.active;
                    if (ImGui.checkbox(g.modName + "##vpo_pack_" + p.key, cur)) {
                        setPackEnabled(p.key, !cur, true);
                        SettingsWindow.edited();
                    }
                    if (ImGui.isItemHovered()) {
                        ImGui.setTooltip("Mod: " + p.modId + "\nManifest: " + p.manifest + "\nKey: " + p.key);
                    }
                    ImGui.sameLine();
                    ImGui.pushStyleColor(0, 0.65f, 0.69f, 0.76f, 1.0f);
                    ImGui.textUnformatted("(" + p.modelCount + " models, " + p.bindCount + " sprites)");
                    ImGui.popStyleColor();
                } else {
                    boolean allModOn = g.allActive();
                    if (ImGui.checkbox("##vpo_mod_" + g.modKey, allModOn)) {
                        setModEnabled(g, !allModOn);
                        SettingsWindow.edited();
                    }
                    if (ImGui.isItemHovered()) {
                        ImGui.setTooltip("Toggle ALL " + g.packs.size() + " packs in mod '" + g.modName + "' on or off.");
                    }
                    ImGui.sameLine();
                    String nodeLabel = g.modName + " (" + g.activePacks + "/" + g.packs.size() + " packs, " + g.totalModels + " models)##vpo_modtree_" + g.modKey;
                    if (ImGui.treeNode(nodeLabel)) {
                        for (PackEntry p : g.packs) {
                            boolean cur = p.active;
                            if (ImGui.checkbox(p.displayName + "##vpo_pack_" + p.key, cur)) {
                                setPackEnabled(p.key, !cur, true);
                                SettingsWindow.edited();
                            }
                            if (ImGui.isItemHovered()) {
                                ImGui.setTooltip("Manifest: " + p.manifest + "\nKey: " + p.key);
                            }
                            ImGui.sameLine();
                            ImGui.pushStyleColor(0, 0.65f, 0.69f, 0.76f, 1.0f);
                            ImGui.textUnformatted("(" + p.modelCount + " models, " + p.bindCount + " sprites)");
                            ImGui.popStyleColor();
                        }
                        ImGui.treePop();
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void openOptimizerTab() {
        ensureUiReflection();
        if (fSettingsPagesShown == null) {
            return;
        }
        Runnable switchTask = () -> {
            try {
                fSettingsPagesShown.set(null, "Optimizer");
            } catch (Throwable ignored) {}
        };
        try {
            if (mGraphicsPageLeave != null) {
                mGraphicsPageLeave.invoke(null, switchTask);
                return;
            }
        } catch (Throwable ignored) {}
        switchTask.run();
    }

    private ModelPackController() {}
}
