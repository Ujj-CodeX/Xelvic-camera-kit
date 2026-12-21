package com.example.engine.debug

/**
 * Category 9 device golden gate registry (audit §9 Phase 5, plan P5.2).
 *
 * This is deliberately separate from [com.example.engine.render.DeviceGoldenGates], whose Category-8
 * gate list and phase enum are contract-pinned. It is pure data: no engine loop consumes it, and it
 * does not change rendering or governor behaviour.
 *
 * IDs, groups, automation, source scenarios, CI links and prerequisites are mirrored in
 * `tools/category9_gate_ids.json`; thresholds live only in that canonical file. Both the JVM test
 * ([com.example.Category9DeviceGoldenGateUnitTest]) and the Python tool test cross-check the two.
 */
object Category9GoldenGates {

    enum class Group { LATENCY, FRAME_BUDGET, MEMORY, THERMAL, STABILITY, ADAPTATION, PREREQUISITE }

    enum class Automation {
        /** A JVM test asserts the whole gate; no device check is required. */
        HEADLESS_ONLY,

        /** A headless test asserts part of the gate; a device supplies the measured/visual half. */
        CI_AND_DEVICE,

        /** Needs device evidence only. */
        DEVICE_ONLY,

        /** Cannot be evaluated yet; a named prerequisite blocks it. It can never be PASS today. */
        BLOCKED
    }

    data class Gate(
        val id: String,
        val group: Group,
        val requirement: String,
        val passCriteria: String,
        val automation: Automation,
        val sourceScenario: String,
        val ciTests: List<String> = emptyList(),
        val deviceChecks: List<String> = emptyList(),
        val prerequisites: List<String> = emptyList()
    )

