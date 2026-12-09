package com.example.engine.render

/**
 * Category 8 device golden gate registry (audit §7.1, R2.1 → R6 table).
 *
 * The engine suite asserts the deterministic, headless half of each gate; the remaining checks
 * need a GPU/vendor device. This registry makes the gate list machine-checkable so a gate cannot
 * silently disappear or lose its owner/criteria. The runbook is
 * `docs/category8_device_golden_gates.md`.
 */
object DeviceGoldenGates {

    enum class Phase { R2_1, R2_2, R3, R4A, R4B, R5, R6, R7 }

    enum class Automation {
        /** A JVM test asserts part of the gate; a device still supplies the visual/GPU half. */
        CI_AND_DEVICE,

        /** Needs GPU counters/visual capture; no meaningful headless assertion. */
        DEVICE_ONLY
    }

    data class Gate(
        val id: String,
        val phase: Phase,
        val requirement: String,
        val passCriteria: String,
        val automation: Automation,
        val ciTests: List<String> = emptyList(),
        val deviceChecks: List<String> = emptyList()
    )

    val all: List<Gate> = listOf(
        Gate(
            id = "R2.1-overlay",
            phase = Phase.R2_1,
            requirement = "Overlay content is live-only and never enters the Capture target.",
            passCriteria = "Overlay is visible live; MP4 and still frames contain no overlay pixels.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R2LiveCaptureOverlayUnitTest"),
            deviceChecks = listOf(
                "Live preview shows the known-colour overlay sprite",
                "Recorded MP4 and captured still contain no overlay pixels"
            )
        ),
        Gate(
            id = "R2.1-native-overlay",
            phase = Phase.R2_1,
            requirement = "Overlay renders at native display resolution.",
            passCriteria = "1:1 texel match at display resolution; no blur.",
            automation = Automation.DEVICE_ONLY,
            deviceChecks = listOf(
                "1:1 texel test on text/marker at display resolution",
                "No scaling blur or offset"
            )
        ),
        Gate(
            id = "R2.2-capture-res",
            phase = Phase.R2_2,
            requirement = "Capture resolution is independent of preview resolution.",
            passCriteria = "720p preview -> 1080p record encodes 1080p with no stretch.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R2_2CaptureResolutionUnitTest"),
            deviceChecks = listOf(
                "Encoded MP4 reports 1080p from a 720p preview surface",
                "No stretch/distortion or aspect drift"
            )
        ),
        Gate(
            id = "R2.2-pacing",
            phase = Phase.R2_2,
            requirement = "Frame pacing stays within the agreed budget.",
            passCriteria = "Perfetto p50/p95 within the agreed baseline budget.",
            automation = Automation.DEVICE_ONLY,
            deviceChecks = listOf(
                "Perfetto sched/gfx/freq trace: p50 and p95 within budget",
                "Thermal throttling does not drop frames on a 10-minute run"
            )
        ),
        Gate(
            id = "R3-msaa",
            phase = Phase.R3,
            requirement = "MSAA is 3D-gated and matches live, video and still.",
            passCriteria = "Rotating 3D prop edge staircase improves >=30% at 4x; 2D filter has no delta; still matches live.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf(
                "com.example.Category8R3MsaaUnitTest",
                "com.example.Category8R3_1StillPhotoMsaaUnitTest"
            ),
            deviceChecks = listOf(
                "Edge-staircase metric on a rotating 3D prop at 4x vs disabled",
                "2D-only filter shows no frame-time delta",
                "Still EGL output has the same sample count/edge quality as live"
            )
        ),
        Gate(
            id = "R3-alpha",
            phase = Phase.R3,
            requirement = "Alpha survives the MSAA resolve.",
            passCriteria = "Translucent edges show no fringes or resolve artifacts.",
            automation = Automation.DEVICE_ONLY,
            deviceChecks = listOf(
                "Translucent-edge visual check after resolve",
                "No depth/colour artifacts on alpha-tested geometry"
            )
        ),
        Gate(
            id = "R4a-depth",
            phase = Phase.R4A,
            requirement = "Depth is sampleable and FBOs are complete (D24/D24S8).",
            passCriteria = "Depth read matches geometry; FBO complete.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R4DepthEarlyZUnitTest"),
            deviceChecks = listOf(
                "depthFade + D24S8 readback is correct",
                "glCheckFramebufferStatus reports COMPLETE for the depth-texture FBO"
            )
        ),
        Gate(
            id = "R4a-earlyz",
            phase = Phase.R4A,
            requirement = "Early-Z is preserved on the opaque path.",
            passCriteria = "Early-Z enabled; overdraw reduced >=20% vs R0.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R4DepthEarlyZUnitTest"),
            deviceChecks = listOf(
                "GPU profiler reports Early-Z enabled on the opaque pass",
                "Opaque overdraw on a multi-prop scene reduced >=20% vs R0"
            )
        ),
        Gate(
            id = "R4b-depthfade",
            phase = Phase.R4B,
            requirement = "Depth-consuming post effect matches scene depth.",
            passCriteria = "Visual depth fade matches the expected near/far falloff.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R4bDepthFadeUnitTest"),
            deviceChecks = listOf(
                "depthFade visual output follows the scene depth gradient",
                "Near/far params map to the visible falloff"
            )
        ),
        Gate(
            id = "R4b-opaque",
            phase = Phase.R4B,
            requirement = "Opaque path is discard-free.",
            passCriteria = "GPU profiler shows no discard on the opaque path.",
            automation = Automation.DEVICE_ONLY,
            deviceChecks = listOf(
                "GPU profiler: no discard instructions executed on opaque draws",
                "Early-Z remains enabled in opaques without alpha test"
            )
        ),
        Gate(
            id = "R5-taa",
            phase = Phase.R5,
            requirement = "Rigid-only TAA improves edges/shimmer without ghosting.",
            passCriteria = "Edge aliasing >=40% better and specular shimmer reduced vs MSAA-only; no ghosting on a static rigid scene.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R5TaaUnitTest"),
            deviceChecks = listOf(
                "Rotating rigid prop: edge aliasing and specular shimmer vs MSAA-only",
                "Static scene: no visible ghosting or history smear",
                "Velocity buffer: translating prop moves, static prop ~zero"
            )
        ),
        Gate(
            id = "R5-rigid",
            phase = Phase.R5,
            requirement = "Non-rigid content and occluders are excluded from TAA.",
            passCriteria = "Head turn shows no face smearing; a moving occluder does not drag the background face.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R5TaaUnitTest"),
            deviceChecks = listOf(
                "Head-turn test: face mesh/skinned/morph content shows no TAA ghosting",
                "Occluder drag test: background face does not smear behind the occluder"
            )
        ),
        Gate(
            id = "R6-fp16",
            phase = Phase.R6,
            requirement = "FP16 post/RT chains show no banding and reduce bandwidth.",
            passCriteria = "FP16 post output matches RGBA8 within the agreed threshold; bandwidth is lower.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R6HardeningUnitTest"),
            deviceChecks = listOf(
                "FP16 vs RGBA8 post output banding/ΔE comparison",
                "Memory bandwidth counter on the post chain"
            )
        ),
        Gate(
            id = "R6-astc",
            phase = Phase.R6,
            requirement = "ASTC assets load and render identically to PNG.",
            passCriteria = "Identical output at the same resolution; package/RAM reduction measured.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R6HardeningUnitTest"),
            deviceChecks = listOf(
                "ASTC vs PNG visual parity at the same resolution",
                "Package size / GPU memory reduction measured"
            )
        ),
        Gate(
            id = "R6-gles-guard",
            phase = Phase.R6,
            requirement = "GLES 3.0 devices are filtered at install time.",
            passCriteria = "Store filtering blocks GLES 2-only devices; unsupported extension paths fall back.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R6HardeningUnitTest"),
            deviceChecks = listOf(
                "Play install filter rejects a GLES 2.0-only device",
                "ASTC/half-float fallbacks engage without crashing"
            )
        ),
        Gate(
            id = "R7-oit",
            phase = Phase.R7,
            requirement = "Overlapping translucent props resolve order-independently in four peeled layers.",
            passCriteria = "OIT-on output is invariant to node order; OIT-off output is byte-identical to the R0 sorted baseline.",
            automation = Automation.CI_AND_DEVICE,
            ciTests = listOf("com.example.Category8R7OitUnitTest"),
            deviceChecks = listOf(
                "Rotate two intersecting translucent props: no order-dependent popping, ≤ 4 layers",
                "OIT-off golden comparison against the R0 renderOrder+z baseline",
                "Layer-target bandwidth and frame-time cost at 1080p with `oitLayers` enabled"
            )
        )
    )

    fun byId(id: String): Gate? = all.firstOrNull { it.id == id }

    fun forPhase(phase: Phase): List<Gate> = all.filter { it.phase == phase }

    /** Structural checks used by CI; returns an empty list when the registry is well-formed. */
    fun validate(): List<String> {
        val issues = ArrayList<String>()
        if (all.isEmpty()) issues.add("gate registry is empty")
        val seen = HashSet<String>()
        for (gate in all) {
            if (!seen.add(gate.id)) issues.add("duplicate gate id '${gate.id}'")
            if (gate.id.isBlank()) issues.add("gate has a blank id")
            if (gate.requirement.isBlank()) issues.add("gate '${gate.id}' has a blank requirement")
            if (gate.passCriteria.isBlank()) issues.add("gate '${gate.id}' has blank pass criteria")
            if (gate.deviceChecks.isEmpty()) issues.add("gate '${gate.id}' has no device check")
            if (gate.automation == Automation.CI_AND_DEVICE && gate.ciTests.isEmpty()) {
                issues.add("gate '${gate.id}' is CI_AND_DEVICE but lists no CI test")
            }
        }
        for (phase in Phase.values()) {
            if (all.none { it.phase == phase }) issues.add("phase $phase has no gate")
        }
        return issues
    }
}