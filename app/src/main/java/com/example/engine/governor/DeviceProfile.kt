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
 * [GpuClass.ENTRY] (WS-1) is a positively matched entry-tier modern GPU (Adreno 6xx low tokens,
 * Mali-G5x/G31). It selects the **initial** quality tier (Tier B) only and never lowers the ceiling:
 * Tier A stays attainable on evidence. [GpuClass.LOW] is a genuinely weak pre-2018 GPU family and
 * lowers the capability ceiling one-way to Tier B. [GpuClass.MID] exists so a later refinement can
 * act on it; nothing consumes it today.
 *
 * The family tables match exact model tokens rather than broad prefixes: "adreno (tm) 6" and
 * "mali-g" previously swept entry GPUs into [GpuClass.HIGH]. Anything not explicitly listed is
 * [GpuClass.UNKNOWN].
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

        /**
         * A recognised entry-tier modern GPU. Selects starting Tier B when the device otherwise
         * started at A; does **not** lower the capability ceiling — Tier A remains attainable.
         */
        ENTRY,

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
         * Positively matched entry-tier modern GPU tokens (WS-1): Adreno 6xx low tiers and
         * Mali-G5x/G31. Exact model tokens, never a family prefix. These select starting Tier B
         * only; they never lower the capability ceiling.
         */
        private val ENTRY_RENDERER_FAMILIES = listOf(
            "adreno (tm) 610", "adreno (tm) 612", "adreno (tm) 613",
            "adreno (tm) 616", "adreno (tm) 619",
            "mali-g31", "mali-g51", "mali-g52", "mali-g57"
        )

        /**
         * Recognised capable modern families. Exact model tokens rather than broad prefixes
         * ("adreno (tm) 6", "mali-g" previously swept entry GPUs into HIGH). Only used to
         * distinguish a known-capable GPU from an unknown one for reporting; both leave the ceiling
         * untouched.
         */
        private val HIGH_RENDERER_FAMILIES = listOf(
            "adreno (tm) 640", "adreno (tm) 642", "adreno (tm) 650", "adreno (tm) 660",
            "adreno (tm) 662", "adreno (tm) 670", "adreno (tm) 675", "adreno (tm) 680",
            "adreno (tm) 685", "adreno (tm) 690", "adreno (tm) 7", "adreno (tm) 8",
            "mali-g76", "mali-g77", "mali-g78", "mali-g610", "mali-g615", "mali-g620",
            "mali-g710", "mali-g715", "mali-g720", "immortalis",
            "powervr rogue ge9", "powervr rogue gt", "apple gpu", "xclipse"
        )

        /**
         * Classifies a renderer/vendor pair. Never guesses: only a recognised weak family yields
         * [GpuClass.LOW], only a recognised entry family yields [GpuClass.ENTRY], and only a
         * recognised capable family yields [GpuClass.HIGH].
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
                ENTRY_RENDERER_FAMILIES.any { text.contains(it) } -> GpuClass.ENTRY
                HIGH_RENDERER_FAMILIES.any { text.contains(it) } -> GpuClass.HIGH
                else -> GpuClass.UNKNOWN
            }
            return DeviceProfile(renderer, vendor, gpuClass, source)
        }
    }
}