    val all: List<Gate> = listOf(
        Gate(
            id = "C9-LAT",
            group = Group.LATENCY,
            requirement = "Cold-start lens activation time (LAT) is measured and inside the hard budget.",
            passCriteria = "Coldstart first presented frame reports availability MEASURED and latMs < 650 ms.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "coldstart",
            ciTests = listOf("com.example.Category9Phase0InstrumentationUnitTest"),
            deviceChecks = listOf(
                "First XelvicPhase0 report after a coldstart carries latMs with availability MEASURED",
                "latMs is finite and < 650 ms; n/a (NOT_ARMED/AWAITING_FIRST_FRAME) is NOT RUN, not PASS"
            )
        ),
        Gate(
            id = "C9-FRAME-P95",
            group = Group.FRAME_BUDGET,
            requirement = "Steady-state frame pacing meets the device-class budget.",
            passCriteria = "With pinned conditions and scripted input: p95 <= 33 ms (mid) or <= 16.6 ms (flagship); entry-level min FPS > 15 with the 30 FPS target recorded.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "steady",
            ciTests = listOf(
                "com.example.GovernorAndLightingE1UnitTest",
                "com.example.LatencyProbeUnitTest",
                "com.example.FrameIntervalEstimatorUnitTest"
            ),
            deviceChecks = listOf(
                "30 s steady capture per device class under pinned brightness/refresh/airplane conditions",
                "Trace Xelvic#frame p95 is authoritative; in-app report-window medians are the fallback and are labelled",
                "Entry-level capture reports min FPS > 15 and the 30 FPS target"
            )
        ),
        Gate(
            id = "C9-RAM",
            group = Group.MEMORY,
            requirement = "Resident RAM stays inside the 150 MB budget at steady state and across soak.",
            passCriteria = "residentRamMb <= 150 at steady/soak with the PSS decomposition recorded; unavailable readings are NOT RUN.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "steady",
            ciTests = listOf("com.example.Category9Phase0InstrumentationUnitTest"),
            deviceChecks = listOf(
                "residentRamMb max <= 150 MB in steady and soak captures",
                "meminfo before/mid/after PSS decomposition is present"
            )
        ),
        Gate(
            id = "C9-RT-BYTES",
            group = Group.MEMORY,
            requirement = "Engine-owned render-target bytes stay within the 128 MB RT contract; pressure trim reduces temp-pool bytes.",
            passCriteria = "Engine-owned RT bytes <= 128 MB at the live viewport and temp-pool bytes fall on memory pressure; named-target accounting limitations are recorded.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "steady",
            ciTests = listOf(
                "com.example.RtMemoryBudgetUnitTest",
                "com.example.Category9Phase3OwnerTargetsUnitTest",
                "com.example.GovernorPhase1ClosureUnitTest"
            ),
            deviceChecks = listOf(
                "engineOwnedGpuBytes / owner-target telemetry stays <= 128 MB across steady and soak",
                "Memory-pressure capture shows temp-pool trim; named-target limitations are recorded"
            )
        ),
        Gate(
            id = "C9-THERMAL-KNEE",
            group = Group.THERMAL,
            requirement = "Thermal transitions are attributable and do not shift frame p99 by more than one vsync.",
            passCriteria = "An observed thermal status change precedes the frame change and the p99 delta at the transition is <= one display vsync; otherwise NOT RUN.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "soak",
            ciTests = listOf("com.example.Category9Phase3ThermalPolicyUnitTest"),
            deviceChecks = listOf(
                "Soak capture contains a real thermal status transition with aligned frame data",
                "p99 shift at the transition is <= one display vsync"
            )
        ),
        Gate(
            id = "C9-NO-OSCILLATION",
            group = Group.STABILITY,
            requirement = "Borderline load settles without tier oscillation.",
            passCriteria = "The headless 41/30 ms borderline case settles without oscillating; steady/soak governor logs show no demote-promote thrash inside the hysteresis windows.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "steady",
            ciTests = listOf(
                "com.example.GovernorAndLightingE1UnitTest",
                "com.example.GovernorWarmupAndFloorUnitTest"
            ),
            deviceChecks = listOf(
                "Steady and soak governor logs record tier/step transitions and backoff",
                "No repeated demote then promote within the documented dwell/backoff windows"
            )
        ),
        Gate(
            id = "C9-AA-SHED",
            group = Group.ADAPTATION,
            requirement = "Sustained overload disables TAA then MSAA on the live path, with the OIT step before package-tier demotion.",
            passCriteria = "Live path resolves MSAA sample count 1 and TAA inactive after the AA steps; the OIT step fires before the package-tier step.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "recovery",
            ciTests = listOf(
                "com.example.GovernorLivePathAaUnitTest",
                "com.example.GovernorPhase1ClosureUnitTest"
            ),
            deviceChecks = listOf(
                "Recovery/overload capture shows TAA then MSAA shed on the live preview",
                "Frame cost A/B after AA/OIT shed (requires Category 8 device verification)"
            ),
            prerequisites = listOf("category8-device-verification")
        ),
        Gate(
            id = "C9-ANALYSIS-SHED",
            group = Group.ADAPTATION,
            requirement = "The configured analysis-size ladder reaches 256 px then the configured floor below 320 px.",
            passCriteria = "With minAnalysisLongEdgePx configured below 320, analysis long edge reaches 256 then 224; the default 320 floor remains deferred and is not claimed as shed.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "recovery",
            ciTests = listOf("com.example.GovernorPhase1ClosureUnitTest"),
            deviceChecks = listOf(
                "Overload capture reports analysis-size reduction toward the configured floor",
                "Default-floor-320 deferral is recorded, not reported as a below-320 PASS"
            )
        ),
        Gate(
            id = "C9-SOAK",
            group = Group.STABILITY,
            requirement = "The 10-minute sustained soak does not deteriorate.",
            passCriteria = "p99 at t = 10 min is within 10% of t = 0 across the 0/2/5/8/10 min segments (report-window medians; trace confirmation noted).",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "soak",
            ciTests = listOf("tools/test_analyze_soak.py"),
            deviceChecks = listOf(
                "10-minute soak bundle with segments at 0/2/5/8/10 min",
                "analyze_soak.py D14 passes on logcat reports; Perfetto traces confirm"
            )
        ),
        Gate(
            id = "C9-RECLAIM",
            group = Group.MEMORY,
            requirement = "No monotonic memory-reclaim ramp under sustained load.",
            passCriteria = "kswapd/direct-reclaim deltas do not rise monotonically across soak segments; UNAVAILABLE counters are NOT RUN.",
            automation = Automation.CI_AND_DEVICE,
            sourceScenario = "soak",
            ciTests = listOf("tools/test_analyze_soak.py"),
            deviceChecks = listOf(
                "Soak capture exposes readable kswapd/direct-reclaim counters",
                "Segment deltas do not rise monotonically; UNAVAILABLE on the device is NOT RUN"
            )
        ),
        Gate(
            id = "C9-PENDING-BUFFER",
            group = Group.STABILITY,
            requirement = "No 1<->2 pending-buffer oscillation destabilises present timing.",
            passCriteria = "BLOCKED: GLSurfaceView exposes no buffer-queue depth; never PASS until a queue-depth signal exists.",
            automation = Automation.BLOCKED,
            sourceScenario = "steady",
            ciTests = listOf("com.example.Category9Phase0InstrumentationUnitTest"),
            deviceChecks = listOf(
                "A buffer-queue depth signal is added and the 1<->2 oscillation is measured",
                "Until then the capture records the signal as UNAVAILABLE and the gate stays BLOCKED"
            ),
            prerequisites = listOf("buffer-queue-depth-signal")
        ),
        Gate(
            id = "C9-INSTR-OVERHEAD",
            group = Group.PREREQUISITE,
            requirement = "Instrumentation overhead stays within the reference claim and does not alter output.",
            passCriteria = "BLOCKED: no instrumentation-off build exists; requires cpuFrameMs p95 on/off within 2% (D2/D11) and an identical golden hash (D12).",
            automation = Automation.BLOCKED,
            sourceScenario = "steady",
            ciTests = listOf("com.example.Category9Phase0InstrumentationUnitTest"),
            deviceChecks = listOf(
                "Instrumentation-on vs instrumentation-off build: cpuFrameMs p95 within 2%",
                "Golden-image hash is identical between the two builds"
            ),
            prerequisites = listOf("instrumentation-off-build")
        )
    )

