package com.example.engine.capability

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.example.BuildConfig
import com.example.engine.governor.DeviceProfile
import com.example.engine.governor.ThermalMonitor
import com.example.engine.pkg.UvRegistry

/** Free, non-blocking probe inputs. Null means the platform could not provide the signal. */
data class ProbeInputs(
    val renderer: String? = null,
    val vendor: String? = null,
    val cpuCoreCount: Int? = null,
    val totalRamBytes: Long? = null,
    val lowRamDevice: Boolean? = null,
    val memoryClassMb: Int? = null,
    val hasCamera: Boolean? = null,
    val displayMaxRefreshHz: Float? = null,
    val requiredGlEsVersion: String? = null,
    val thermalStatusApiSupported: Boolean? = null,
    val thermalHeadroomApiSupported: Boolean? = null
)

fun interface CapabilityProbe {
    fun capture(keys: CapabilityCompatibilityKeys, nowMs: Long): DeviceCapabilitySnapshot
}

/**
 * Builds a typed snapshot from free platform/GL signals. It never runs a synthetic workload and
 * never invents a numeric performance index or threshold.
 */
object DeviceCapabilitySnapshotBuilder {

    fun build(
        inputs: ProbeInputs,
        keys: CapabilityCompatibilityKeys,
        nowMs: Long
    ): DeviceCapabilitySnapshot {
        val gpuClass = classifyGpu(inputs.renderer, inputs.vendor, nowMs)

        val entryClass = if (inputs.totalRamBytes != null &&
            inputs.cpuCoreCount != null &&
            inputs.lowRamDevice != null
        ) {
            CapabilityReading.estimated(
                ThermalMonitor.isEntryDevice(
                    totalRamBytes = inputs.totalRamBytes,
                    cores = inputs.cpuCoreCount,
                    isLowRamDevice = inputs.lowRamDevice
                ),
                "ThermalMonitor.isEntryDevice",
                nowMs
            )
        } else {
            CapabilityReading.unavailable("RAM/core/low-RAM signal incomplete", nowMs)
        }

        return DeviceCapabilitySnapshot(
            schemaVersion = DeviceCapabilitySnapshot.CURRENT_SCHEMA_VERSION,
            capturedAtMs = nowMs,
            compatibilityKeys = keys,
            graphics = GraphicsCapability(
                renderer = inputs.renderer?.takeIf { it.isNotBlank() }?.let {
                    CapabilityReading.measured(it, "GL_RENDERER", nowMs)
                } ?: CapabilityReading.unavailable("GL_RENDERER not probed", nowMs),
                vendor = inputs.vendor?.takeIf { it.isNotBlank() }?.let {
                    CapabilityReading.measured(it, "GL_VENDOR", nowMs)
                } ?: CapabilityReading.unavailable("GL_VENDOR not probed", nowMs),
                gpuClass = gpuClass,
                requiredGlEsVersion = inputs.requiredGlEsVersion?.takeIf { it.isNotBlank() }?.let {
                    CapabilityReading.estimated(it, "ActivityManager.deviceConfigurationInfo", nowMs)
                } ?: CapabilityReading.unavailable("GLES version not reported", nowMs)
            ),
            compute = ComputeCapability(
                cpuCoreCount = inputs.cpuCoreCount?.let {
                    CapabilityReading.measured(it, "Runtime.availableProcessors", nowMs)
                } ?: CapabilityReading.unavailable("CPU core count unavailable", nowMs),
                lowRamDevice = inputs.lowRamDevice?.let {
                    CapabilityReading.measured(it, "ActivityManager.isLowRamDevice", nowMs)
                } ?: CapabilityReading.unavailable("low-RAM flag unavailable", nowMs),
                entryDeviceClass = entryClass,
                inferenceDelegate = CapabilityReading.unavailable(
                    "delegate selection is a session fact, not a stable probe",
                    nowMs
                )
            ),
            memory = MemoryCapability(
                totalRamBytes = inputs.totalRamBytes?.let {
                    CapabilityReading.measured(it, "ActivityManager.MemoryInfo.totalMem", nowMs)
                } ?: CapabilityReading.unavailable("total RAM unavailable", nowMs),
                memoryClassMb = inputs.memoryClassMb?.let {
                    CapabilityReading.measured(it, "ActivityManager.memoryClass", nowMs)
                } ?: CapabilityReading.unavailable("memory class unavailable", nowMs)
            ),
            cameraDisplay = CameraDisplayCapability(
                hasCamera = inputs.hasCamera?.let {
                    CapabilityReading.measured(it, "PackageManager.FEATURE_CAMERA_ANY", nowMs)
                } ?: CapabilityReading.unavailable("camera feature query unavailable", nowMs),
                displayMaxRefreshHz = inputs.displayMaxRefreshHz?.takeIf { it.isFinite() && it > 0f }?.let {
                    CapabilityReading.measured(it, "Display.Mode.refreshRate", nowMs)
                } ?: CapabilityReading.unavailable("display refresh unavailable", nowMs)
            ),
            thermal = ThermalCapability(
                thermalStatusApiSupported = inputs.thermalStatusApiSupported?.let {
                    CapabilityReading.measured(it, "Build.VERSION.SDK_INT", nowMs)
                } ?: CapabilityReading.unavailable("thermal API support unavailable", nowMs),
                thermalHeadroomApiSupported = inputs.thermalHeadroomApiSupported?.let {
                    CapabilityReading.measured(it, "Build.VERSION.SDK_INT", nowMs)
                } ?: CapabilityReading.unavailable("thermal headroom API support unavailable", nowMs)
            )
        )
    }

