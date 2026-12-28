package com.example.engine.capability

import android.content.Context
import com.example.engine.debug.MetricAvailability
import org.json.JSONObject

/** Persistence boundary for the stable capability snapshot; injectable for headless tests. */
interface CapabilityCacheStorage {
    fun read(): String?
    fun write(json: String)
    fun clear()
}

class SharedPreferencesCapabilityStorage(context: Context) : CapabilityCacheStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(KEY, null)

    override fun write(json: String) {
        prefs.edit().putString(KEY, json).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private companion object {
        const val PREFS_NAME = "xelvic_device_capability"
        const val KEY = "snapshot_v1"
    }
}

class InMemoryCapabilityStorage(initialJson: String? = null) : CapabilityCacheStorage {
    var json: String? = initialJson
        private set

    override fun read(): String? = json

    override fun write(json: String) {
        this.json = json
    }

    override fun clear() {
        json = null
    }
}

/**
 * Stable capability cache with version-aware invalidation.
 *
 * A cache hit requires the same snapshot schema version and matching [CapabilityCompatibilityKeys]
 * (engine/model/OS/device/driver; GL renderer/vendor are wildcard only until the GL probe reports
 * them). Any mismatch or malformed payload clears the cache and returns null.
 */
class DeviceCapabilityStore(
    private val storage: CapabilityCacheStorage,
    initialKeys: CapabilityCompatibilityKeys
) {
    @Volatile
    var currentKeys: CapabilityCompatibilityKeys = initialKeys
        private set

    @Synchronized
    fun updateKeys(keys: CapabilityCompatibilityKeys) {
        currentKeys = keys
    }

    @Synchronized
    fun loadOrNull(): DeviceCapabilitySnapshot? {
        val raw = storage.read() ?: return null
        val snapshot = try {
            DeviceCapabilityCodec.decode(raw)
        } catch (_: Throwable) {
            storage.clear()
            return null
        }
        if (snapshot.schemaVersion != DeviceCapabilitySnapshot.CURRENT_SCHEMA_VERSION ||
            !snapshot.compatibilityKeys.matchesCurrent(currentKeys)
        ) {
            storage.clear()
            return null
        }
        return snapshot
    }

    @Synchronized
    fun save(snapshot: DeviceCapabilitySnapshot) {
        storage.write(DeviceCapabilityCodec.encode(snapshot))
    }

    @Synchronized
    fun clear() {
        storage.clear()
    }
}

internal object DeviceCapabilityCodec {

    fun encode(snapshot: DeviceCapabilitySnapshot): String = JSONObject().apply {
        put("schemaVersion", snapshot.schemaVersion)
        put("capturedAtMs", snapshot.capturedAtMs)
        put("compatibilityKeys", encodeKeys(snapshot.compatibilityKeys))
        put("graphics", JSONObject().apply {
            put("renderer", encodeReading(snapshot.graphics.renderer))
            put("vendor", encodeReading(snapshot.graphics.vendor))
            put("gpuClass", encodeReading(snapshot.graphics.gpuClass))
            put("requiredGlEsVersion", encodeReading(snapshot.graphics.requiredGlEsVersion))
        })
        put("compute", JSONObject().apply {
            put("cpuCoreCount", encodeReading(snapshot.compute.cpuCoreCount))
            put("lowRamDevice", encodeReading(snapshot.compute.lowRamDevice))
            put("entryDeviceClass", encodeReading(snapshot.compute.entryDeviceClass))
            put("inferenceDelegate", encodeReading(snapshot.compute.inferenceDelegate))
        })
        put("memory", JSONObject().apply {
            put("totalRamBytes", encodeReading(snapshot.memory.totalRamBytes))
            put("memoryClassMb", encodeReading(snapshot.memory.memoryClassMb))
        })
        put("cameraDisplay", JSONObject().apply {
            put("hasCamera", encodeReading(snapshot.cameraDisplay.hasCamera))
            put("displayMaxRefreshHz", encodeReading(snapshot.cameraDisplay.displayMaxRefreshHz))
        })
        put("thermal", JSONObject().apply {
            put("thermalStatusApiSupported", encodeReading(snapshot.thermal.thermalStatusApiSupported))
            put("thermalHeadroomApiSupported", encodeReading(snapshot.thermal.thermalHeadroomApiSupported))
        })
    }.toString()

