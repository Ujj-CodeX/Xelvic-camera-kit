#!/usr/bin/env python3
"""Host-only tests for the XACA X3 xfilter/4 contract mirror (Kotlin XFilter4ContractValidator parity)."""

from __future__ import annotations

import contextlib
import copy
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_FIXTURES = _TOOLS.parent / "app" / "src" / "test" / "resources" / "xaca"


def _load(name):
    spec = importlib.util.spec_from_file_location(name, _TOOLS / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


vp = _load("validate_package")
xcc = _load("xaca_contract_check")

EVIDENCE_ID = "xaca-fixture-cert-1"
EVIDENCE_HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
EVIDENCE_VERSION = "3.0.0-test"
APPROVED = [{
    "evidenceId": EVIDENCE_ID,
    "evidenceHash": EVIDENCE_HASH,
    "engineVersion": EVIDENCE_VERSION,
}]

RUNTIME_CONTROL_EVIDENCE_ID = "xaca-runtime-control-1"
RUNTIME_CONTROL_EVIDENCE_HASH = (
    "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
)
RUNTIME_CONTROL_EVIDENCE_VERSION = "3.0.0-test"
RUNTIME_APPROVED = [{
    "evidenceId": RUNTIME_CONTROL_EVIDENCE_ID,
    "evidenceHash": RUNTIME_CONTROL_EVIDENCE_HASH,
    "engineVersion": RUNTIME_CONTROL_EVIDENCE_VERSION,
}]


def _fixture(name):
    with open(_FIXTURES / name, "r", encoding="utf-8") as f:
        return json.load(f)


def _experimental():
    return _fixture("xfilter4_experimental.json")


def _certified():
    return _fixture("xfilter4_certified.json")


class XacaContractMirrorTest(unittest.TestCase):

    def test_valid_experimental_fixture_passes_with_warning(self):
        manifest = _experimental()
        self.assertIsNone(vp.validate_xfilter4_top_level(manifest))
        result = vp.validate_xfilter4_contract(manifest)
        self.assertTrue(result.is_valid, result.error_reason)
        self.assertIn(
            "xaca.variant.experimental: variant 'universal' is experimental and not production-compatible",
            result.warnings,
        )
        contract = result.contract
        self.assertEqual("main_overlay", contract["requiredEffects"][0]["id"])
        self.assertEqual(["tex_main"], contract["requiredEffects"][0]["assets"])
        self.assertEqual(["strength"], contract["requiredEffects"][0]["parameters"])
        self.assertTrue(all(contract["preserve"].values()))
        self.assertEqual("universal", contract["variants"][0]["id"])
        self.assertEqual("experimental", contract["variants"][0]["status"])
        self.assertFalse(contract["variants"][0]["evidenceApproved"])
        self.assertFalse(contract["variants"][0]["productionCompatible"])
        self.assertEqual("universal_unlit", contract["variants"][0]["execution"]["main_overlay"])
        self.assertEqual("gpu.requiredGlEsVersion", contract["capabilityRequirements"][0]["key"])

        ok, err, warnings = xcc.check_manifest(manifest)
        self.assertTrue(ok, err)
        self.assertIn(
            "xaca.variant.experimental: variant 'universal' is experimental and not production-compatible",
            warnings,
        )

    def test_certified_variant_requires_approved_evidence(self):
        manifest = _certified()
        unapproved = vp.validate_xfilter4_contract(manifest)
        self.assertFalse(unapproved.is_valid)
        self.assertIn(
            "variant 'certified_alt' claims certified status without approved engine evidence",
            unapproved.error_reason,
        )

        approved = vp.validate_xfilter4_contract(manifest, APPROVED)
        self.assertTrue(approved.is_valid, approved.error_reason)
        universal, certified = approved.contract["variants"]
        self.assertEqual("certified_alt", certified["id"])
        self.assertEqual("certified", certified["status"])
        self.assertTrue(certified["evidenceApproved"])
        self.assertTrue(certified["productionCompatible"])
        self.assertEqual("certified_unlit", certified["execution"]["main_overlay"])
        self.assertEqual(EVIDENCE_ID, certified["certification"]["evidenceId"])
        self.assertFalse(universal["productionCompatible"])

        wrong_hash = copy.deepcopy(APPROVED)
        wrong_hash[0]["evidenceHash"] = "f" * 64
        self.assertFalse(vp.validate_xfilter4_contract(manifest, wrong_hash).is_valid)
        wrong_version = copy.deepcopy(APPROVED)
        wrong_version[0]["engineVersion"] = "9.9.9"
        self.assertFalse(vp.validate_xfilter4_contract(manifest, wrong_version).is_valid)

    def test_legacy_tier_fields_and_top_level_fields_fail_closed(self):
        with_tiers = _experimental()
        with_tiers["tiers"] = {}
        error = vp.validate_xfilter4_top_level(with_tiers)
        self.assertIn(
            "Unknown or legacy field 'tiers' in xfilter/4 manifest",
            error,
        )
        ok, err, _ = xcc.check_manifest(with_tiers)
        self.assertFalse(ok)
        self.assertIn("Unknown or legacy field 'tiers'", err)

        with_min_tier = _experimental()
        with_min_tier["minTier"] = "B"
        self.assertIn(
            "Unknown or legacy field 'minTier'",
            vp.validate_xfilter4_top_level(with_min_tier),
        )

        with_requires_min_tier = _experimental()
        with_requires_min_tier["requires"] = {"minTier": "B"}
        result = vp.validate_xfilter4_contract(with_requires_min_tier)
        self.assertFalse(result.is_valid)
        self.assertIn("does not accept requires.minTier", result.error_reason)

        unknown_top = _experimental()
        unknown_top["mystery"] = True
        self.assertIn(
            "Unknown or legacy field 'mystery' in xfilter/4 manifest",
            vp.validate_xfilter4_top_level(unknown_top),
        )

    def test_xfilter4_budgets_are_required_and_strict(self):
        missing = _experimental()
        del missing["budgets"]
        result = vp.validate_xfilter4_contract(missing)
        self.assertFalse(result.is_valid)
        self.assertEqual(
            "xaca.contract: xfilter/4 requires a non-empty typed 'budgets' object",
            result.error_reason,
        )

        unknown_key = _experimental()
        unknown_key["budgets"]["maxParticles"] = 5
        errors, _ = vp.validate_budgets(unknown_key, "/nonexistent")
        self.assertIn(
            "budget.unknownKey: unknown budgets key 'maxParticles' in xfilter/4 manifest (fails closed)",
            errors,
        )
        # xfilter/3 message identity is preserved.
        x3 = {"schema": "xfilter/3", "assets": [], "budgets": {"maxParticles": 5}}
        errors3, _ = vp.validate_budgets(x3, "/nonexistent")
        self.assertIn(
            "budget.unknownKey: unknown budgets key 'maxParticles' in xfilter/3 manifest (fails closed)",
            errors3,
        )

    def test_structure_and_reference_errors_match_kotlin(self):
        def assert_error(expected, mutate):
            manifest = _experimental()
            mutate(manifest)
            result = vp.validate_xfilter4_contract(manifest)
            self.assertFalse(result.is_valid, expected)
            self.assertIn(expected, result.error_reason)
            self.assertIsNone(result.contract)

        assert_error("missing required 'visualContract' object", lambda m: m.pop("visualContract"))
        assert_error(
            "visualContract.requiredEffects must not be empty",
            lambda m: m["visualContract"].__setitem__("requiredEffects", []),
        )
        assert_error(
            "unknown visualContract field 'extra' (fails closed)",
            lambda m: m["visualContract"].__setitem__("extra", True),
        )
        assert_error(
            "unknown requiredEffects field 'extra' (fails closed)",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("extra", True),
        )
        assert_error(
            "unknown node 'ghost'",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("nodes", ["ghost"]),
        )
        assert_error(
            "unknown pass 'ghost'",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("passes", ["ghost"]),
        )
        assert_error(
            "unknown material 'ghost'",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("materials", ["ghost"]),
        )
        assert_error(
            "unknown asset 'ghost'",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__(
                "assets", ["tex_main", "ghost"]
            ),
        )
        assert_error(
            "unknown parameter 'ghost'",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("parameters", ["ghost"]),
        )
        assert_error(
            "must reference at least one node, pass, material or asset",
            lambda m: (
                m["visualContract"]["requiredEffects"][0].__setitem__("assets", []),
                m["visualContract"]["requiredEffects"][0].__setitem__("parameters", []),
            ),
        )
        assert_error(
            "duplicate required effect id 'main_overlay'",
            lambda m: m["visualContract"]["requiredEffects"].append(
                copy.deepcopy(m["visualContract"]["requiredEffects"][0])
            ),
        )
        assert_error(
            "visualContract.preserve.multiFace must be true",
            lambda m: m["visualContract"]["preserve"].__setitem__("multiFace", False),
        )
        assert_error(
            "visualContract.preserve.animations must be true",
            lambda m: m["visualContract"]["preserve"].pop("animations"),
        )
        assert_error("preserve must be an object", lambda m: m["visualContract"].pop("preserve"))
        assert_error("missing required 'variants' array", lambda m: m.pop("variants"))
        assert_error("variants must not be empty", lambda m: m.__setitem__("variants", []))
        assert_error(
            "unknown variants[0] field 'extra' (fails closed)",
            lambda m: m["variants"][0].__setitem__("extra", True),
        )
        assert_error(
            "variants[0].id must be non-empty",
            lambda m: m["variants"][0].__setitem__("id", " "),
        )
        assert_error(
            "status must be 'certified' or 'experimental'",
            lambda m: m["variants"][0].__setitem__("status", "beta"),
        )
        assert_error(
            "must declare at least one asset",
            lambda m: m["variants"][0].__setitem__("assets", []),
        )
        assert_error(
            "universal references unknown asset 'ghost'",
            lambda m: m["variants"][0].__setitem__("assets", ["ghost"]),
        )
        assert_error(
            "requires an 'execution' object",
            lambda m: m["variants"][0].pop("execution"),
        )
        assert_error(
            "execution references unknown required effect 'ghost_effect'",
            lambda m: m["variants"][0]["execution"].__setitem__("ghost_effect", "impl"),
        )
        assert_error(
            "execution 'main_overlay' must be non-empty",
            lambda m: m["variants"][0]["execution"].__setitem__("main_overlay", " "),
        )
        assert_error(
            "duplicate variant id 'universal'",
            lambda m: m["variants"].append(copy.deepcopy(m["variants"][0])),
        )
        assert_error(
            "variants[0] must be the 'universal' variant",
            lambda m: m["variants"][0].__setitem__("id", "primary"),
        )
        assert_error(
            "universal variant must provide execution for required effect 'main_overlay'",
            lambda m: m["variants"][0].__setitem__("execution", {}),
        )
        assert_error(
            "certified variant 'universal' requires certification metadata",
            lambda m: m["variants"][0].__setitem__("status", "certified"),
        )

    def test_certification_metadata_fails_closed(self):
        def assert_cert_error(expected, mutate):
            manifest = _certified()
            mutate(manifest["variants"][1]["certification"])
            result = vp.validate_xfilter4_contract(manifest, APPROVED)
            self.assertFalse(result.is_valid, expected)
            self.assertIn(expected, result.error_reason)

        assert_cert_error(
            "evidenceHash must be 64 hex characters",
            lambda c: c.__setitem__("evidenceHash", "not-a-hash"),
        )
        assert_cert_error(
            "approvedAt must be YYYY-MM-DD",
            lambda c: c.__setitem__("approvedAt", "26-12-2026"),
        )
        assert_cert_error(
            "must name at least one reference fixture",
            lambda c: c.__setitem__("referenceFixtures", []),
        )
        assert_cert_error(
            "evidenceId must be non-empty",
            lambda c: c.__setitem__("evidenceId", " "),
        )
        assert_cert_error(
            "unknown certification field 'extra' (fails closed)",
            lambda c: c.__setitem__("extra", True),
        )
        assert_cert_error(
            "referenceFixtures' must be an array of strings",
            lambda c: c.__setitem__("referenceFixtures", "not-an-array"),
        )

    def test_capability_requirements_validate_key_type_operator_and_value(self):
        def assert_cap_error(expected, mutate):
            manifest = _experimental()
            mutate(manifest["capabilityRequirements"][0])
            result = vp.validate_xfilter4_contract(manifest)
            self.assertFalse(result.is_valid, expected)
            self.assertIn(expected, result.error_reason)

        assert_cap_error(
            "unknown capability key 'gpu.unknown'",
            lambda c: c.__setitem__("key", "gpu.unknown"),
        )
        assert_cap_error(
            "type must be int, float, boolean or string",
            lambda c: c.__setitem__("type", "decimal"),
        )
        assert_cap_error(
            "key 'gpu.requiredGlEsVersion' requires type string, got boolean",
            lambda c: c.update({"type": "boolean", "value": True}),
        )
        assert_cap_error("unsupported operator '~='", lambda c: c.__setitem__("op", "~="))
        assert_cap_error(
            "operator '>' is not valid for type string",
            lambda c: c.__setitem__("op", ">"),
        )
        assert_cap_error("requires a 'value'", lambda c: c.pop("value"))
        assert_cap_error(
            "'in' requires an array value",
            lambda c: c.update({"op": "in", "value": "3.0"}),
        )
        assert_cap_error(
            "'in' value must not be empty",
            lambda c: c.update({"op": "in", "value": []}),
        )
        assert_cap_error("expected a string", lambda c: c.__setitem__("value", 3.0))
        assert_cap_error(
            "gpu.gpuClass must be one of ENTRY, HIGH, LOW, MID, UNKNOWN",
            lambda c: c.update({"key": "gpu.gpuClass", "value": "TURBO"}),
        )
        assert_cap_error(
            "unknown capabilityRequirements[0] field 'extra' (fails closed)",
            lambda c: c.__setitem__("extra", True),
        )

        numeric = _experimental()
        numeric["capabilityRequirements"] = [{
            "key": "memory.memoryClassMb",
            "type": "int",
            "op": ">=",
            "value": 128,
        }]
        self.assertTrue(vp.validate_xfilter4_contract(numeric).is_valid)

        list_form = _experimental()
        list_form["capabilityRequirements"] = [{
            "key": "gpu.gpuClass",
            "type": "string",
            "op": "in",
            "value": ["MID", "HIGH"],
        }]
        self.assertTrue(vp.validate_xfilter4_contract(list_form).is_valid)

        # Booleans must not be accepted as integers.
        bool_int = _experimental()
        bool_int["capabilityRequirements"] = [{
            "key": "compute.cpuCoreCount",
            "type": "int",
            "op": ">=",
            "value": True,
        }]
        result = vp.validate_xfilter4_contract(bool_int)
        self.assertFalse(result.is_valid)
        self.assertIn("expected an integer", result.error_reason)

    def test_runtime_controls_require_approved_engine_evidence(self):
        manifest = _fixture("xfilter4_runtime_controls.json")
        unapproved = vp.validate_xfilter4_contract(manifest)
        self.assertFalse(unapproved.is_valid)
        self.assertIn(
            "runtimeControl 'skin_half_res' claims certified status without approved engine evidence",
            unapproved.error_reason,
        )

        approved = vp.validate_xfilter4_contract(manifest, RUNTIME_APPROVED)
        self.assertTrue(approved.is_valid, approved.error_reason)
        controls = approved.contract["runtimeControls"]
        self.assertEqual(1, len(controls))
        control = controls[0]
        self.assertEqual("skin_half_res", control["id"])
        self.assertEqual("postScale", control["kind"])
        self.assertEqual(["skin_pass"], control["nodes"])
        self.assertEqual(0.5, control["scale"])
        self.assertTrue(control["evidenceApproved"])
        self.assertTrue(control["productionCompatible"])
        self.assertEqual(RUNTIME_CONTROL_EVIDENCE_ID, control["certification"]["evidenceId"])

        # The standalone checker follows the same engine-approval rule.
        ok, err, _ = xcc.check_manifest(manifest)
        self.assertFalse(ok)
        self.assertIn("runtimeControl 'skin_half_res' claims certified status", err)
        ok, err, _ = xcc.check_manifest(manifest, RUNTIME_APPROVED)
        self.assertTrue(ok, err)

        wrong_hash = copy.deepcopy(RUNTIME_APPROVED)
        wrong_hash[0]["evidenceHash"] = "f" * 64
        self.assertFalse(vp.validate_xfilter4_contract(manifest, wrong_hash).is_valid)
        wrong_version = copy.deepcopy(RUNTIME_APPROVED)
        wrong_version[0]["engineVersion"] = "9.9.9"
        self.assertFalse(vp.validate_xfilter4_contract(manifest, wrong_version).is_valid)

        # Legacy xfilter/3 packages keep compiling/validating without xfilter/4 contract fields.
        legacy = {
            "schema": "xfilter/3",
            "id": "legacy_no_controls",
            "name": "Legacy",
            "assets": [],
            "budgets": {"maxPackageBytes": 1024},
        }
        self.assertIsNone(vp.validate_xfilter4_top_level(legacy))

    def test_runtime_control_declarations_fail_closed(self):
        def assert_error(expected, mutate):
            manifest = _fixture("xfilter4_runtime_controls.json")
            mutate(manifest)
            result = vp.validate_xfilter4_contract(manifest, RUNTIME_APPROVED)
            self.assertFalse(result.is_valid, expected)
            self.assertIn(expected, result.error_reason)
            self.assertIsNone(result.contract)

        def control(m):
            return m["visualContract"]["runtimeControls"][0]

        assert_error(
            "unknown runtimeControls[0] field 'extra' (fails closed)",
            lambda m: control(m).__setitem__("extra", True),
        )
        assert_error(
            "runtimeControls[0].id must be non-empty",
            lambda m: control(m).__setitem__("id", " "),
        )
        assert_error(
            "kind must be 'postScale' (unsupported control kinds fail closed)",
            lambda m: control(m).__setitem__("kind", "hideNode"),
        )
        assert_error(
            "must declare at least one node",
            lambda m: control(m).__setitem__("nodes", []),
        )
        assert_error(
            "references unknown node 'ghost'",
            lambda m: control(m).__setitem__("nodes", ["ghost"]),
        )
        assert_error(
            "is not part of any requiredEffect",
            lambda m: m["visualContract"]["requiredEffects"][0].__setitem__("nodes", []),
        )
        assert_error(
            "scale must be 0.25 or 0.5",
            lambda m: control(m).__setitem__("scale", 0.33),
        )
        assert_error(
            "requires certification metadata",
            lambda m: control(m).pop("certification"),
        )
        assert_error(
            "certification.evidenceHash must be 64 hex characters",
            lambda m: control(m)["certification"].__setitem__("evidenceHash", "abc"),
        )
        assert_error(
            "certification must name at least one reference fixture",
            lambda m: control(m)["certification"].__setitem__("referenceFixtures", []),
        )
        assert_error(
            "duplicate runtimeControl id 'skin_half_res'",
            lambda m: m["visualContract"]["runtimeControls"].append(copy.deepcopy(control(m))),
        )
        assert_error(
            "must be a post node",
            lambda m: (
                m["nodes"].append({"id": "sprite_node", "type": "sprite"}),
                m["visualContract"]["requiredEffects"][0]["nodes"].append("sprite_node"),
                control(m).__setitem__("nodes", ["sprite_node"]),
            ),
        )
        assert_error(
            "not a supported scalable post effect",
            lambda m: m["nodes"][0].__setitem__("effect", "colorGrade"),
        )
        bad_container = _fixture("xfilter4_runtime_controls.json")
        bad_container["visualContract"]["runtimeControls"] = {}
        result = vp.validate_xfilter4_contract(bad_container, RUNTIME_APPROVED)
        self.assertFalse(result.is_valid)
        self.assertIn("runtimeControls must be an array of objects", result.error_reason)

    def test_validate_package_cli_path_for_xfilter4_and_legacy(self):
        def write_pkg(fixture, name):
            directory = Path(tmp) / name
            (directory / "assets").mkdir(parents=True)
            (directory / "assets" / "tex.png").write_bytes(
                b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\x00"
            )
            with open(directory / "manifest.json", "w", encoding="utf-8") as f:
                json.dump(fixture, f)
            return str(directory)

        with tempfile.TemporaryDirectory() as tmp:
            experimental_dir = write_pkg(_experimental(), "experimental")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = vp.validate_package(experimental_dir)
            self.assertEqual(0, rc, out.getvalue())
            self.assertIn(
                "Warning: xaca.variant.experimental: variant 'universal' is experimental",
                out.getvalue(),
            )

            certified_dir = write_pkg(_certified(), "certified")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = vp.validate_package(certified_dir)
            self.assertEqual(1, rc, out.getvalue())
            self.assertIn("claims certified status without approved engine evidence", out.getvalue())

            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = vp.validate_package(certified_dir, approved_evidence=APPROVED)
            self.assertEqual(0, rc, out.getvalue())

            legacy = {
                "schema": "xfilter/3",
                "id": "legacy_fixture",
                "name": "Legacy Fixture",
                "assets": [{"id": "tex_main", "type": "image", "path": "assets/tex.png"}],
                "budgets": {"maxPackageBytes": 65536},
            }
            legacy_dir = write_pkg(legacy, "legacy")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = vp.validate_package(legacy_dir)
            self.assertEqual(0, rc, out.getvalue())


if __name__ == "__main__":
    unittest.main(verbosity=2)