    fun byId(id: String): Gate? = all.firstOrNull { it.id == id }

    fun forGroup(group: Group): List<Gate> = all.filter { it.group == group }

    /** Structural checks used by CI; returns an empty list when the registry is well-formed. */
    fun validate(): List<String> {
        val issues = ArrayList<String>()
        if (all.isEmpty()) issues.add("gate registry is empty")
        val seen = HashSet<String>()
        for (gate in all) {
            if (gate.id.isBlank()) issues.add("gate has a blank id")
            if (!seen.add(gate.id)) issues.add("duplicate gate id '${gate.id}'")
            if (gate.requirement.isBlank()) issues.add("gate '${gate.id}' has a blank requirement")
            if (gate.passCriteria.isBlank()) issues.add("gate '${gate.id}' has blank pass criteria")
            if (gate.sourceScenario.isBlank()) issues.add("gate '${gate.id}' has a blank source scenario")
            for (test in gate.ciTests) {
                if (test.isBlank()) issues.add("gate '${gate.id}' lists a blank CI test")
            }
            for (check in gate.deviceChecks) {
                if (check.isBlank()) issues.add("gate '${gate.id}' lists a blank device check")
            }
            for (prerequisite in gate.prerequisites) {
                if (prerequisite.isBlank()) issues.add("gate '${gate.id}' lists a blank prerequisite")
            }
            if ((gate.automation == Automation.CI_AND_DEVICE || gate.automation == Automation.HEADLESS_ONLY) &&
                gate.ciTests.isEmpty()
            ) {
                issues.add("gate '${gate.id}' is ${gate.automation} but lists no CI test")
            }
            if (gate.automation != Automation.HEADLESS_ONLY && gate.deviceChecks.isEmpty()) {
                issues.add("gate '${gate.id}' has no device check")
            }
            if (gate.automation == Automation.BLOCKED && gate.prerequisites.isEmpty()) {
                issues.add("blocked gate '${gate.id}' names no prerequisite")
            }
        }
        for (group in Group.values()) {
            if (all.none { it.group == group }) issues.add("group $group has no gate")
        }
        return issues
    }
}
