package com.example

import com.example.engine.pkg.Compiler
import com.example.engine.pkg.LegacyAdapters
import com.example.engine.pkg.PackageBudgets
import com.example.engine.pkg.PackageValidator
import com.example.engine.render.RenderGraphContract
import com.example.engine.scene.CompiledBudgets
import com.example.engine.scene.CompiledEffect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Category 9 Phase 2 (P2.1) — the typed budget contract, its parser and its declaration checks.
 *
 * P2.1 introduces **no enforcement**: it lands a type, a parser, a nested allow-list, a resolver and
 * a `ValidationResult` warning channel. The tests below therefore assert three separate things, and
 * keeping them separate is the point:
 *
 * 1. **The contract is what it says it is** — 11 keys, each typed, each ranged, round-tripping into
 *    [CompiledBudgets] without losing the undeclared/declared distinction.
 * 2. **Declaration defects are caught** — a bad declaration is a manifest defect and is reported
 *    with a named code, independently of any content.
 * 3. **Nothing regressed** — every bundled manifest validates exactly as it did before `budgets` was
 *    read at all, which is the zero-regression claim P2.1 is required to make.
 *
 * Deliberately absent: any test that a declared ceiling is checked against package content. There is
 * no such check yet, and a test asserting one would be testing P2.2 in a P2.1 build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Category9Phase2BudgetContractUnitTest {

    // =============================================================================================
    // 1. Contract shape
    // =============================================================================================

    @Test
    fun contractPinsElevenDistinctKeysInCanonicalOrder() {
        val expected = listOf(
            "maxNodes", "maxBehaviors", "maxPackageBytes", "maxTextureDim",
            "maxTriangles", "maxSkinnedTriangles", "maxDrawCalls", "maxTargets",
            "maxRenderTargetBytes", "maxFrameMsP95", "maxActivationMs"
        )
        assertEquals("The contract is 11 keys", 11, CompiledBudgets.KEYS.size)
        assertEquals(expected, CompiledBudgets.KEYS)
        assertEquals("Keys must be distinct", CompiledBudgets.KEYS.size, CompiledBudgets.KEYS.toSet().size)
    }

    @Test
    fun allElevenKeysRoundTripIntoTheCompiledValue() {
        val parsed = PackageBudgets.parse(manifestWith(allElevenKeys()))
        assertEquals(
            CompiledBudgets(
                maxNodes = 8,
                maxBehaviors = 4,
                maxPackageBytes = 65536L,
                maxTextureDim = 1024,
                maxTriangles = 60000,
                maxSkinnedTriangles = 40000,
                maxDrawCalls = 64,
                maxTargets = 2,
                maxRenderTargetBytes = 33554432L,
                maxFrameMsP95 = 20.0f,
                maxActivationMs = 650.0f
            ),
            parsed
        )
        assertTrue("Every key declared ⇒ isDeclared", parsed.isDeclared)
    }

    @Test
    fun absentBudgetsIsTheDefaultAndNotDeclared() {
        val parsed = PackageBudgets.parse(manifestWith(null))
        assertEquals(CompiledBudgets.DEFAULT, parsed)
        assertFalse("No declaration is not a declaration", parsed.isDeclared)
        assertTrue("Absent block parses without error", PackageBudgets.resolve(manifestWith(null), "xfilter/3").isValid)
    }

    @Test
    fun anExplicitJsonNullBudgetsIsTreatedAsAbsent() {
        // `JSONObject.put(key, null)` deletes the key, so the literal null has to come from text.
        val json = JSONObject("""{"schema":"xfilter/3","id":"p","name":"P","budgets":null}""")
        assertEquals(CompiledBudgets.DEFAULT, PackageBudgets.parse(json))
        assertTrue(PackageBudgets.resolve(json, "xfilter/3").isValid)
    }

    @Test
    fun undeclaredStaysNullAndIsNeverCoercedToADefault() {
        // The whole reason every field is nullable: "declared 64" and "declared nothing" are
        // different facts, and the second must not read as the first.
        val parsed = PackageBudgets.parse(manifestWith(JSONObject().put("maxNodes", 8)))
        assertEquals(8, parsed.maxNodes)
        assertNull(parsed.maxBehaviors)
        assertNull(parsed.maxPackageBytes)
        assertNull(parsed.maxSkinnedTriangles)
        assertTrue(parsed.isDeclared)
    }

    @Test
    fun theContentBudgetDefaultIsAppliedAtThePointOfUseNotInTheValue() {
        val undeclared = PackageBudgets.parse(manifestWith(null))
        assertNull("Undeclared must stay undeclared in the value", undeclared.maxPackageBytes)
        assertEquals(
            "The 8 MB content-budget default applies to a package that declares nothing",
            PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES,
            PackageBudgets.effectiveMaxPackageBytes(undeclared)
        )

        val declared = PackageBudgets.parse(manifestWith(JSONObject().put("maxPackageBytes", 65536L)))
        assertEquals(
            "A declaration replaces the default; the default is not a floor",
            65536L,
            PackageBudgets.effectiveMaxPackageBytes(declared)
        )
    }

    @Test
    fun theContentBudgetDefaultIsNotTheArchiveGuard() {
        // Two constants that share only the word "bytes". Aligning them would reject legitimate
        // large imports and conflate host protection with authoring guidance.
        assertTrue(
            "The content-budget default must stay far below the archive-safety guard",
            PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES < PackageValidator.MAX_PACKAGE_BYTES
        )
        assertEquals(8L * 1024 * 1024, PackageBudgets.DEFAULT_MAX_PACKAGE_BYTES)
        assertEquals(50L * 1024 * 1024, PackageValidator.MAX_PACKAGE_BYTES)
    }

    // =============================================================================================
    // 2. Declaration wellformedness — type, sign, range, allow-list
    // =============================================================================================

    @Test
    fun typeAndRangeDefectsAreRejectedWithNamedBudgetCodes() {
        val cases: List<Triple<String, Any, String>> = listOf(
            // (key, bad value, a fragment the message must contain)
            Triple("maxNodes", 0, "below the minimum"),
            Triple("maxNodes", -1, "below the minimum"),
            Triple("maxNodes", "8", "must be a number"),
            Triple("maxNodes", true, "must be a number"),
            Triple("maxNodes", 8.5, "whole number"),
            Triple("maxBehaviors", 0, "below the minimum"),
            Triple("maxPackageBytes", 0L, "below the minimum"),
            Triple("maxTextureDim", 0, "below the minimum"),
            Triple("maxTriangles", -1, "below the minimum"),
            Triple("maxSkinnedTriangles", -1, "below the minimum"),
            Triple("maxDrawCalls", -1, "below the minimum"),
            Triple("maxTargets", 0, "below the minimum"),
            Triple("maxRenderTargetBytes", -1L, "below the minimum"),
            Triple("maxFrameMsP95", 0.0, "greater than"),
            Triple("maxFrameMsP95", -1.0, "greater than"),
            Triple("maxActivationMs", 0.0, "greater than")
        )

        for ((key, badValue, fragment) in cases) {
            val resolution = PackageBudgets.resolve(manifestWith(JSONObject().put(key, badValue)), "xfilter/3")
            assertFalse("$key = $badValue must be rejected", resolution.isValid)
            val reason = resolution.errorReason ?: ""
            assertTrue("$key reason must be coded: $reason", reason.startsWith(PackageBudgets.CODE_PREFIX))
            assertTrue("$key reason must name the key: $reason", reason.contains("budget.$key"))
            assertTrue("$key = $badValue must say why: $reason", reason.contains(fragment))
            assertEquals(
                "A rejected declaration must not produce a partial value",
                CompiledBudgets.DEFAULT,
                resolution.budgets
            )
        }
    }

    @Test
    fun aDeclarationAboveTheCorrespondingEngineCapIsRejected() {
        // Axis 2: the author explicitly asked for something the engine cannot honour, so this is an
        // error regardless of how small the package's content happens to be.
        val aboveCaps = listOf(
            Triple("maxNodes", PackageValidator.MAX_NODES + 1, "PackageValidator.MAX_NODES"),
            Triple("maxBehaviors", PackageValidator.MAX_BEHAVIORS + 1, "PackageValidator.MAX_BEHAVIORS"),
            Triple("maxTextureDim", PackageValidator.MAX_TEXTURE_DIMENSION + 1, "PackageValidator.MAX_TEXTURE_DIMENSION"),
            Triple("maxTargets", RenderGraphContract.MAX_RENDER_TARGETS + 1, "MAX_RENDER_TARGETS"),
            Triple("maxPackageBytes", PackageValidator.MAX_PACKAGE_BYTES + 1L, "MAX_PACKAGE_BYTES"),
            Triple("maxRenderTargetBytes", RenderGraphContract.MAX_RT_BYTES_1080P + 1L, "MAX_RT_BYTES_1080P")
        )

        for ((key, value, capName) in aboveCaps) {
            val resolution = PackageBudgets.resolve(manifestWith(JSONObject().put(key, value)), "xfilter/3")
            assertFalse("$key above the cap must be rejected", resolution.isValid)
            val reason = resolution.errorReason ?: ""
            assertTrue("$key reason must name the cap it broke: $reason", reason.contains(capName))
            assertTrue("$key reason must quote the declared value: $reason", reason.contains(value.toString()))
        }
    }

    @Test
    fun theBoundaryValuesOfEachRangeAreAccepted() {
        // The tests above prove out-of-range fails; this proves the edge of the range does not, so a
        // future "<" written for "<=" cannot pass both.
        val atLimit = JSONObject().apply {
            put("maxNodes", PackageValidator.MAX_NODES)
            put("maxBehaviors", PackageValidator.MAX_BEHAVIORS)
            put("maxTextureDim", PackageValidator.MAX_TEXTURE_DIMENSION)
            put("maxTargets", RenderGraphContract.MAX_RENDER_TARGETS)
            put("maxPackageBytes", PackageValidator.MAX_PACKAGE_BYTES)
            put("maxRenderTargetBytes", RenderGraphContract.MAX_RT_BYTES_1080P)
            put("maxTriangles", 0)
            put("maxDrawCalls", 0)
            put("maxFrameMsP95", 0.001)
        }
        val resolution = PackageBudgets.resolve(manifestWith(atLimit), "xfilter/3")
        assertTrue("Boundary values must be accepted: ${resolution.errorReason}", resolution.isValid)
        assertEquals(PackageValidator.MAX_NODES, resolution.budgets.maxNodes)
        assertEquals(RenderGraphContract.MAX_RT_BYTES_1080P, resolution.budgets.maxRenderTargetBytes)
    }

    @Test
    fun aNonFiniteCeilingCannotReachTheContractBecauseTheParserRefusesIt() {
        // The parser has no finiteness check, and says so: no JSON path here can carry a non-finite
        // number, because the library refuses to store one and refuses to parse one out of text. The
        // two float keys have no upper bound to catch an infinity, so this assumption is
        // load-bearing — if it ever stops holding, the guard has to come back, and this is the test
        // that will say so.
        var rejectedAtParse = false
        try {
            JSONObject("""{"schema":"xfilter/3","id":"p","budgets":{"maxFrameMsP95":1e999}}""")
        } catch (e: org.json.JSONException) {
            rejectedAtParse = true
        }
        assertTrue(
            "A non-finite number must not be representable in a manifest, or `readNumber` needs " +
                "an explicit finiteness check",
            rejectedAtParse
        )
    }

    @Test
    fun aSkinnedCeilingAboveTheTriangleCeilingIsRejected() {
        val resolution = PackageBudgets.resolve(
            manifestWith(JSONObject().apply {
                put("maxTriangles", 1000)
                put("maxSkinnedTriangles", 2000)
            }),
            "xfilter/3"
        )
        assertFalse("Skinned primitives are a subset of all primitives", resolution.isValid)
        assertTrue(resolution.errorReason!!.contains("budget.maxSkinnedTriangles"))

        val withinBounds = PackageBudgets.resolve(
            manifestWith(JSONObject().apply {
                put("maxTriangles", 2000)
                put("maxSkinnedTriangles", 1000)
            }),
            "xfilter/3"
        )
        assertTrue(withinBounds.isValid)
    }

    @Test
    fun defectsAreReportedInCanonicalKeyOrderNotManifestOrder() {
        // Two defects, written in the opposite order to the contract. The message must not depend on
        // how the keys happened to be serialised.
        val reversed = JSONObject().apply {
            put("maxBehaviors", 0)
            put("maxNodes", 0)
        }
        val canonical = JSONObject().apply {
            put("maxNodes", 0)
            put("maxBehaviors", 0)
        }
        val fromReversed = PackageBudgets.resolve(manifestWith(reversed), "xfilter/3").errorReason
        val fromCanonical = PackageBudgets.resolve(manifestWith(canonical), "xfilter/3").errorReason
        assertNotNull(fromReversed)
        assertEquals(fromCanonical, fromReversed)
        assertTrue("maxNodes precedes maxBehaviors in canonical order", fromReversed!!.contains("budget.maxNodes"))
    }

    @Test
    fun aDefectMessageNamesTheBudgetTheValueAndTheLimit() {
        // "Validation failed" is indistinguishable from the 200-odd other reasons in the validator.
        val reason = PackageBudgets.resolve(
            manifestWith(JSONObject().put("maxNodes", 200)),
            "xfilter/3"
        ).errorReason!!
        assertTrue(reason.contains("budget.maxNodes"))
        assertTrue(reason.contains("200"))
        assertTrue(reason.contains(PackageValidator.MAX_NODES.toString()))
    }

    // =============================================================================================
    // 2b. The nested allow-list mirrors the top-level one
    // =============================================================================================

    @Test
    fun anUnknownNestedKeyFailsClosedOnXfilter3AndOnlyWarnsOnLegacy() {
        val json = manifestWith(JSONObject().apply {
            put("maxNodes", 8)
            put("maxParticles", 500)
        })

        val strict = PackageBudgets.resolve(json, "xfilter/3")
        assertFalse("xfilter/3 fails closed on an unknown nested key", strict.isValid)
        assertTrue(strict.errorReason!!.contains("maxParticles"))
        assertTrue(strict.errorReason!!.contains("fails closed"))

        val legacy = PackageBudgets.resolve(json, "xfilter-face-3d/1")
        assertTrue("A legacy manifest only warns: ${legacy.errorReason}", legacy.isValid)
        assertEquals(1, legacy.warnings.size)
        assertTrue("The warning names the ignored key", legacy.warnings.single().contains("maxParticles"))
        assertEquals("Known keys still parse; the unknown one is dropped", 8, legacy.budgets.maxNodes)
    }

    @Test
    fun anUnknownNestedKeyIsReportedBeforeAValueDefect() {
        val json = manifestWith(JSONObject().apply {
            put("maxNodes", 0)
            put("maxParticles", 500)
        })
        val reason = PackageBudgets.resolve(json, "xfilter/3").errorReason!!
        assertTrue("The allow-list is checked first, as at the top level: $reason", reason.contains("unknownKey"))
    }

    @Test
    fun aBudgetsBlockThatIsNotAnObjectIsADefect() {
        for (bad in listOf<Any>("none", 5, JSONArray().put(1))) {
            val json = JSONObject().apply {
                put("schema", "xfilter/3")
                put("id", "p")
                put("name", "P")
                put("budgets", bad)
            }
            val resolution = PackageBudgets.resolve(json, "xfilter/3")
            assertFalse("budgets = $bad must be rejected", resolution.isValid)
            assertTrue(
                "The reason is a declaration defect, not a content one: ${resolution.errorReason}",
                resolution.errorReason!!.startsWith("budget.notAnObject")
            )
        }
    }

    // =============================================================================================
    // 3. Zero regression on the shipped corpus
    // =============================================================================================

    @Test
    fun everyBundledManifestValidatesExactlyAsItDidBeforeBudgetsWereRead() {
        val dirs = bundledPackageDirs()
        assertTrue("The shipped corpus must actually be walked (found ${dirs.size})", dirs.size >= 15)

        var declaring = 0
        for (dir in dirs) {
            val json = JSONObject(File(dir, "manifest.json").readText())
            if (json.optJSONObject("budgets") != null) declaring++

            // For legacy xfilter/3 packages, removing `budgets` reproduces the pre-P2.1 input
            // exactly. For xfilter/4 the contract now makes a non-empty typed `budgets` object
            // mandatory, so removing it must fail closed with that explicit reason.
            val schema = json.optString("schema", "")
            val withoutBudgets = JSONObject(json.toString()).apply { remove("budgets") }
            val withResult = PackageValidator.validateManifest(json)
            val withoutResult = PackageValidator.validateManifest(withoutBudgets)

            if (schema == "xfilter/4") {
                assertFalse(
                    "${dir.name}: xfilter/4 without budgets must be rejected",
                    withoutResult.isValid
                )
                assertTrue(
                    "${dir.name}: rejection must name the mandatory budgets contract: ${withoutResult.errorReason}",
                    withoutResult.errorReason?.contains("requires a non-empty typed 'budgets' object") == true
                )
                assertTrue(
                    "${dir.name}: xfilter/4 with declared budgets must validate: ${withResult.errorReason}",
                    withResult.isValid
                )
            } else {
                assertEquals(
                    "${dir.name}: P2.1 must not change whether this package is accepted",
                    withoutResult.isValid,
                    withResult.isValid
                )
                assertEquals(
                    "${dir.name}: P2.1 must not change the rejection reason either",
                    withoutResult.errorReason,
                    withResult.errorReason
                )
            }
        }
        assertTrue(
            "The corpus is expected to contain declaring packages (§0.3 of the Phase 2 plan)",
            declaring >= 3
        )
    }

    @Test
    fun bundledPackagesThatDeclareBudgetsParseCleanlyIntoTheValue() {
        var declaring = 0
        for (dir in bundledPackageDirs()) {
            val json = JSONObject(File(dir, "manifest.json").readText())
            val raw = json.optJSONObject("budgets") ?: continue
            declaring++

            val validation = PackageValidator.validateManifest(json)
            assertTrue("${dir.name} declares budgets and must validate: ${validation.errorReason}", validation.isValid)
            // Unknown budget keys fail closed on xfilter/3 and xfilter/4; the only legitimate
            // warning on a bundled declaring package is an experimental-variant notice.
            assertTrue(
                "${dir.name} declares only known budget keys (warnings: ${validation.warnings})",
                validation.warnings.none { it.startsWith("budget.") || it.contains("budgets") }
            )
            assertTrue(
                "${dir.name} unexpected validation warnings: ${validation.warnings}",
                validation.warnings.all { it.startsWith("xaca.variant.experimental:") }
            )

            val parsed = PackageBudgets.parse(json)
            for (key in CompiledBudgets.KEYS) {
                if (!raw.has(key)) continue
                assertNotNull("${dir.name}: declared $key must reach the compiled value", valueOf(parsed, key))
                assertEquals(
                    "${dir.name}: $key must round-trip unchanged",
                    raw.opt(key).toString().toDouble(),
                    valueOf(parsed, key)!!.toDouble(),
                    0.0
                )
            }
        }
        assertTrue("The corpus is expected to contain declaring packages", declaring >= 3)
    }

    // =============================================================================================
    // 4. Compiler and legacy-adapter integration
    // =============================================================================================

    @Test
    fun aCompiledEffectCarriesItsDeclaredBudgets() {
        val effect = Compiler.compile(manifestWith(allElevenKeys()), scratchDir())
        assertEquals(
            CompiledBudgets(
                maxNodes = 8, maxBehaviors = 4, maxPackageBytes = 65536L, maxTextureDim = 1024,
                maxTriangles = 60000, maxSkinnedTriangles = 40000, maxDrawCalls = 64, maxTargets = 2,
                maxRenderTargetBytes = 33554432L, maxFrameMsP95 = 20.0f, maxActivationMs = 650.0f
            ),
            effect.budgets
        )
    }

    @Test
    fun aCompiledEffectWithoutBudgetsIsUndecalredAndSurvivesInstancing() {
        val effect = Compiler.compile(manifestWith(null), scratchDir())
        assertEquals(CompiledBudgets.DEFAULT, effect.budgets)
        assertFalse(effect.budgets.isDeclared)

        val declared = Compiler.compile(manifestWith(allElevenKeys()), scratchDir())
        assertEquals(
            "A runtime instance must not drop the declaration it shares",
            declared.budgets,
            declared.newRuntimeInstance().budgets
        )
    }

    @Test
    fun theCompilerNeverThrowsOnAMalformedBudgetDeclaration() {
        // Compilation is reached without validation on the bundled directory path, so a declaration
        // that the validator would reject has to read as undeclared rather than abort the compile.
        val malformed = JSONObject().apply {
            put("maxNodes", "not a number")
            put("maxFrameMsP95", 0.0)
            put("maxParticles", 5)
        }
        val effect = Compiler.compile(manifestWith(malformed), scratchDir())
        assertEquals(CompiledBudgets.DEFAULT, effect.budgets)
        assertFalse(effect.budgets.isDeclared)
    }

    @Test
    fun everyLegacyAdapterCarriesBudgetsVerbatim() {
        val dirs = bundledPackageDirs()
        var rewritten = 0
        for (dir in dirs) {
            val json = JSONObject(File(dir, "manifest.json").readText())
            json.put("budgets", allElevenKeys())

            val adapted = LegacyAdapters.adapt(json)
            val carried = adapted.optJSONObject("budgets")
            assertNotNull("${dir.name}: adaptation must not drop the declaration", carried)
            assertEquals(
                "${dir.name}: the declaration must cross the adapter unchanged",
                allElevenKeys().toString(),
                carried.toString()
            )
            if (adapted !== json) {
                // Only a rewriting adapter builds a new tree; the identity path returns the caller's
                // own object, where sharing is the correct behaviour rather than a leak.
                assertFalse(
                    "${dir.name}: a rewritten manifest must not alias the caller's JSON tree",
                    carried === json.optJSONObject("budgets")
                )
            }

            val inputDeclaredXfilter3 = json.optString("schema") == "xfilter/3"
            if (!inputDeclaredXfilter3 && adapted.optString("schema") == "xfilter/3") rewritten++
        }
        assertTrue(
            "At least one bundled package must actually route through a rewriting adapter, " +
                "or this test would only be exercising the identity path (rewritten=$rewritten)",
            rewritten >= 1
        )
    }

    // =============================================================================================
    // 5. The ValidationResult warning channel
    // =============================================================================================

    @Test
    fun successAndFailKeepTheirSignaturesAndAFailureDropsItsWarnings() {
        // 200-odd call sites use these two; the extension must not have moved under them.
        assertTrue(PackageValidator.ValidationResult.success().isValid)
        assertTrue(PackageValidator.ValidationResult.success().warnings.isEmpty())
        assertNull(PackageValidator.ValidationResult.success().errorReason)

        val warned = PackageValidator.ValidationResult.success(listOf("budget.x: y"))
        assertTrue(warned.isValid)
        assertEquals(listOf("budget.x: y"), warned.warnings)

        val failed = PackageValidator.ValidationResult.fail("nope")
        assertFalse(failed.isValid)
        assertEquals("nope", failed.errorReason)
        assertTrue("A rejected package has no advice to give", failed.warnings.isEmpty())
    }

    @Test
    fun aLegacyManifestWithAnUnknownBudgetKeyIsAcceptedWithAWarningSurfaced() {
        // The end-to-end version of the nested allow-list policy: the warning has to reach the
        // caller of validateManifest, not stop inside the budget resolver.
        val json = JSONObject().apply {
            put("schemaVersion", "1")
            put("engineContract", "xfilter-face-3d/1")
            put("id", "legacy_budget_probe")
            put("name", "Legacy Budget Probe")
            put("budgets", JSONObject().apply {
                put("maxNodes", 8)
                put("maxParticles", 500)
            })
        }
        val result = PackageValidator.validateManifest(json)
        assertTrue("A legacy schema warns instead of failing: ${result.errorReason}", result.isValid)
        assertEquals(1, result.warnings.size)
        assertTrue(result.warnings.single().contains("maxParticles"))

        // The same declaration on xfilter/3 fails closed. Built fresh rather than by relabelling the
        // legacy manifest: an xfilter/3 manifest may not carry `schemaVersion`/`engineContract`, and
        // that unrelated rejection would mask the one under test.
        val strict = JSONObject().apply {
            put("schema", "xfilter/3")
            put("id", "strict_budget_probe")
            put("name", "Strict Budget Probe")
            put("budgets", JSONObject().apply {
                put("maxNodes", 8)
                put("maxParticles", 500)
            })
        }
        val strictResult = PackageValidator.validateManifest(strict)
        assertFalse("xfilter/3 must fail closed on the same key", strictResult.isValid)
        assertTrue(strictResult.errorReason!!.contains("maxParticles"))
    }

    // =============================================================================================
    // Helpers
    // =============================================================================================

    /** A minimal xfilter/3 manifest that validates and compiles, with [budgets] attached. */
    private fun manifestWith(budgets: JSONObject?): JSONObject = JSONObject().apply {
        put("schema", "xfilter/3")
        put("id", "budget_contract_probe")
        put("name", "Budget Contract Probe")
        put("version", "1.0.0")
        put(
            "nodes",
            JSONArray().put(
                JSONObject().apply {
                    put("id", "probe_root")
                    put("type", "group")
                }
            )
        )
        if (budgets != null) put("budgets", budgets)
    }

    /** A directory the compiler can be pointed at; nothing is written to it. */
    private fun scratchDir(): File = File(System.getProperty("java.io.tmpdir"), "xelvic_phase2_budget_contract")

    private fun allElevenKeys(): JSONObject = JSONObject().apply {
        put("maxNodes", 8)
        put("maxBehaviors", 4)
        put("maxPackageBytes", 65536L)
        put("maxTextureDim", 1024)
        put("maxTriangles", 60000)
        put("maxSkinnedTriangles", 40000)
        put("maxDrawCalls", 64)
        put("maxTargets", 2)
        put("maxRenderTargetBytes", 33554432L)
        put("maxFrameMsP95", 20.0)
        put("maxActivationMs", 650.0)
    }

    private fun valueOf(budgets: CompiledBudgets, key: String): Number? = when (key) {
        CompiledBudgets.KEY_MAX_NODES -> budgets.maxNodes
        CompiledBudgets.KEY_MAX_BEHAVIORS -> budgets.maxBehaviors
        CompiledBudgets.KEY_MAX_PACKAGE_BYTES -> budgets.maxPackageBytes
        CompiledBudgets.KEY_MAX_TEXTURE_DIM -> budgets.maxTextureDim
        CompiledBudgets.KEY_MAX_TRIANGLES -> budgets.maxTriangles
        CompiledBudgets.KEY_MAX_SKINNED_TRIANGLES -> budgets.maxSkinnedTriangles
        CompiledBudgets.KEY_MAX_DRAW_CALLS -> budgets.maxDrawCalls
        CompiledBudgets.KEY_MAX_TARGETS -> budgets.maxTargets
        CompiledBudgets.KEY_MAX_RENDER_TARGET_BYTES -> budgets.maxRenderTargetBytes
        CompiledBudgets.KEY_MAX_FRAME_MS_P95 -> budgets.maxFrameMsP95
        CompiledBudgets.KEY_MAX_ACTIVATION_MS -> budgets.maxActivationMs
        else -> null
    }

    private fun bundledPackageDirs(): List<File> {
        val root = listOf(
            File("app/src/main/assets/filters"),
            File("src/main/assets/filters"),
            File("../app/src/main/assets/filters")
        ).firstOrNull { it.isDirectory }
        assertNotNull("Bundled filters directory must be locatable", root)
        return root!!.listFiles { f: File -> f.isDirectory && File(f, "manifest.json").exists() }
            ?.sortedBy { it.name }
            ?: emptyList()
    }
}
