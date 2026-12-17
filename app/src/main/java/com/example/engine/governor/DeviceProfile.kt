package com.example.engine.governor

import java.util.Locale

/**
 * Category 9 Phase 2 (P2.3): the GPU half of the capability plane.
 *
 * The governor's constructor can only reach CPU and RAM facts (`ThermalMonitor.detectLowEndDevice`),
 * because it is built on the main thread before any GL context exists. `GL_RENDERER` and
 * `GL_VENDOR` are readable only on the GL thread after `onSurfaceCreated`, so the GPU signal arrives
 * later — once per context generation, before the first quality plan is published — and refines the
 * capability plane one way: it may **lower** the ceiling, never raise it.
 *
 * ### Why this is a small, positively-matched table
 *
 * A wrong `LOW` costs real quality on a capable device, and a wrong `HIGH` would claim a guarantee
 * nothing checked. So [classify] only recognises families the engine has a reason to treat as
 * genuinely weak, and returns [GpuClass.UNKNOWN] for everything else — including every renderer
 * string it has never seen. `UNKNOWN` changes nothing, which is the project's standing policy for
 * a signal it cannot interpret (`latMs`, `UNAVAILABLE`, `residentRamMb`: absent over fabricated).
 *
 * [GpuClass.MID] exists so a later refinement can act on it; nothing consumes it today —
 * [PerformanceGovernor.applyDeviceProfile] acts only on [GpuClass.LOW].
 *
 * ### The startup probe is deliberately not here
 *
 * The audit's "measure-once startup probe" (render a known workload, time it, classify the GPU) is
 * **deferred, not forgotten**. It needs a GL context, compiled shaders and a settled pipeline —
 * exactly the window `ActivationTimer` measures — so it would spend the only hard reference budget
 * (LAT < 650 ms) to protect itself. It also cannot be trusted until D4 produces a number, because
 * there is no way to attribute the probe's cost to the activation budget it inflates. This class
 * therefore ships only the free signal: the renderer string.
 */
data class DeviceProfile(
    val renderer: String?,
    val vendor: String?,
    val gpuClass: GpuClass,
    val source: ProfileSource
) {

    enum class GpuClass {
        /** A recognised modern mobile GPU. No action: the ceiling is already the best tier. */
        HIGH,

        /** Reserved for a later refinement; no consumer today. */
        MID,

        /** A recognised weak GPU family. Lowers the capability ceiling to Tier B. */
        LOW,

        /** No usable signal. Changes nothing — never guess a device is weak. */
        UNKNOWN
    }

    enum class ProfileSource {
        /** Reserved: a measure-once probe (deferred — see the class KDoc). */
        PLATFORM_PROBE,

        /** `GL_RENDERER`/`GL_VENDOR` read on the GL thread at surface creation. */
        GL_PROBE,

        /** No context, no string, or the query failed. */
        FALLBACK
    }

    companion object {

        /** No signal: the profile that changes nothing. */
        val UNKNOWN = DeviceProfile(null, null, GpuClass.UNKNOWN, ProfileSource.FALLBACK)

        /**
         * Renderer families treated as low-end.
         *
         * Each entry is a family that is unambiguously old or low-tier for this engine's workload
         * (a 2014–2017 mobile GPU class). The list is intentionally short: an unrecognised renderer
         * is [GpuClass.UNKNOWN], not LOW, so the table can only ever be extended on evidence.
         */
        private val LOW_RENDERER_FAMILIES = listOf(
            "mali-400", "mali-450", "mali-t720", "mali-t760", "mali-t820", "mali-t830",
            "adreno (tm) 304", "adreno (tm) 305", "adreno (tm) 306", "adreno (tm) 308",
            "adreno (tm) 405", "adreno (tm) 418", "adreno (tm) 505", "adreno (tm) 506",
            "powervr rogue ge8"
        )

        /**
         * Recognised modern families. Only used to distinguish a known-capable GPU from an unknown
         * one for reporting; both leave the ceiling untouched.
         */
        private val HIGH_RENDERER_FAMILIES = listOf(
            "adreno (tm) 6", "adreno (tm) 7", "adreno (tm) 8",
            "mali-g", "powervr rogue ge9", "powervr rogue gt", "apple gpu", "xclipse"
        )

        /**
         * Classifies a renderer/vendor pair. Never guesses: only a recognised weak family yields
         * [GpuClass.LOW], and only a recognised modern family yields [GpuClass.HIGH].
         */
        fun classify(
            renderer: String?,
            vendor: String?,
            source: ProfileSource = ProfileSource.GL_PROBE
        ): DeviceProfile {
            val text = renderer?.trim()?.lowercase(Locale.US)
            if (text.isNullOrEmpty()) {
                return DeviceProfile(renderer, vendor, GpuClass.UNKNOWN, ProfileSource.FALLBACK)
            }
            val gpuClass = when {
                LOW_RENDERER_FAMILIES.any { text.contains(it) } -> GpuClass.LOW
                HIGH_RENDERER_FAMILIES.any { text.contains(it) } -> GpuClass.HIGH
                else -> GpuClass.UNKNOWN
            }
            return DeviceProfile(renderer, vendor, gpuClass, source)
        }
    }
}