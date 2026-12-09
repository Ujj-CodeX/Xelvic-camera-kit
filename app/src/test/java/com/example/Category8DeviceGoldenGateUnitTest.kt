package com.example

import com.example.engine.render.DeviceGoldenGates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Category 8 device golden gates (audit §7.1, R2.1 → R6).
 *
 * Ensures the device-gate list is complete, well-formed, and that every CI-linked gate points at a
 * real JVM test class. The device half of each gate is executed from
 * `docs/category8_device_golden_gates.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category8DeviceGoldenGateUnitTest {

    @Test
    fun registry_coversTheAuditGateTable() {
        assertEquals(
            listOf(
                "R2.1-overlay",
                "R2.1-native-overlay",
                "R2.2-capture-res",
                "R2.2-pacing",
                "R3-msaa",
                "R3-alpha",
                "R4a-depth",
                "R4a-earlyz",
                "R4b-depthfade",
                "R4b-opaque",
                "R5-taa",
                "R5-rigid",
                "R6-fp16",
                "R6-astc",
                "R6-gles-guard",
                "R7-oit"
            ),
            DeviceGoldenGates.all.map { it.id }
        )
    }

    @Test
    fun registry_isStructurallyValid() {
        val issues = DeviceGoldenGates.validate()
        assertTrue("Gate registry issues: $issues", issues.isEmpty())
    }

    @Test
    fun ciLinkedGates_referenceExistingTestClasses() {
        var linked = 0
        for (gate in DeviceGoldenGates.all) {
            for (testClass in gate.ciTests) {
                Class.forName(testClass)
                linked++
            }
        }
        assertTrue("Expected at least one CI-linked gate test", linked > 0)
    }

    @Test
    fun everyPhaseAndGateKeepsADeviceCheck() {
        for (phase in DeviceGoldenGates.Phase.values()) {
            val gates = DeviceGoldenGates.forPhase(phase)
            assertTrue("Phase $phase has no gates", gates.isNotEmpty())
            for (gate in gates) {
                assertTrue("Gate '${gate.id}' has no device check", gate.deviceChecks.isNotEmpty())
                assertTrue("Gate '${gate.id}' has blank pass criteria", gate.passCriteria.isNotBlank())
            }
        }
        assertEquals(DeviceGoldenGates.all.size, DeviceGoldenGates.all.map { it.id }.toSet().size)
    }
}