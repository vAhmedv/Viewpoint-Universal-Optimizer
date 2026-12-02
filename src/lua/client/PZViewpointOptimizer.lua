-- PZViewpointOptimizer v4.2.2 Universal Client Logic
-- Zero bundled model assets; transparently accelerates ALL Viewpoint 3D model packs.
-- All user settings live natively inside Viewpoint's Delete-key ImGui window (tab: Optimizer).

local function initUniversalOptimizer()
    if PZViewpointOptimizer and PZViewpointOptimizer.initEarlyRuntime then
        PZViewpointOptimizer.initEarlyRuntime()
    end
end
Events.OnGameBoot.Add(initUniversalOptimizer)
Events.OnGameStart.Add(initUniversalOptimizer)
initUniversalOptimizer()

-- 1. One-shot Startup GC Cleanup on Main Menu Enter
local function onMainMenuEnter()
    if PZViewpointOptimizer and PZViewpointOptimizer.triggerStartupGc then
        PZViewpointOptimizer.triggerStartupGc()
    end
end
Events.OnMainMenuEnter.Add(onMainMenuEnter)

-- 2. Post-Load Uncommit GC + 2-second Bottleneck-Aware Governor sampling
local worldLoadTickCounter = -1
local governorTickCounter = 0
local function onInGameTick()
    if worldLoadTickCounter >= 0 then
        worldLoadTickCounter = worldLoadTickCounter + 1
        if worldLoadTickCounter >= 180 then
            worldLoadTickCounter = -1
            if PZViewpointOptimizer and PZViewpointOptimizer.triggerWorldLoadGc then
                PZViewpointOptimizer.triggerWorldLoadGc()
            end
        end
    end

    governorTickCounter = governorTickCounter + 1
    if governorTickCounter >= 60 then
        governorTickCounter = 0
        if PZViewpointOptimizer and PZViewpointOptimizer.tickDynamicGovernor and getAverageFPS then
            local fps = getAverageFPS()
            if fps and fps > 0 then
                PZViewpointOptimizer.tickDynamicGovernor(fps)
            end
        end
    end
end

Events.OnGameStart.Add(function()
    if PZViewpointOptimizer and PZViewpointOptimizer.onWorldEntered then
        PZViewpointOptimizer.onWorldEntered()
    end
    worldLoadTickCounter = 0
    governorTickCounter = 0
    Events.OnTick.Remove(onInGameTick)
    Events.OnTick.Add(onInGameTick)
end)

print("[PZViewpointOptimizer] v4.2.2 Universal initialized (settings in Viewpoint Delete menu -> Optimizer tab).")