    fun decode(json: String): DeviceCapabilitySnapshot {
        val root = JSONObject(json)
        return DeviceCapabilitySnapshot(
            schemaVersion = root.getInt("schemaVersion"),
            capturedAtMs = root.getLong("capturedAtMs"),
            compatibilityKeys = decodeKeys(root.getJSONObject("compatibilityKeys")),
            graphics = root.getJSONObject("graphics").let {
                GraphicsCapability(
                    renderer = decodeReading(it.optJSONObject("renderer")) { v -> v as String },
                    vendor = decodeReading(it.optJSONObject("vendor")) { v -> v as String },
                    gpuClass = decodeReading(it.optJSONObject("gpuClass")) { v ->
                        GpuCapabilityClass.valueOf(v as String)
                    },
                    requiredGlEsVersion = decodeReading(it.optJSONObject("requiredGlEsVersion")) { v -> v as String }
                )
            },
            compute = root.getJSONObject("compute").let {
                ComputeCapability(
                    cpuCoreCount = decodeReading(it.optJSONObject("cpuCoreCount")) { v -> (v as Number).toInt() },
                    lowRamDevice = decodeReading(it.optJSONObject("lowRamDevice")) { v -> v as Boolean },
                    entryDeviceClass = decodeReading(it.optJSONObject("entryDeviceClass")) { v -> v as Boolean },
                    inferenceDelegate = decodeReading(it.optJSONObject("inferenceDelegate")) { v -> v as String }
                )
            },
            memory = root.getJSONObject("memory").let {
                MemoryCapability(
                    totalRamBytes = decodeReading(it.optJSONObject("totalRamBytes")) { v -> (v as Number).toLong() },
                    memoryClassMb = decodeReading(it.optJSONObject("memoryClassMb")) { v -> (v as Number).toInt() }
                )
            },
            cameraDisplay = root.getJSONObject("cameraDisplay").let {
                CameraDisplayCapability(
                    hasCamera = decodeReading(it.optJSONObject("hasCamera")) { v -> v as Boolean },
                    displayMaxRefreshHz = decodeReading(it.optJSONObject("displayMaxRefreshHz")) { v ->
                        (v as Number).toFloat()
                    }
                )
            },
            thermal = root.getJSONObject("thermal").let {
                ThermalCapability(
                    thermalStatusApiSupported = decodeReading(it.optJSONObject("thermalStatusApiSupported")) { v ->
                        v as Boolean
                    },
                    thermalHeadroomApiSupported = decodeReading(it.optJSONObject("thermalHeadroomApiSupported")) { v ->
                        v as Boolean
                    }
                )
            }
        )
    }

    private fun encodeKeys(keys: CapabilityCompatibilityKeys): JSONObject = JSONObject().apply {
        put("engineVersion", keys.engineVersion)
        put("packageSchemaVersion", keys.packageSchemaVersion)
        put("modelVersion", keys.modelVersion)
        put("topologyId", keys.topologyId)
        put("osSdkInt", keys.osSdkInt)
        keys.glRenderer?.let { put("glRenderer", it) }
        keys.glVendor?.let { put("glVendor", it) }
        put("deviceModel", keys.deviceModel)
        put("socModel", keys.socModel)
        put("appVersionCode", keys.appVersionCode)
    }

    private fun decodeKeys(obj: JSONObject): CapabilityCompatibilityKeys = CapabilityCompatibilityKeys(
        engineVersion = obj.getString("engineVersion"),
        packageSchemaVersion = obj.getString("packageSchemaVersion"),
        modelVersion = obj.getString("modelVersion"),
        topologyId = obj.getString("topologyId"),
        osSdkInt = obj.getInt("osSdkInt"),
        glRenderer = if (obj.has("glRenderer") && !obj.isNull("glRenderer")) obj.getString("glRenderer") else null,
        glVendor = if (obj.has("glVendor") && !obj.isNull("glVendor")) obj.getString("glVendor") else null,
        deviceModel = obj.getString("deviceModel"),
        socModel = obj.getString("socModel"),
        appVersionCode = obj.getInt("appVersionCode")
    )

    private fun encodeReading(reading: CapabilityReading<*>): JSONObject = JSONObject().apply {
        put("availability", reading.availability.name)
        put("source", reading.source)
        put("observedAtMs", reading.observedAtMs)
        if (reading.availability != MetricAvailability.UNAVAILABLE && reading.value != null) {
            val value = when (val raw = reading.value) {
                is Enum<*> -> raw.name
                is Float -> raw.toDouble()
                else -> raw
            }
            put("value", value)
        }
    }

    private fun <T> decodeReading(obj: JSONObject?, decodeValue: (Any) -> T): CapabilityReading<T> {
        if (obj == null) return CapabilityReading.unavailable("missing cache field")
        val availability = try {
            MetricAvailability.valueOf(obj.optString("availability", MetricAvailability.UNAVAILABLE.name))
        } catch (_: Throwable) {
            MetricAvailability.UNAVAILABLE
        }
        val source = obj.optString("source", "cache")
        val observedAtMs = obj.optLong("observedAtMs", 0L)
        if (availability == MetricAvailability.UNAVAILABLE || !obj.has("value") || obj.isNull("value")) {
            return CapabilityReading.unavailable(source, observedAtMs)
        }
        return try {
            CapabilityReading.of(decodeValue(obj.get("value")), availability, source, observedAtMs)
        } catch (_: Throwable) {
            CapabilityReading.unavailable(source, observedAtMs)
        }
    }
}
