package com.example

import com.example.engine.contract.ApprovedCertificationEvidence
import com.example.engine.contract.CertificationEvidenceRegistry
import com.example.engine.contract.VariantStatus
import com.example.engine.pkg.Compiler
import com.example.engine.pkg.LegacyAdapters
import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageValidator
import com.example.engine.pkg.XFilter4ContractValidator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * XACA X3 — opt-in xfilter/4 visual contract and variants.
 *
 * Pins: legacy schemas compile unchanged with no visual contract; xfilter/4 passes through the
 * legacy adapters, validates strictly, fails closed on unknown fields/bad references, and a package
 * cannot self-certify a variant without engine-approved evidence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class X3XFilter4ContractUnitTest {

    private val scratchDir: File by lazy {
        File(System.getProperty("java.io.tmpdir"), "xaca_x3_fixture").apply { mkdirs() }
    }

    private val approvedEvidence = CertificationEvidenceRegistry(
        listOf(
            ApprovedCertificationEvidence(
                evidenceId = "xaca-fixture-cert-1",
                evidenceHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                engineVersion = "3.0.0-test"
            )
        )
    )

    // ---------------------------------------------------------------------------------------------
    // Legacy compatibility
    // ---------------------------------------------------------------------------------------------

    @Test
    fun legacyXfilter3AndLegacyAdaptersCompileWithoutVisualContract() {
        val xfilter3 = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "legacy_x3")
            put("name", "Legacy xfilter/3")
            put("version", "1.0.0")
            put("nodes", JSONArray())
        }
        val valid = PackageValidator.validateManifest(xfilter3)
        assertTrue("Existing xfilter/3 manifest must still validate: ${valid.errorReason}", valid.isValid)
        val compiledX3 = Compiler.compile(xfilter3, scratchDir)
        assertEquals("xfilter/3", compiledX3.schemaVersion)
        assertNull(compiledX3.visualContract)
        assertNull(compiledX3.newRuntimeInstance().visualContract)

        val v1 = JSONObject().apply {
            put("schema", "v1")
            put("id", "v1_prop")
            put("name", "V1 Sticker")
            put("layers", JSONArray().put(JSONObject().apply {
                put("asset", "sticker.png")
                put("anchor", "FOREHEAD")
                put("scale", 0.6)
            }))
        }
        val compiledV1 = Compiler.compile(v1, scratchDir)
        assertEquals("sprite", compiledV1.nodes[0].type)
        assertEquals("xfilter/3", compiledV1.schemaVersion)
        assertNull(compiledV1.visualContract)

        val v2 = JSONObject().apply {
            put("schema", "v2")
            put("id", "v2_paint")
            put("name", "V2 Face Paint")
            put("type", "FACE_MESH_TEXTURE")
            put("texture", "paint.png")
        }
        val compiledV2 = Compiler.compile(v2, scratchDir)
        assertEquals("faceMesh", compiledV2.nodes[0].type)
        assertNull(compiledV2.visualContract)
    }

    @Test
    fun legacyAdaptersPassModernSchemasThroughUnchanged() {
        val manifest = experimentalFixture()
        val adapted = LegacyAdapters.adapt(manifest)
        assertSame("xfilter/4 must not be rewritten by a legacy adapter", manifest, adapted)
        assertEquals("xfilter/4", adapted.optString("schema"))

        val x3 = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "identity_x3")
            put("name", "Identity")
            put("budgets", JSONObject().put("maxNodes", 4))
        }
        assertSame(x3, LegacyAdapters.adapt(x3))
    }

    // ---------------------------------------------------------------------------------------------
    // Valid xfilter/4 opt-in contract
    // ---------------------------------------------------------------------------------------------

    @Test
    fun experimentalContractValidatesWarnsAndCompiles() {
        val manifest = experimentalFixture()
        val validation = PackageValidator.validateManifest(manifest)
        assertTrue("Experimental xfilter/4 must validate: ${validation.errorReason}", validation.isValid)
        assertTrue(
            "Experimental variant must warn it is not production-compatible",
            validation.warnings.contains(
                "xaca.variant.experimental: variant 'universal' is experimental and not production-compatible"
            )
        )

        val compiled = Compiler.compile(manifest, scratchDir)
        assertEquals("xfilter/4", compiled.schemaVersion)
        assertTrue(compiled.tierOverrides.isEmpty())
        assertNull(compiled.minTier)
        val contract = compiled.visualContract
        assertNotNull(contract)
        assertEquals(1, contract!!.requiredEffects.size)
        assertEquals("main_overlay", contract.requiredEffects[0].id)
        assertEquals(listOf("tex_main"), contract.requiredEffects[0].assets)
        assertEquals(listOf("strength"), contract.requiredEffects[0].parameters)
        assertTrue(contract.preserve.allPreserved)
        assertEquals(1, contract.variants.size)
        assertEquals("universal", contract.variants[0].id)
        assertEquals(VariantStatus.EXPERIMENTAL, contract.variants[0].status)
        assertFalse(contract.variants[0].evidenceApproved)
        assertFalse(contract.variants[0].productionCompatible)
        assertEquals("universal_unlit", contract.variants[0].execution["main_overlay"])
        assertEquals(1, contract.capabilityRequirements.size)
        assertEquals("gpu.requiredGlEsVersion", contract.capabilityRequirements[0].key)
        assertSame("Runtime instances share the compiled contract", contract, compiled.newRuntimeInstance().visualContract)
    }

    @Test
    fun certifiedVariantRequiresApprovedEngineEvidence() {
        val manifest = certifiedFixture()

        val unapproved = PackageValidator.validateManifest(manifest)
        assertFalse("Package-declared certification alone must not pass", unapproved.isValid)
        assertTrue(
            unapproved.errorReason.orEmpty(),
            unapproved.errorReason.orEmpty().contains(
                "variant 'certified_alt' claims certified status without approved engine evidence"
            )
        )
        assertThrows(IllegalArgumentException::class.java) {
            Compiler.compile(manifest, scratchDir)
        }

        val approved = PackageValidator.validateManifest(manifest, approvedEvidence)
        assertTrue("Approved evidence must validate: ${approved.errorReason}", approved.isValid)
        assertTrue(
            approved.warnings.contains(
                "xaca.variant.experimental: variant 'universal' is experimental and not production-compatible"
            )
        )

        val compiled = Compiler.compile(manifest, scratchDir, certificationEvidence = approvedEvidence)
        val contract = compiled.visualContract
        assertNotNull(contract)
        val universal = contract!!.variants[0]
        val certified = contract.variants[1]
        assertEquals("certified_alt", certified.id)
        assertEquals(VariantStatus.CERTIFIED, certified.status)
        assertTrue(certified.evidenceApproved)
        assertTrue(certified.productionCompatible)
        assertEquals("certified_unlit", certified.execution["main_overlay"])
        assertEquals("xaca-fixture-cert-1", certified.certification?.evidenceId)
        assertFalse("Universal is still experimental", universal.productionCompatible)

        // Same id/version but a different evidence hash is not approval.
        val wrongHash = CertificationEvidenceRegistry(
            listOf(
                ApprovedCertificationEvidence(
                    evidenceId = "xaca-fixture-cert-1",
                    evidenceHash = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                    engineVersion = "3.0.0-test"
                )
            )
        )
        assertFalse(PackageValidator.validateManifest(manifest, wrongHash).isValid)
    }

    // ---------------------------------------------------------------------------------------------
    // Legacy tier profiles are rejected by xfilter/4
    // ---------------------------------------------------------------------------------------------

    @Test
    fun xfilter4RejectsLegacyTierProfileFields() {
        val withTiers = experimentalFixture().apply { put("tiers", JSONObject()) }
        val tiersResult = PackageValidator.validateManifest(withTiers)
        assertFalse(tiersResult.isValid)
        assertTrue(
            tiersResult.errorReason.orEmpty(),
            tiersResult.errorReason.orEmpty().contains("Unknown or legacy field 'tiers' in xfilter/4 manifest")
        )
        val tiersError = assertThrows(IllegalArgumentException::class.java) {
            Compiler.compile(withTiers, scratchDir)
        }
        assertTrue(tiersError.message.orEmpty().contains("does not accept legacy 'tiers' or 'minTier'"))

        val withMinTier = experimentalFixture().apply { put("minTier", "B") }
        val minTierResult = PackageValidator.validateManifest(withMinTier)
        assertFalse(minTierResult.isValid)
        assertTrue(minTierResult.errorReason.orEmpty().contains("Unknown or legacy field 'minTier'"))

        val withRequiresMinTier = experimentalFixture().apply {
            put("requires", JSONObject().put("minTier", "B"))
        }
        val nestedResult = XFilter4ContractValidator.validate(withRequiresMinTier)
        assertFalse(nestedResult.isValid)
        assertTrue(
            nestedResult.errorReason.orEmpty(),
            nestedResult.errorReason.orEmpty().contains("does not accept requires.minTier")
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Budgets: required, typed, and strict for xfilter/4
    // ---------------------------------------------------------------------------------------------

    @Test
    fun xfilter4RequiresTypedBudgetsAndFailsClosedOnUnknownKeys() {
        val missing = experimentalFixture().apply { remove("budgets") }
        val missingResult = PackageValidator.validateManifest(missing)
        assertFalse(missingResult.isValid)
        assertTrue(
            missingResult.errorReason.orEmpty().contains(
                "xaca.contract: xfilter/4 requires a non-empty typed 'budgets' object"
            )
        )

        val unknownKey = experimentalFixture().apply {
            getJSONObject("budgets").put("maxParticles", 5)
        }
        val unknownResult = PackageValidator.validateManifest(unknownKey)
        assertFalse(unknownResult.isValid)
        assertEquals(
            "budget.unknownKey: unknown budgets key 'maxParticles' in xfilter/4 manifest (fails closed)",
            unknownResult.errorReason
        )
        val resolution = PackageBudgets.resolve(unknownKey, "xfilter/4")
        assertEquals(
            "budget.unknownKey: unknown budgets key 'maxParticles' in xfilter/4 manifest (fails closed)",
            resolution.errorReason
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Strict nested structure and reference checks
    // ---------------------------------------------------------------------------------------------

    @Test
    fun contractStructureAndReferencesFailClosed() {
        assertContractError("missing required 'visualContract' object") { it.remove("visualContract") }

        assertContractError("visualContract.requiredEffects must not be empty") {
            it.getJSONObject("visualContract").put("requiredEffects", JSONArray())
        }
        assertContractError("unknown visualContract field 'extra' (fails closed)") {
            it.getJSONObject("visualContract").put("extra", true)
        }
        assertContractError("unknown requiredEffects field 'extra' (fails closed)") {
            firstEffect(it).put("extra", true)
        }
        assertContractError("unknown node 'ghost'") {
            firstEffect(it).put("nodes", JSONArray().put("ghost"))
        }
        assertContractError("unknown pass 'ghost'") {
            firstEffect(it).put("passes", JSONArray().put("ghost"))
        }
        assertContractError("unknown material 'ghost'") {
            firstEffect(it).put("materials", JSONArray().put("ghost"))
        }
        assertContractError("unknown asset 'ghost'") {
            firstEffect(it).put("assets", JSONArray().put("tex_main").put("ghost"))
        }
        assertContractError("unknown parameter 'ghost'") {
            firstEffect(it).put("parameters", JSONArray().put("ghost"))
        }
        assertContractError("must reference at least one node, pass, material or asset") {
            firstEffect(it).put("assets", JSONArray()).put("parameters", JSONArray())
        }
        assertContractError("duplicate required effect id 'main_overlay'") {
            val effects = it.getJSONObject("visualContract").getJSONArray("requiredEffects")
            effects.put(JSONObject(effects.getJSONObject(0).toString()))
        }
        assertContractError("visualContract.preserve.multiFace must be true") {
            it.getJSONObject("visualContract").getJSONObject("preserve").put("multiFace", false)
        }
        assertContractError("visualContract.preserve.animations must be true") {
            it.getJSONObject("visualContract").getJSONObject("preserve").remove("animations")
        }
        assertContractError("preserve must be an object") {
            it.getJSONObject("visualContract").remove("preserve")
        }
        assertContractError("missing required 'variants' array") { it.remove("variants") }
        assertContractError("variants must not be empty") {
            it.put("variants", JSONArray())
        }
        assertContractError("unknown variants[0] field 'extra' (fails closed)") {
            firstVariant(it).put("extra", true)
        }
        assertContractError("variants[0].id must be non-empty") {
            firstVariant(it).put("id", " ")
        }
        assertContractError("status must be 'certified' or 'experimental'") {
            firstVariant(it).put("status", "beta")
        }
        assertContractError("must declare at least one asset") {
            firstVariant(it).put("assets", JSONArray())
        }
        assertContractError("universal references unknown asset 'ghost'") {
            firstVariant(it).put("assets", JSONArray().put("ghost"))
        }
        assertContractError("requires an 'execution' object") {
            firstVariant(it).remove("execution")
        }
        assertContractError("execution references unknown required effect 'ghost_effect'") {
            firstVariant(it).getJSONObject("execution").put("ghost_effect", "impl")
        }
        assertContractError("execution 'main_overlay' must be non-empty") {
            firstVariant(it).getJSONObject("execution").put("main_overlay", " ")
        }
        assertContractError("duplicate variant id 'universal'") {
            val variants = it.getJSONArray("variants")
            variants.put(JSONObject(variants.getJSONObject(0).toString()))
        }
        assertContractError("variants[0] must be the 'universal' variant") {
            firstVariant(it).put("id", "primary")
        }
        assertContractError("universal variant must provide execution for required effect 'main_overlay'") {
            firstVariant(it).put("execution", JSONObject())
        }
        assertContractError("certified variant 'universal' requires certification metadata") {
            firstVariant(it).put("status", "certified")
        }
    }

    @Test
    fun certificationMetadataFailsClosed() {
        fun assertCertifiedError(expected: String, mutate: (JSONObject) -> Unit) {
            val manifest = certifiedFixture()
            mutate(
                manifest.getJSONArray("variants")
                    .getJSONObject(1).getJSONObject("certification")
            )
            val result = XFilter4ContractValidator.validate(manifest, approvedEvidence)
            assertFalse("Expected failure containing '$expected'", result.isValid)
            assertTrue(
                "Expected '$expected' but got '${result.errorReason}'",
                result.errorReason.orEmpty().contains(expected)
            )
        }

        assertCertifiedError("evidenceHash must be 64 hex characters") {
            it.put("evidenceHash", "not-a-hash")
        }
        assertCertifiedError("approvedAt must be YYYY-MM-DD") { it.put("approvedAt", "26-12-2026") }
        assertCertifiedError("must name at least one reference fixture") {
            it.put("referenceFixtures", JSONArray())
        }
        assertCertifiedError("evidenceId must be non-empty") { it.put("evidenceId", " ") }
        assertCertifiedError("unknown certification field 'extra' (fails closed)") {
            it.put("extra", true)
        }
        assertCertifiedError("referenceFixtures' must be an array of strings") {
            it.put("referenceFixtures", "not-an-array")
        }
    }

    @Test
    fun capabilityRequirementsValidateKeyTypeOperatorAndValue() {
        assertCapabilityError("unknown capability key 'gpu.unknown'") { it.put("key", "gpu.unknown") }
        assertCapabilityError("type must be int, float, boolean or string") { it.put("type", "decimal") }
        assertCapabilityError("key 'gpu.requiredGlEsVersion' requires type string, got boolean") {
            it.put("type", "boolean").put("value", true)
        }
        assertCapabilityError("unsupported operator '~='") { it.put("op", "~=") }
        assertCapabilityError("operator '>' is not valid for type string") { it.put("op", ">") }
        assertCapabilityError("requires a 'value'") { it.remove("value") }
        assertCapabilityError("'in' requires an array value") {
            it.put("op", "in").put("value", "3.0")
        }
        assertCapabilityError("'in' value must not be empty") {
            it.put("op", "in").put("value", JSONArray())
        }
        assertCapabilityError("expected a string") { it.put("value", 3.0) }
        assertCapabilityError("gpu.gpuClass must be one of ENTRY, HIGH, LOW, MID, UNKNOWN") {
            it.put("key", "gpu.gpuClass").put("value", "TURBO")
        }
        assertCapabilityError("unknown capabilityRequirements[0] field 'extra' (fails closed)") {
            it.put("extra", true)
        }

        // Numeric and list forms that are valid.
        val numeric = experimentalFixture().apply {
            put("capabilityRequirements", JSONArray().put(JSONObject().apply {
                put("key", "memory.memoryClassMb")
                put("type", "int")
                put("op", ">=")
                put("value", 128)
            }))
        }
        assertTrue(XFilter4ContractValidator.validate(numeric).isValid)

        val listForm = experimentalFixture().apply {
            put("capabilityRequirements", JSONArray().put(JSONObject().apply {
                put("key", "gpu.gpuClass")
                put("type", "string")
                put("op", "in")
                put("value", JSONArray().put("MID").put("HIGH"))
            }))
        }
        assertTrue(XFilter4ContractValidator.validate(listForm).isValid)
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun experimentalFixture(): JSONObject = JSONObject(fixtureText("xfilter4_experimental.json"))

    private fun certifiedFixture(): JSONObject = JSONObject(fixtureText("xfilter4_certified.json"))

    private fun fixtureText(name: String): String {
        javaClass.classLoader?.getResourceAsStream("xaca/$name")?.use {
            return it.bufferedReader().readText()
        }
        val candidates = listOf(
            File("app/src/test/resources/xaca/$name"),
            File("src/test/resources/xaca/$name"),
            File("../app/src/test/resources/xaca/$name")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Fixture $name not found in test resources")
        return file.readText()
    }

    private fun firstEffect(manifest: JSONObject): JSONObject =
        manifest.getJSONObject("visualContract").getJSONArray("requiredEffects").getJSONObject(0)

    private fun firstVariant(manifest: JSONObject): JSONObject =
        manifest.getJSONArray("variants").getJSONObject(0)

    private fun assertContractError(expectedSubstring: String, mutate: (JSONObject) -> Unit) {
        val manifest = experimentalFixture()
        mutate(manifest)
        val result = XFilter4ContractValidator.validate(manifest)
        assertFalse("Expected failure containing '$expectedSubstring'", result.isValid)
        assertTrue(
            "Expected '$expectedSubstring' but got '${result.errorReason}'",
            result.errorReason.orEmpty().contains(expectedSubstring)
        )
        assertNull(result.contract)
    }

    private fun assertCapabilityError(expectedSubstring: String, mutate: (JSONObject) -> Unit) {
        val manifest = experimentalFixture()
        mutate(manifest.getJSONArray("capabilityRequirements").getJSONObject(0))
        val result = XFilter4ContractValidator.validate(manifest)
        assertFalse("Expected failure containing '$expectedSubstring'", result.isValid)
        assertTrue(
            "Expected '$expectedSubstring' but got '${result.errorReason}'",
            result.errorReason.orEmpty().contains(expectedSubstring)
        )
    }
}