    fun classifyGpu(
        renderer: String?,
        vendor: String?,
        nowMs: Long
    ): CapabilityReading<GpuCapabilityClass> {
        val text = renderer?.takeIf { it.isNotBlank() }
            ?: return CapabilityReading.unavailable("GL_RENDERER not probed", nowMs)
        val profile = DeviceProfile.classify(text, vendor, DeviceProfile.ProfileSource.GL_PROBE)
        return CapabilityReading.estimated(
            mapGpuClass(profile.gpuClass),
            "DeviceProfile.classify",
            nowMs
        )
    }

    private fun mapGpuClass(gpuClass: DeviceProfile.GpuClass): GpuCapabilityClass = when (gpuClass) {
        DeviceProfile.GpuClass.HIGH -> GpuCapabilityClass.HIGH
        DeviceProfile.GpuClass.MID -> GpuCapabilityClass.MID
        DeviceProfile.GpuClass.LOW -> GpuCapabilityClass.LOW
        DeviceProfile.GpuClass.ENTRY -> GpuCapabilityClass.ENTRY
        DeviceProfile.GpuClass.UNKNOWN -> GpuCapabilityClass.UNKNOWN
    }
}

/** Android collector: only free platform/GL-adjacent queries; never a benchmark. */
class AndroidCapabilityProbe(private val context: Context) : CapabilityProbe {

    override fun capture(keys: CapabilityCompatibilityKeys, nowMs: Long): DeviceCapabilitySnapshot {
        val activityManager = runCatching {
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }.getOrNull()

        val lowRam = activityManager?.let { runCatching { it.isLowRamDevice }.getOrNull() }
        val totalRam = activityManager?.let {
            runCatching {
                val info = ActivityManager.MemoryInfo()
                it.getMemoryInfo(info)
                info.totalMem
            }.getOrNull()
        }
        val memoryClass = activityManager?.let { runCatching { it.memoryClass }.getOrNull() }
        val cores = runCatching { Runtime.getRuntime().availableProcessors() }.getOrNull()
        val hasCamera = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        }.getOrNull()
        val refreshHz = runCatching {
            val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            manager?.getDisplay(Display.DEFAULT_DISPLAY)?.mode?.refreshRate
        }.getOrNull()
        val requiredGlEs = activityManager?.let {
            runCatching {
                val req = it.deviceConfigurationInfo.reqGlEsVersion
                if (req > 0) "${(req shr 16) and 0xffff}.${req and 0xffff}" else null
            }.getOrNull()
        }

        return DeviceCapabilitySnapshotBuilder.build(
            inputs = ProbeInputs(
                cpuCoreCount = cores,
                totalRamBytes = totalRam,
                lowRamDevice = lowRam,
                memoryClassMb = memoryClass,
                hasCamera = hasCamera,
                displayMaxRefreshHz = refreshHz,
                requiredGlEsVersion = requiredGlEs,
                thermalStatusApiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                thermalHeadroomApiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ),
            keys = keys,
            nowMs = nowMs
        )
    }
}

object AndroidCapabilityKeys {
    fun current(@Suppress("UNUSED_PARAMETER") context: Context): CapabilityCompatibilityKeys =
        CapabilityCompatibilityKeys(
            engineVersion = BuildConfig.VERSION_NAME,
            packageSchemaVersion = DeviceCapabilitySnapshot.CURRENT_PACKAGE_SCHEMA_VERSION,
            modelVersion = UvRegistry.PINNED_MODEL_SHA256,
            topologyId = UvRegistry.TOPOLOGY_ID,
            osSdkInt = Build.VERSION.SDK_INT,
            glRenderer = null,
            glVendor = null,
            deviceModel = Build.MODEL ?: "unknown",
            socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Build.SOC_MODEL ?: "unknown"
            } else {
                Build.HARDWARE ?: "unknown"
            },
            appVersionCode = BuildConfig.VERSION_CODE
        )
}
