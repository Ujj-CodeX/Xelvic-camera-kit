#!/usr/bin/env python3
"""
Xelvic Camera Engine - Package Validator CLI
README Section 6, 21 Step 3, & Section 25.
Validates package structure, manifest schema, asset hashes, file sizes, and signatures.
"""

import sys
import os
import json
import hashlib
import math
import re
import struct
import zlib

try:
    import jsonschema
except ImportError:
    # Fallback to manual verification if jsonschema is not installed in the current environment
    jsonschema = None

XFILTER3_SCHEMA = {
    "$schema": "http://json-schema.org/draft-07/schema#",
    "title": "XFilter3Manifest",
    "type": "object",
    "required": ["id", "name"],
    "properties": {
        "schema": {"type": "string"},
        "id": {"type": "string"},
        "name": {"type": "string"},
        "version": {"type": "string"},
        "description": {"type": "string"},
        "preview": {
            "type": "object",
            "properties": {
                "path": {"type": "string"},
                "role": {"type": "string"}
            }
        },
        "requires": {
            "type": "object",
            "properties": {
                "runtime": {"type": "integer"},
                "features": {"type": "array", "items": {"type": "string"}},
                "faces": {"type": "integer"}
            }
        },
        "assets": {
            "type": "array",
            "items": {
                "type": "object",
                "required": ["id", "path"],
                "properties": {
                    "id": {"type": "string"},
                    "type": {"type": "string", "enum": ["image", "texture", "model", "glb", "mask", "lut"]},
                    "path": {"type": "string"},
                    "sha256": {"type": "string"},
                    "bytes": {"type": "integer"},
                    "colorSpace": {"type": "string"},
                    "mipmaps": {"type": "boolean"},
                    "maxSize": {"type": "integer"}
                }
            }
        },
        "params": {"type": "object"},
        "anchors": {"type": "object"},
        "materials": {"type": "object"},
        "lighting": {"type": "object"},
        "nodes": {"type": "array"},
        "signals": {"type": "object"},
        "behaviors": {"type": "array"},
        "lifecycle": {"type": "object"},
        "tiers": {"type": ["array", "object"]},
        "minTier": {"type": "string"},
        "photo": {"type": "object"},
        "budgets": {"type": "object"}
    },
    "additionalProperties": True
}

# ---------------------------------------------------------------------------------------------------
# XACA X3: opt-in xfilter/4 visual contract and variants. Mirrors `XFilter4ContractValidator` and
# `PackageValidator` in Kotlin. Structure and references only; variant selection is X4. A package
# cannot certify itself: a `certified` variant must match engine-approved evidence.
# ---------------------------------------------------------------------------------------------------

XACA_NORMATIVE_XFILTER3_FIELDS = {
    "schema", "id", "name", "version", "description", "preview",
    "requires", "assets", "params", "anchors", "materials", "lighting",
    "nodes", "passes", "masks", "signals", "behaviors", "lifecycle", "tiers", "minTier",
    "photo", "budgets", "compatibility", "renderGraph",
}
XACA_NORMATIVE_XFILTER4_FIELDS = (
    XACA_NORMATIVE_XFILTER3_FIELDS - {"tiers", "minTier"}
) | {"visualContract", "variants", "capabilityRequirements"}

XACA_VISUAL_CONTRACT_FIELDS = {"requiredEffects", "preserve", "runtimeControls"}
XACA_REQUIRED_EFFECT_FIELDS = {"id", "nodes", "passes", "materials", "assets", "parameters"}
XACA_RUNTIME_CONTROL_FIELDS = {"id", "kind", "nodes", "scale", "certification"}
XACA_RUNTIME_CONTROL_SCALES = {0.25, 0.5}
XACA_SCALABLE_POST_EFFECTS = {"skinSoften", "bilateral", "softFocus"}
XACA_PRESERVE_FIELDS = {
    "conditionalVisibility", "animations", "triggers", "faceLifecycle", "userParameters", "multiFace",
}
XACA_VARIANT_FIELDS = {"id", "status", "assets", "execution", "capabilityRequirements", "certification"}
XACA_CAPABILITY_REQUIREMENT_FIELDS = {"key", "type", "op", "value"}
XACA_CERTIFICATION_FIELDS = {
    "evidenceId", "evidenceHash", "engineVersion", "approvedBy", "approvedAt", "referenceFixtures",
}
XACA_HEX_64 = re.compile(r"^[0-9a-fA-F]{64}$")
XACA_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
XACA_CAPABILITY_KEYS = {
    "gpu.renderer": "string",
    "gpu.vendor": "string",
    "gpu.gpuClass": "string",
    "gpu.requiredGlEsVersion": "string",
    "compute.cpuCoreCount": "int",
    "compute.lowRamDevice": "boolean",
    "compute.entryDeviceClass": "boolean",
    "compute.inferenceDelegate": "string",
    "memory.totalRamBytes": "int",
    "memory.memoryClassMb": "int",
    "camera.hasCamera": "boolean",
    "camera.displayMaxRefreshHz": "float",
    "thermal.statusApiSupported": "boolean",
    "thermal.headroomApiSupported": "boolean",
}
XACA_GPU_CLASS_VALUES = {"HIGH", "MID", "LOW", "ENTRY", "UNKNOWN"}
XACA_PRESERVE_KEYS = (
    "conditionalVisibility", "animations", "triggers", "faceLifecycle", "userParameters", "multiFace",
)


class XacaContractResult:
    def __init__(self, contract=None, error_reason=None, warnings=None):
        self.contract = contract
        self.error_reason = error_reason
        self.warnings = list(warnings or [])

    @property
    def is_valid(self):
        return self.error_reason is None


def _xaca_opt_string(obj, key, default=""):
    if key not in obj or obj[key] is None:
        return default
    value = obj[key]
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def _xaca_unknown_key(obj, allowed):
    for key in obj:
        if key not in allowed:
            return key
    return None


def validate_xfilter4_top_level(manifest):
    """Strict top-level allow-list for xfilter/4 (legacy tier fields are rejected)."""
    if not isinstance(manifest, dict):
        return "xaca.contract: manifest must be a JSON object"
    for key in manifest:
        if key not in XACA_NORMATIVE_XFILTER4_FIELDS:
            return (
                f"Unknown or legacy field '{key}' in xfilter/4 manifest (fails closed; "
                f"legacy tier profiles are not xfilter/4 visual variants)"
            )
    return None


def _xaca_string_array(obj, key, label):
    if key not in obj:
        return [], None
    array = obj[key]
    if not isinstance(array, list):
        return None, f"xaca.contract: {label} '{key}' must be an array of strings"
    values = []
    for i, raw in enumerate(array):
        if not isinstance(raw, str):
            return None, f"xaca.contract: {label} '{key}'[{i}] must be a non-empty string"
        trimmed = raw.strip()
        if not trimmed:
            return None, f"xaca.contract: {label} '{key}'[{i}] must be a non-empty string"
        values.append(trimmed)
    return values, None


def _xaca_check_refs(values, declared, kind, label):
    for value in values:
        if value not in declared:
            return f"xaca.contract: {label} references unknown {kind} '{value}'"
    return None


class _XacaDeclaredIds:
    def __init__(self, nodes, passes, materials, assets, params):
        self.nodes = nodes
        self.passes = passes
        self.materials = materials
        self.assets = assets
        self.params = params


def _xaca_post_node_effects(manifest):
    """Declared post node id -> authored effect name (X5.4 runtime-control validation)."""
    out = {}
    for node in manifest.get("nodes") or []:
        if not isinstance(node, dict):
            continue
        node_id = _xaca_opt_string(node, "id")
        if node_id.strip() and node.get("type") == "post":
            out[node_id] = _xaca_opt_string(node, "effect")
    return out


def _xaca_declared_ids(manifest):
    nodes = set()
    for node in manifest.get("nodes") or []:
        if isinstance(node, dict):
            node_id = _xaca_opt_string(node, "id").strip()
            if node_id:
                nodes.add(_xaca_opt_string(node, "id"))
    passes = set()
    for p in manifest.get("passes") or []:
        if isinstance(p, dict):
            pass_id = _xaca_opt_string(p, "id").strip()
            if pass_id:
                passes.add(_xaca_opt_string(p, "id"))
    materials_obj = manifest.get("materials")
    materials = set(materials_obj.keys()) if isinstance(materials_obj, dict) else set()
    assets = set()
    for asset in manifest.get("assets") or []:
        if isinstance(asset, dict):
            asset_id = _xaca_opt_string(asset, "id").strip()
            if asset_id:
                assets.add(_xaca_opt_string(asset, "id"))
    params_obj = manifest.get("params")
    params = set(params_obj.keys()) if isinstance(params_obj, dict) else set()
    return _XacaDeclaredIds(nodes, passes, materials, assets, params)


def _xaca_parse_required_effect(obj, declared, seen_ids):
    unknown = _xaca_unknown_key(obj, XACA_REQUIRED_EFFECT_FIELDS)
    if unknown is not None:
        return None, f"xaca.contract: unknown requiredEffects field '{unknown}' (fails closed)"
    effect_id = _xaca_opt_string(obj, "id").strip()
    if not effect_id:
        return None, "xaca.contract: requiredEffects[].id must be non-empty"
    if effect_id in seen_ids:
        return None, f"xaca.contract: duplicate required effect id '{effect_id}'"
    seen_ids.add(effect_id)

    parsed_arrays = {}
    for key in ("nodes", "passes", "materials", "assets", "parameters"):
        values, err = _xaca_string_array(obj, key, f"required effect '{effect_id}'")
        if err:
            return None, err
        parsed_arrays[key] = values

    if not (parsed_arrays["nodes"] or parsed_arrays["passes"] or parsed_arrays["materials"] or parsed_arrays["assets"]):
        return None, (
            f"xaca.contract: required effect '{effect_id}' must reference at least one "
            f"node, pass, material or asset"
        )
    for key, declared_set, kind in (
        ("nodes", declared.nodes, "node"),
        ("passes", declared.passes, "pass"),
        ("materials", declared.materials, "material"),
        ("assets", declared.assets, "asset"),
        ("parameters", declared.params, "parameter"),
    ):
        err = _xaca_check_refs(parsed_arrays[key], declared_set, kind, effect_id)
        if err:
            return None, err

    return {
        "id": effect_id,
        "nodes": parsed_arrays["nodes"],
        "passes": parsed_arrays["passes"],
        "materials": parsed_arrays["materials"],
        "assets": parsed_arrays["assets"],
        "parameters": parsed_arrays["parameters"],
    }, None


def _xaca_parse_capability_value(raw, ctype, key):
    if ctype == "int":
        if isinstance(raw, bool) or not isinstance(raw, (int, float)):
            return None, "expected an integer"
        number = float(raw)
        if not math.isfinite(number) or number != math.floor(number):
            return None, "expected an integer"
        return int(raw), None
    if ctype == "float":
        if isinstance(raw, bool) or not isinstance(raw, (int, float)):
            return None, "expected a finite number"
        number = float(raw)
        if not math.isfinite(number):
            return None, "expected a finite number"
        return number, None
    if ctype == "boolean":
        if not isinstance(raw, bool):
            return None, "expected a boolean"
        return raw, None
    if not isinstance(raw, str):
        return None, "expected a string"
    if not raw.strip():
        return None, "expected a non-empty string"
    if key == "gpu.gpuClass" and raw not in XACA_GPU_CLASS_VALUES:
        return None, "gpu.gpuClass must be one of ENTRY, HIGH, LOW, MID, UNKNOWN"
    return raw, None


def _xaca_parse_capability_requirements(array, path):
    requirements = []
    for i, obj in enumerate(array):
        if not isinstance(obj, dict):
            return None, f"xaca.contract: {path}[{i}] must be an object"
        unknown = _xaca_unknown_key(obj, XACA_CAPABILITY_REQUIREMENT_FIELDS)
        if unknown is not None:
            return None, f"xaca.contract: unknown {path}[{i}] field '{unknown}' (fails closed)"
        key = _xaca_opt_string(obj, "key").strip()
        expected_type = XACA_CAPABILITY_KEYS.get(key)
        if expected_type is None:
            return None, f"xaca.contract: {path}[{i}] unknown capability key '{key}'"
        raw_type = _xaca_opt_string(obj, "type").strip().lower()
        if raw_type not in ("int", "float", "boolean", "string"):
            return None, f"xaca.contract: {path}[{i}] type must be int, float, boolean or string"
        if raw_type != expected_type:
            return None, (
                f"xaca.contract: {path}[{i}] key '{key}' requires type {expected_type}, got {raw_type}"
            )
        raw_op = _xaca_opt_string(obj, "op").strip()
        op_map = {"==": "EQ", "!=": "NE", ">=": "GE", "<=": "LE", ">": "GT", "<": "LT", "in": "IN"}
        op = op_map.get(raw_op)
        if op is None:
            return None, f"xaca.contract: {path}[{i}] unsupported operator '{raw_op}'"
        if raw_type in ("string", "boolean") and op not in ("EQ", "NE", "IN"):
            return None, f"xaca.contract: {path}[{i}] operator '{raw_op}' is not valid for type {raw_type}"
        if "value" not in obj or obj["value"] is None:
            return None, f"xaca.contract: {path}[{i}] requires a 'value'"
        raw_value = obj["value"]
        if op == "IN":
            if not isinstance(raw_value, list):
                return None, f"xaca.contract: {path}[{i}] 'in' requires an array value"
            if not raw_value:
                return None, f"xaca.contract: {path}[{i}] 'in' value must not be empty"
            values = []
            for j, entry in enumerate(raw_value):
                parsed, err = _xaca_parse_capability_value(entry, raw_type, key)
                if err:
                    return None, f"xaca.contract: {path}[{i}].value[{j}]: {err}"
                values.append(parsed)
            value = values
        else:
            parsed, err = _xaca_parse_capability_value(raw_value, raw_type, key)
            if err:
                return None, f"xaca.contract: {path}[{i}].value: {err}"
            value = parsed
        requirements.append({"key": key, "type": raw_type, "op": op, "value": value})
    return requirements, None


def _xaca_parse_certification(obj, subject):
    unknown = _xaca_unknown_key(obj, XACA_CERTIFICATION_FIELDS)
    if unknown is not None:
        return None, f"xaca.contract: unknown certification field '{unknown}' (fails closed)"
    evidence_id = _xaca_opt_string(obj, "evidenceId").strip()
    if not evidence_id:
        return None, f"xaca.contract: {subject} certification.evidenceId must be non-empty"
    evidence_hash = _xaca_opt_string(obj, "evidenceHash").strip()
    if not XACA_HEX_64.match(evidence_hash):
        return None, f"xaca.contract: {subject} certification.evidenceHash must be 64 hex characters"
    engine_version = _xaca_opt_string(obj, "engineVersion").strip()
    if not engine_version:
        return None, f"xaca.contract: {subject} certification.engineVersion must be non-empty"
    approved_by = _xaca_opt_string(obj, "approvedBy").strip()
    if not approved_by:
        return None, f"xaca.contract: {subject} certification.approvedBy must be non-empty"
    approved_at = _xaca_opt_string(obj, "approvedAt").strip()
    if not XACA_DATE.match(approved_at):
        return None, f"xaca.contract: {subject} certification.approvedAt must be YYYY-MM-DD"
    fixtures, err = _xaca_string_array(obj, "referenceFixtures", f"{subject} certification")
    if err:
        return None, err
    return {
        "evidenceId": evidence_id,
        "evidenceHash": evidence_hash,
        "engineVersion": engine_version,
        "approvedBy": approved_by,
        "approvedAt": approved_at,
        "referenceFixtures": fixtures,
    }, None


def _xaca_evidence_approves(certification, approved_evidence):
    for entry in approved_evidence or []:
        if not isinstance(entry, dict):
            continue
        if (
            entry.get("evidenceId") == certification["evidenceId"]
            and str(entry.get("evidenceHash", "")).lower() == certification["evidenceHash"].lower()
            and entry.get("engineVersion") == certification["engineVersion"]
        ):
            return True
    return False


def _xaca_parse_variant(obj, index, declared, effect_ids, approved_evidence, warnings):
    unknown = _xaca_unknown_key(obj, XACA_VARIANT_FIELDS)
    if unknown is not None:
        return None, f"xaca.contract: unknown variants[{index}] field '{unknown}' (fails closed)"
    variant_id = _xaca_opt_string(obj, "id").strip()
    if not variant_id:
        return None, f"xaca.contract: variants[{index}].id must be non-empty"
    status_raw = _xaca_opt_string(obj, "status").strip().lower()
    if status_raw not in ("certified", "experimental"):
        return None, f"xaca.contract: variant '{variant_id}' status must be 'certified' or 'experimental'"

    assets, err = _xaca_string_array(obj, "assets", f"variant '{variant_id}'")
    if err:
        return None, err
    if not assets:
        return None, f"xaca.contract: variant '{variant_id}' must declare at least one asset"
    err = _xaca_check_refs(assets, declared.assets, "asset", variant_id)
    if err:
        return None, err

    execution_obj = obj.get("execution")
    if not isinstance(execution_obj, dict):
        return None, f"xaca.contract: variant '{variant_id}' requires an 'execution' object"
    execution = {}
    for effect_id in execution_obj:
        if effect_id not in effect_ids:
            return None, (
                f"xaca.contract: variant '{variant_id}' execution references unknown "
                f"required effect '{effect_id}'"
            )
        impl = _xaca_opt_string(execution_obj, effect_id).strip()
        if not impl:
            return None, f"xaca.contract: variant '{variant_id}' execution '{effect_id}' must be non-empty"
        execution[effect_id] = impl

    variant_caps = obj.get("capabilityRequirements")
    if isinstance(variant_caps, list):
        variant_capabilities, err = _xaca_parse_capability_requirements(
            variant_caps, f"variants[{index}].capabilityRequirements"
        )
        if err:
            return None, err
    else:
        variant_capabilities = []

    cert_obj = obj.get("certification")
    if isinstance(cert_obj, dict):
        certification, err = _xaca_parse_certification(cert_obj, f"variant '{variant_id}'")
        if err:
            return None, err
    else:
        certification = None

    evidence_approved = (
        certification is not None and _xaca_evidence_approves(certification, approved_evidence)
    )
    if status_raw == "certified":
        if certification is None:
            return None, f"xaca.contract: certified variant '{variant_id}' requires certification metadata"
        if not certification["referenceFixtures"]:
            return None, f"xaca.contract: certified variant '{variant_id}' must name at least one reference fixture"
        if not evidence_approved:
            return None, (
                f"xaca.contract: variant '{variant_id}' claims certified status without approved engine evidence"
            )
    else:
        warnings.append(
            f"xaca.variant.experimental: variant '{variant_id}' is experimental and not production-compatible"
        )
        if certification is not None and not evidence_approved:
            warnings.append(
                f"xaca.variant.experimental: variant '{variant_id}' certification metadata is not approved"
            )

    return {
        "id": variant_id,
        "status": status_raw,
        "assets": assets,
        "execution": execution,
        "capabilityRequirements": variant_capabilities,
        "certification": certification,
        "evidenceApproved": evidence_approved,
        "productionCompatible": status_raw == "certified" and evidence_approved,
    }, None


def _xaca_parse_runtime_control(
    obj, index, declared, required_effect_nodes, post_node_effects, approved_evidence
):
    unknown = _xaca_unknown_key(obj, XACA_RUNTIME_CONTROL_FIELDS)
    if unknown is not None:
        return None, f"xaca.contract: unknown runtimeControls[{index}] field '{unknown}' (fails closed)"
    control_id = _xaca_opt_string(obj, "id").strip()
    if not control_id:
        return None, f"xaca.contract: runtimeControls[{index}].id must be non-empty"
    kind_raw = _xaca_opt_string(obj, "kind").strip()
    if kind_raw != "postScale":
        return None, (
            f"xaca.contract: runtimeControl '{control_id}' kind must be 'postScale' "
            f"(unsupported control kinds fail closed)"
        )
    nodes, err = _xaca_string_array(obj, "nodes", f"runtimeControl '{control_id}'")
    if err:
        return None, err
    if not nodes:
        return None, f"xaca.contract: runtimeControl '{control_id}' must declare at least one node"
    for node_id in nodes:
        if node_id not in declared.nodes:
            return None, (
                f"xaca.contract: runtimeControl '{control_id}' references unknown node '{node_id}'"
            )
        if node_id not in required_effect_nodes:
            return None, (
                f"xaca.contract: runtimeControl '{control_id}' node '{node_id}' is not part of any requiredEffect"
            )
        if node_id not in post_node_effects:
            return None, (
                f"xaca.contract: runtimeControl '{control_id}' node '{node_id}' must be a post node"
            )
        effect_name = post_node_effects[node_id].strip()
        if effect_name.endswith("@1"):
            effect_name = effect_name[:-2]
        if effect_name not in XACA_SCALABLE_POST_EFFECTS:
            return None, (
                f"xaca.contract: runtimeControl '{control_id}' node '{node_id}' effect "
                f"'{post_node_effects[node_id]}' is not a supported scalable post effect"
            )
    scale_raw = obj.get("scale")
    scale = None
    if isinstance(scale_raw, (int, float)) and not isinstance(scale_raw, bool):
        try:
            scale = float(scale_raw)
        except (OverflowError, ValueError):
            scale = None
    if scale is None or not math.isfinite(scale) or scale not in XACA_RUNTIME_CONTROL_SCALES:
        return None, f"xaca.contract: runtimeControl '{control_id}' scale must be 0.25 or 0.5"
    cert_obj = obj.get("certification")
    if not isinstance(cert_obj, dict):
        return None, f"xaca.contract: runtimeControl '{control_id}' requires certification metadata"
    certification, err = _xaca_parse_certification(cert_obj, f"runtimeControl '{control_id}'")
    if err:
        return None, err
    if not certification["referenceFixtures"]:
        return None, (
            f"xaca.contract: runtimeControl '{control_id}' certification must name at least one reference fixture"
        )
    if not _xaca_evidence_approves(certification, approved_evidence):
        return None, (
            f"xaca.contract: runtimeControl '{control_id}' claims certified status without approved engine evidence"
        )
    return {
        "id": control_id,
        "kind": "postScale",
        "nodes": nodes,
        "scale": scale,
        "certification": certification,
        "evidenceApproved": True,
        "productionCompatible": True,
    }, None


def validate_xfilter4_contract(manifest, approved_evidence=None):
    """Mirror of Kotlin `XFilter4ContractValidator.validate`."""
    warnings = []
    if not isinstance(manifest, dict):
        return XacaContractResult(error_reason="xaca.contract: manifest must be a JSON object")

    budgets = manifest.get("budgets")
    if not isinstance(budgets, dict) or not budgets:
        return XacaContractResult(
            error_reason="xaca.contract: xfilter/4 requires a non-empty typed 'budgets' object"
        )

    requires = manifest.get("requires")
    if isinstance(requires, dict) and "minTier" in requires:
        return XacaContractResult(
            error_reason=(
                "xaca.contract: xfilter/4 does not accept requires.minTier; "
                "legacy tier profiles are not xfilter/4 visual variants"
            )
        )

    declared = _xaca_declared_ids(manifest)
    required_effects = []
    effect_ids = []
    required_effect_nodes = set()
    seen_effect_ids = set()

    visual = manifest.get("visualContract")
    if not isinstance(visual, dict):
        return XacaContractResult(error_reason="xaca.contract: missing required 'visualContract' object")
    unknown = _xaca_unknown_key(visual, XACA_VISUAL_CONTRACT_FIELDS)
    if unknown is not None:
        return XacaContractResult(
            error_reason=f"xaca.contract: unknown visualContract field '{unknown}' (fails closed)"
        )
    effects_raw = visual.get("requiredEffects")
    if not isinstance(effects_raw, list):
        return XacaContractResult(
            error_reason="xaca.contract: visualContract.requiredEffects must be a non-empty array"
        )
    if not effects_raw:
        return XacaContractResult(
            error_reason="xaca.contract: visualContract.requiredEffects must not be empty"
        )
    for i, effect_obj in enumerate(effects_raw):
        if not isinstance(effect_obj, dict):
            return XacaContractResult(
                error_reason=f"xaca.contract: visualContract.requiredEffects[{i}] must be an object"
            )
        parsed, err = _xaca_parse_required_effect(effect_obj, declared, seen_effect_ids)
        if err:
            return XacaContractResult(error_reason=err)
        required_effects.append(parsed)
        effect_ids.append(parsed["id"])
        required_effect_nodes.update(parsed["nodes"])

    preserve_obj = visual.get("preserve")
    if not isinstance(preserve_obj, dict):
        return XacaContractResult(
            error_reason="xaca.contract: visualContract.preserve must be an object"
        )
    unknown = _xaca_unknown_key(preserve_obj, XACA_PRESERVE_FIELDS)
    if unknown is not None:
        return XacaContractResult(
            error_reason=f"xaca.contract: unknown visualContract.preserve field '{unknown}' (fails closed)"
        )
    preserve = {}
    for key in XACA_PRESERVE_KEYS:
        if preserve_obj.get(key) is not True:
            return XacaContractResult(
                error_reason=f"xaca.contract: visualContract.preserve.{key} must be true"
            )
        preserve[key] = True

    runtime_controls = []
    if "runtimeControls" in visual:
        controls_raw = visual.get("runtimeControls")
        if not isinstance(controls_raw, list):
            return XacaContractResult(
                error_reason="xaca.contract: visualContract.runtimeControls must be an array of objects"
            )
        post_node_effects = _xaca_post_node_effects(manifest)
        seen_control_ids = set()
        for i, control_obj in enumerate(controls_raw):
            if not isinstance(control_obj, dict):
                return XacaContractResult(
                    error_reason=f"xaca.contract: runtimeControls[{i}] must be an object"
                )
            parsed, err = _xaca_parse_runtime_control(
                control_obj, i, declared, required_effect_nodes, post_node_effects, approved_evidence
            )
            if err:
                return XacaContractResult(error_reason=err)
            if parsed["id"] in seen_control_ids:
                return XacaContractResult(
                    error_reason=f"xaca.contract: duplicate runtimeControl id '{parsed['id']}'"
                )
            seen_control_ids.add(parsed["id"])
            runtime_controls.append(parsed)

    top_caps_raw = manifest.get("capabilityRequirements")
    if not isinstance(top_caps_raw, list):
        return XacaContractResult(
            error_reason="xaca.contract: missing required 'capabilityRequirements' array"
        )
    top_capabilities, err = _xaca_parse_capability_requirements(top_caps_raw, "capabilityRequirements")
    if err:
        return XacaContractResult(error_reason=err)

    variants_raw = manifest.get("variants")
    if not isinstance(variants_raw, list):
        return XacaContractResult(error_reason="xaca.contract: missing required 'variants' array")
    if not variants_raw:
        return XacaContractResult(error_reason="xaca.contract: variants must not be empty")
    variants = []
    variant_ids = set()
    for i, variant_obj in enumerate(variants_raw):
        if not isinstance(variant_obj, dict):
            return XacaContractResult(error_reason=f"xaca.contract: variants[{i}] must be an object")
        parsed, err = _xaca_parse_variant(
            variant_obj, i, declared, seen_effect_ids, approved_evidence, warnings
        )
        if err:
            return XacaContractResult(error_reason=err)
        if parsed["id"] in variant_ids:
            return XacaContractResult(
                error_reason=f"xaca.contract: duplicate variant id '{parsed['id']}'"
            )
        variant_ids.add(parsed["id"])
        variants.append(parsed)

    if variants[0]["id"] != "universal":
        return XacaContractResult(
            error_reason="xaca.contract: variants[0] must be the 'universal' variant"
        )
    universal_execution = variants[0]["execution"]
    for effect_id in effect_ids:
        if effect_id not in universal_execution:
            return XacaContractResult(
                error_reason=(
                    f"xaca.contract: universal variant must provide execution for "
                    f"required effect '{effect_id}'"
                )
            )

    screen_err = screen_space_composition_error(manifest)
    if screen_err:
        return XacaContractResult(error_reason=f"xaca.contract: {screen_err}")

    return XacaContractResult(
        contract={
            "requiredEffects": required_effects,
            "preserve": preserve,
            "runtimeControls": runtime_controls,
            "variants": variants,
            "capabilityRequirements": top_capabilities,
        },
        warnings=warnings,
    )


# ---------------------------------------------------------------------------------------------------
# Category 9 Phase 2: the `budgets` contract, mirrored from `PackageBudgets` / `PackageValidator`.
#
# Three things must stay identical to the Kotlin contract or the standalone validator and the engine
# will disagree about what a package may declare: the nested allow-list, the ranges, and the
# byte measurement. The byte measurement is the DIRECTORY total (every regular file, each physical
# file once), never a sum of declared `assets[].bytes` — two shipped legacy packages carry most of
# their directory as undeclared authoring artefacts.
# ---------------------------------------------------------------------------------------------------

MB = 1024 * 1024

# key: (type, minimum, exclusive_min, maximum, label)
BUDGET_KEYS = {
    "maxNodes":             (int, 1, False, 64,              "the engine node cap (MAX_NODES = 64)"),
    "maxBehaviors":         (int, 1, False, 64,              "the engine behavior cap (MAX_BEHAVIORS = 64)"),
    "maxPackageBytes":      (int, 1, False, 50 * MB,         "the archive-safety guard (MAX_PACKAGE_BYTES = 50 MB)"),
    "maxTextureDim":        (int, 1, False, 2048,            "the engine texture-dimension cap (MAX_TEXTURE_DIMENSION = 2048)"),
    "maxTriangles":         (int, 0, False, 100000,          "the engine triangle cap (MAX_TRIANGLES = 100000)"),
    "maxSkinnedTriangles":  (int, 0, False, 60000,           "the engine skinned-triangle cap (MAX_SKINNED_TRIANGLES = 60000)"),
    "maxDrawCalls":         (int, 0, False, None,            ""),
    "maxTargets":           (int, 1, False, 8,               "the engine render-target cap (MAX_RENDER_TARGETS = 8)"),
    "maxRenderTargetBytes": (int, 0, False, 128 * MB,        "the engine render-target ceiling (MAX_RT_BYTES_1080P = 128 MB)"),
    "maxFrameMsP95":        (float, 0, True, None,           ""),
    "maxActivationMs":      (float, 0, True, None,           ""),
}

DEFAULT_MAX_PACKAGE_BYTES = 8 * MB  # content-budget default; NOT the 50 MB archive guard


def directory_bytes(package_dir):
    """Every regular file under the package root, each physical file counted once."""
    seen = set()
    total = 0
    for root, _dirs, files in os.walk(package_dir):
        for name in files:
            path = os.path.join(root, name)
            try:
                canonical = os.path.realpath(path)
            except OSError:
                canonical = os.path.abspath(path)
            if canonical in seen:
                continue
            seen.add(canonical)
            try:
                total += os.path.getsize(path)
            except OSError:
                pass
    return total


def analyze_pass_usage(manifest):
    """P4.3 mirror of engine `PassUsageAnalysis`: WARN-first zero-draw/unused-output diagnostics."""
    passes = manifest.get("passes") or []
    if not isinstance(passes, list) or not passes:
        return []

    nodes = manifest.get("nodes") or []
    node_types = {str(n.get("type", "")).strip().lower() for n in nodes if isinstance(n, dict)}
    non_drawable = {"group", "occluder", "facemesh", "eyecolor", "recolor", "post", "overlay", "trigger"}
    has_drawable = any(t not in non_drawable for t in node_types)
    has_occluder = "occluder" in node_types
    has_post = "post" in node_types
    has_overlay = "overlay" in node_types
    has_camera_pixel = bool(node_types & {"facemesh", "eyecolor", "recolor"})

    declared_targets = set()
    render_graph = manifest.get("renderGraph") or {}
    for rt in render_graph.get("renderTargets", []) or []:
        if isinstance(rt, dict) and str(rt.get("id", "")).strip():
            declared_targets.add(f"$rt:{str(rt['id']).strip()}")

    post_mask_ids = set()
    for n in nodes:
        if not isinstance(n, dict) or n.get("type") != "post":
            continue
        for key in ("mask", "region", "faceMeshRegion"):
            raw = str(n.get(key, "")).strip()
            if raw.startswith("$mask:"):
                post_mask_ids.add(raw[len("$mask:"):].strip().lower().replace("-", "_"))

    stage_map = {
        "camera_frame": "camera_frame", "cameraframe": "camera_frame", "camera": "camera_frame",
        "camera_pixel_passes": "camera_pixel", "camerapixelpasses": "camera_pixel",
        "camera_pixel": "camera_pixel", "facemesh": "camera_pixel", "eyecolor": "camera_pixel",
        "recolor": "camera_pixel",
        "clear_depth": "clear_depth", "cleardepth": "clear_depth",
        "occluders": "occluders", "occluder": "occluders",
        "opaque_nodes": "opaque", "opaquenodes": "opaque", "opaque": "opaque",
        "transparent_nodes": "transparent", "transparentnodes": "transparent",
        "transparent": "transparent", "alphalenses": "transparent",
        "post_nodes": "post", "postnodes": "post", "post": "post",
        "overlay_nodes": "overlay", "overlaynodes": "overlay", "overlay": "overlay",
        "overlays": "overlay",
        "final_output": "final", "finaloutput": "final", "present": "final", "output": "final",
    }

    def parsed(p):
        stage_raw = str(p.get("stage", p.get("kind", ""))).strip()
        template = str(p.get("template", p.get("op", stage_raw or "custom.pass@1"))).strip()
        kind = stage_map.get((stage_raw or template).lower())
        if kind is None:
            t = template.removeprefix("pass.").removeprefix("post.").removesuffix("@1").lower()
            if t.startswith("pixel.") or "recolor" in t or "eyecolor" in t:
                kind = "camera_pixel"
            elif t == "post.chain":
                kind = "post"
            elif t.startswith("overlay"):
                kind = "overlay"
            else:
                kind = "custom"
        reads = []
        if isinstance(p.get("reads"), list):
            reads = [str(x).strip() for x in p["reads"] if str(x).strip()]
        else:
            one = str(p.get("read", p.get("input", ""))).strip()
            if one:
                reads = [one]
        write = str(p.get("writes", p.get("write", p.get("output", "$scene")))).strip() or "$scene"
        return kind, template, reads, write

    parsed_passes = []
    for i, p in enumerate(passes):
        if not isinstance(p, dict):
            continue
        pid = str(p.get("id", f"pass_{i}"))
        parsed_passes.append((pid, *parsed(p)))
    warnings = []
    for i, (pid, kind, template, _reads, write) in enumerate(parsed_passes):
        if kind == "custom":
            zero_draw = False
        elif kind in ("opaque", "transparent"):
            zero_draw = not has_drawable
        elif kind == "occluders":
            zero_draw = not has_occluder
        elif kind == "post":
            zero_draw = not has_post
        elif kind == "overlay":
            zero_draw = not has_overlay
        elif kind == "camera_pixel":
            zero_draw = not has_camera_pixel and not (
                "recolor" in template.lower() or "eyecolor" in template.lower()
            )
        else:
            zero_draw = False
        if zero_draw:
            warnings.append(f"pass.zeroDraw: '{pid}' draws nothing")

        if not write.startswith("$rt:") and not write.startswith("$mask:"):
            continue
        later = any(write in p[3] for p in parsed_passes[i + 1:])
        if write.startswith("$rt:"):
            consumed = later or write in declared_targets
        else:
            mask_id = write[len("$mask:"):].strip().lower().replace("-", "_")
            consumed = later or mask_id in post_mask_ids
        if not consumed:
            warnings.append(
                f"pass.unusedOutput: '{pid}' writes '{write}' with no later reader"
            )
    return warnings


def validate_budgets(manifest, package_dir):
    """Returns (errors, warnings). Mirrors PackageBudgets.resolve + validateContent."""
    errors, warnings = [], []

    # Duplicate asset ids silently overwrite at compile time; duplicate paths are legal.
    ids = [a.get("id", "") for a in manifest.get("assets", [])]
    for asset_id in ids:
        if asset_id and ids.count(asset_id) > 1:
            errors.append(f"budget.assetIdDuplicate: id '{asset_id}' declared {ids.count(asset_id)} times")
            break

    budgets = manifest.get("budgets")
    schema = manifest.get("schema") or manifest.get("engineContract")
    if budgets is None:
        budgets = {}
    if not isinstance(budgets, dict):
        errors.append(f"budget.notAnObject: 'budgets' must be a JSON object (got {type(budgets).__name__})")
        return errors, warnings

    for key, value in budgets.items():
        if key not in BUDGET_KEYS:
            if schema in ("xfilter/3", "xfilter/4"):
                errors.append(
                    f"budget.unknownKey: unknown budgets key '{key}' in {schema} manifest (fails closed)"
                )
            else:
                warnings.append(
                    f"budget.unknownKey: ignoring unknown budgets key '{key}' on legacy schema '{schema}'"
                )
            continue

        kind, minimum, exclusive_min, maximum, label = BUDGET_KEYS[key]
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            errors.append(f"budget.{key}: declared value must be a number (got {type(value).__name__})")
            continue
        if kind is int and float(value) != int(value):
            errors.append(f"budget.{key}: declared value must be a whole number (got {value})")
            continue
        if exclusive_min and value <= minimum:
            errors.append(f"budget.{key}: declared {value} must be greater than {minimum}")
            continue
        if not exclusive_min and value < minimum:
            errors.append(f"budget.{key}: declared {value} is below the minimum {minimum}")
            continue
        if maximum is not None and value > maximum:
            errors.append(f"budget.{key}: declared {value} exceeds {label}")
            continue

    if budgets.get("maxSkinnedTriangles") is not None and budgets.get("maxTriangles") is not None:
        if budgets["maxSkinnedTriangles"] > budgets["maxTriangles"]:
            errors.append(
                f"budget.maxSkinnedTriangles: declared {budgets['maxSkinnedTriangles']} exceeds the "
                f"declared maxTriangles of {budgets['maxTriangles']} "
                f"(skinned primitives are a subset of all primitives)"
            )

    # Content: the directory total. A declaration that is broken is an error; an undeclared package
    # above the 8 MB default only warns in the first release.
    if os.path.isdir(package_dir):
        total = directory_bytes(package_dir)
        declared = budgets.get("maxPackageBytes")
        if declared is not None:
            if total > declared:
                errors.append(
                    f"budget.maxPackageBytes: package directory is {total} bytes (limit {declared})"
                )
        elif total > DEFAULT_MAX_PACKAGE_BYTES:
            warnings.append(
                f"budget.maxPackageBytes: package directory is {total} bytes, above the content-budget "
                f"default of {DEFAULT_MAX_PACKAGE_BYTES} — declare maxPackageBytes or reduce the package"
            )

        # P4.5 parity: texture dimensions for PNG/JPEG/WebP/ASTC assets, mirroring
        # PackageBudgets.validateContent.
        declared_dim = budgets.get("maxTextureDim")
        for a in manifest.get("assets", []) or []:
            if not isinstance(a, dict):
                continue
            rel = a.get("path") or a.get("uri")
            if not rel:
                continue
            full = os.path.join(package_dir, rel)
            if not os.path.isfile(full):
                continue
            ext = os.path.splitext(full)[1].lower()
            if ext not in (".png", ".jpg", ".jpeg", ".astc", ".webp"):
                continue
            dims = read_image_dimensions(full)
            if not dims:
                continue
            longest = max(dims)
            if declared_dim is not None and longest > declared_dim:
                errors.append(
                    f"budget.maxTextureDim: '{os.path.basename(full)}' is {dims[0]}x{dims[1]} "
                    f"(longest edge {longest}, limit {declared_dim})"
                )
            elif longest > 2048:
                warnings.append(
                    f"budget.maxTextureDim: '{os.path.basename(full)}' is {dims[0]}x{dims[1]}, "
                    f"above the engine cap of 2048 — it is silently downsampled at upload"
                )

        # P4.7 parity: explicit role-based face-mask size guidance, mirroring PackageBudgets.
        warnings.extend(face_mask_size_warnings(manifest, package_dir))

        # Category 9 Phase 6 (P6.0): WARN-first authoring hygiene, mirroring PackageBudgets.
        warnings.extend(glb_authoring_warnings(manifest, package_dir))
        warnings.extend(duplicate_texture_warnings(manifest, package_dir))
        warnings.extend(orphan_file_warnings(manifest, package_dir))
        warnings.extend(texture_empty_space_warnings(manifest, package_dir))

    return errors, warnings


# P4.7: face-mask role -> (role name, guidance for the mask texture's longest side, px).
FACE_MASK_ROLE_LIMITS = (
    ("eyeColor", "eye color", 64),
    ("lips", "lips", 250),
    ("lashes_eyeshadow", "lashes/eyeshadow", 300),
    ("blush_face_paint", "blush/face paint", 450),
)


def _infer_face_mask_role(node):
    """Explicit role only: node type `eyeColor` or an explicit region/mask naming a face region."""
    if not isinstance(node, dict):
        return None
    if str(node.get("type", "")).strip().lower() == "eyecolor":
        return "eye color", 64
    raw = str(node.get("region") or node.get("mask") or node.get("faceMeshRegion") or "").strip()
    if not raw:
        return None
    mask_id = raw[len("$mask:"):] if raw.startswith("$mask:") else raw
    mask_id = mask_id.strip().lower().replace("-", "_")
    if mask_id in ("lips", "lips_outer"):
        return "lips", 250
    if mask_id in ("lashes", "eyelashes", "eyeshadow", "eye_shadow"):
        return "lashes/eyeshadow", 300
    if mask_id in ("skin", "cheeks", "cheek", "blush", "face_oval", "face_paint", "facepaint"):
        return "blush/face paint", 450
    return None


def _material_mask_asset_id(materials, material_id):
    mat = materials.get(material_id) if isinstance(materials, dict) else None
    if not isinstance(mat, dict):
        return None
    params = mat.get("params") if isinstance(mat.get("params"), dict) else {}
    for raw in (params.get("mask"), params.get("maskTexture"), mat.get("maskTexture")):
        if isinstance(raw, str):
            value = raw.strip()
            if value and not value.startswith("$"):
                return value
    return None


def face_mask_size_warnings(manifest, package_dir):
    """WARN-first face-mask size guidance; unknown roles/masks emit nothing."""
    warnings = []
    nodes = manifest.get("nodes")
    if not isinstance(nodes, list):
        return warnings
    materials = manifest.get("materials") if isinstance(manifest.get("materials"), dict) else {}
    assets = {}
    for a in manifest.get("assets", []) or []:
        if isinstance(a, dict) and a.get("id"):
            assets[a["id"]] = a.get("path") or a.get("uri") or ""
    seen = set()
    for node in nodes:
        role = _infer_face_mask_role(node)
        if role is None:
            continue
        role_name, limit = role
        material_id = str(node.get("material", "") or "").strip()
        if not material_id:
            continue
        mask_asset_id = _material_mask_asset_id(materials, material_id)
        if not mask_asset_id:
            continue
        rel = assets.get(mask_asset_id)
        if not rel:
            continue
        full = os.path.join(package_dir, rel)
        if not os.path.isfile(full):
            continue
        dims = read_image_dimensions(full)
        if not dims:
            continue
        longest = max(dims)
        if longest <= limit:
            continue
        key = (os.path.basename(full), role_name)
        if key in seen:
            continue
        seen.add(key)
        warnings.append(
            f"budget.faceMaskSize: '{os.path.basename(full)}' is {dims[0]}x{dims[1]} "
            f"(longest edge {longest}), above the {role_name} guidance of {limit}px"
        )
    return warnings


# ---------------------------------------------------------------------------------------------------
# Category 9 Phase 6 (P6.0): WARN-first authoring hygiene.
# - P28 animation length, P31 glTF attribute format, P18 duplicate/empty textures,
#   orphan/source files. All rules are advisory and never reject a package.
# ---------------------------------------------------------------------------------------------------

GLB_MAX_ANIMATION_SECONDS = 18.0
TEXTURE_EMPTY_SPACE_GUIDANCE = 0.5
ALPHA_BLEND_MODES = {"alpha", "premultiplied", "premultiplied_alpha", "alpha_premultiplied",
                     "additive", "screen", "translucent", "blend"}


def read_glb_json(path):
    """Returns the JSON chunk of a GLB, or None when the container is unreadable."""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return None
    if len(data) < 20:
        return None
    magic, version, total = struct.unpack_from("<III", data, 0)
    if magic != 0x46546C67 or version != 2 or total != len(data):
        return None
    chunk_len, chunk_type = struct.unpack_from("<II", data, 12)
    if chunk_type != 0x4E4F534A or chunk_len <= 0 or 20 + chunk_len > len(data):
        return None
    try:
        return json.loads(data[20:20 + chunk_len].decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None


def _attribute_format_reason(attribute, accessor):
    """Mirror of GlbCensus.attributeFormatIssue: None for every valid core glTF format."""
    ct = accessor.get("componentType", -1)
    if not isinstance(ct, int) or isinstance(ct, bool):
        ct = -1
    atype = str(accessor.get("type", ""))
    normalized = bool(accessor.get("normalized", False))
    expected = None

    def reason(text):
        return (f"uses componentType {ct} {atype} normalized={str(normalized).lower()}; "
                f"expected {text}")

    if attribute == "POSITION":
        if not (ct == 5126 and atype == "VEC3" and not normalized):
            expected = "FLOAT VEC3 and normalized=false"
    elif attribute == "NORMAL":
        if not (ct == 5126 and atype == "VEC3" and not normalized):
            expected = "FLOAT VEC3 and normalized=false"
    elif attribute == "TANGENT":
        if not (ct == 5126 and atype == "VEC4" and not normalized):
            expected = "FLOAT VEC4 and normalized=false"
    elif attribute.startswith("TEXCOORD_"):
        if not (atype == "VEC2" and ((ct == 5126 and not normalized) or
                                     (ct in (5121, 5123) and normalized))):
            expected = "VEC2 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
    elif attribute.startswith("COLOR_"):
        if not (atype in ("VEC3", "VEC4") and ((ct == 5126 and not normalized) or
                                               (ct in (5121, 5123) and normalized))):
            expected = "VEC3/VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
    elif attribute.startswith("JOINTS_"):
        if not (atype == "VEC4" and ct in (5121, 5123) and not normalized):
            expected = "VEC4 UNSIGNED_BYTE/UNSIGNED_SHORT and normalized=false"
    elif attribute.startswith("WEIGHTS_"):
        if not (atype == "VEC4" and ((ct == 5126 and not normalized) or
                                     (ct in (5121, 5123) and normalized))):
            expected = "VEC4 (FLOAT or normalized UNSIGNED_BYTE/UNSIGNED_SHORT)"
    if expected is None:
        return None
    return reason(expected)


def glb_authoring_warnings(manifest, package_dir):
    """P28 animation length and P31 attribute-format warnings for declared GLB assets."""
    warnings = []
    seen = set()
    for a in manifest.get("assets", []) or []:
        if not isinstance(a, dict):
            continue
        rel = a.get("path") or a.get("uri")
        if not rel or not str(rel).lower().endswith(".glb"):
            continue
        full = os.path.join(package_dir, rel)
        if not os.path.isfile(full):
            continue
        real = os.path.realpath(full)
        if real in seen:
            continue
        seen.add(real)
        gltf = read_glb_json(full)
        if not isinstance(gltf, dict):
            continue
        name = os.path.basename(full)
        accessors = gltf.get("accessors") or []
        for mi, mesh in enumerate(gltf.get("meshes") or []):
            if not isinstance(mesh, dict):
                continue
            for pi, primitive in enumerate(mesh.get("primitives") or []):
                if not isinstance(primitive, dict):
                    continue
                attrs = primitive.get("attributes") or {}
                if not isinstance(attrs, dict):
                    continue
                for key, idx in attrs.items():
                    if (not isinstance(idx, int) or idx < 0 or idx >= len(accessors)
                            or not isinstance(accessors[idx], dict)):
                        continue
                    reason = _attribute_format_reason(str(key), accessors[idx])
                    if reason:
                        warnings.append(
                            f"budget.vertexFormat: '{name}' primitive {mi}/{pi} "
                            f"attribute '{key}' {reason}"
                        )
        for ai, anim in enumerate(gltf.get("animations") or []):
            if not isinstance(anim, dict):
                continue
            clip = anim.get("name") or f"anim_{ai}"
            best = -1.0
            for sampler in anim.get("samplers") or []:
                if not isinstance(sampler, dict):
                    continue
                idx = sampler.get("input")
                if (not isinstance(idx, int) or idx < 0 or idx >= len(accessors)
                        or not isinstance(accessors[idx], dict)):
                    continue
                mx = accessors[idx].get("max")
                if isinstance(mx, bool):
                    continue
                if isinstance(mx, (int, float)):
                    duration = float(mx)
                elif isinstance(mx, list) and mx and isinstance(mx[0], (int, float)):
                    duration = float(mx[0])
                else:
                    continue
                if duration > best:
                    best = duration
            if best > GLB_MAX_ANIMATION_SECONDS:
                warnings.append(
                    f"budget.animationLength: '{name}' clip '{clip}' is {best:.2f}s, "
                    f"above the 18s guidance"
                )
    return warnings


def duplicate_texture_warnings(manifest, package_dir):
    """P18 uniqueness: declared image assets with identical bytes within one package."""
    image_exts = (".png", ".jpg", ".jpeg", ".astc", ".webp")
    first_by_hash = {}
    warnings = []
    seen = set()
    for a in manifest.get("assets", []) or []:
        if not isinstance(a, dict):
            continue
        rel = a.get("path") or a.get("uri")
        if not rel:
            continue
        full = os.path.join(package_dir, rel)
        if not os.path.isfile(full) or os.path.splitext(full)[1].lower() not in image_exts:
            continue
        real = os.path.realpath(full)
        if real in seen:
            continue
        seen.add(real)
        digest = sha256_file(full)
        rel_norm = str(rel).replace("\\", "/")
        if digest in first_by_hash:
            warnings.append(
                f"budget.textureDuplicate: '{rel_norm}' has identical bytes to "
                f"'{first_by_hash[digest]}'"
            )
        else:
            first_by_hash[digest] = rel_norm
    return warnings


def _collect_manifest_strings(value, out):
    if isinstance(value, dict):
        for v in value.values():
            _collect_manifest_strings(v, out)
    elif isinstance(value, list):
        for v in value:
            _collect_manifest_strings(v, out)
    elif isinstance(value, str):
        s = value.strip().replace("\\", "/")
        if not s or "\n" in s or s.startswith("#"):
            return
        while s.startswith("./"):
            s = s[2:]
        s = s.lstrip("/")
        if s:
            out.add(s)


def orphan_file_warnings(manifest, package_dir):
    """P33 hygiene: regular files no manifest string references (source/authoring artefacts)."""
    referenced = set()
    _collect_manifest_strings(manifest, referenced)
    referenced.add("manifest.json")
    known = set(referenced)
    for ref in referenced:
        if ref.lower().endswith(".astc"):
            base = ref[:ref.rfind(".")]
            for ext in ("png", "jpg", "jpeg", "webp"):
                known.add(f"{base}.{ext}")
    files = []
    for root, _dirs, names in os.walk(package_dir):
        for name in names:
            full = os.path.join(root, name)
            if not os.path.isfile(full):
                continue
            rel = os.path.relpath(full, package_dir).replace("\\", "/")
            files.append((rel, full))
    files.sort(key=lambda item: item[0])
    warnings = []
    seen = set()
    for rel, full in files:
        real = os.path.realpath(full)
        if real in seen:
            continue
        seen.add(real)
        if rel in known:
            continue
        warnings.append(
            f"budget.orphanFile: '{rel}' is not referenced by the manifest "
            f"({os.path.getsize(full)} bytes)"
        )
    return warnings


def _alpha_intentional_asset_ids(manifest):
    """Asset ids whose transparency is content (alpha blend, face texture, mask, sprite)."""
    assets_by_id = {
        a.get("id"): a for a in (manifest.get("assets", []) or [])
        if isinstance(a, dict) and a.get("id")
    }
    intentional = set()
    for asset_id, a in assets_by_id.items():
        if str(a.get("type", "")).strip().lower() == "mask":
            intentional.add(asset_id)

    def mark_refs(value):
        if isinstance(value, str):
            if value in assets_by_id:
                intentional.add(value)
        elif isinstance(value, dict):
            for v in value.values():
                mark_refs(v)
        elif isinstance(value, list):
            for v in value:
                mark_refs(v)

    materials = manifest.get("materials") if isinstance(manifest.get("materials"), dict) else {}
    alpha_material_ids = set()
    for material_id, mat in materials.items():
        if not isinstance(mat, dict):
            continue
        template = str(mat.get("template", "")).lower()
        params = mat.get("params") if isinstance(mat.get("params"), dict) else {}
        blend = str(mat.get("blend", "")).strip().lower()
        if (blend in ALPHA_BLEND_MODES or template.startswith("facetexture")
                or "mask" in params or "maskTexture" in mat):
            alpha_material_ids.add(material_id)
            mark_refs(params)
            mark_refs(mat.get("maskTexture"))
    for node in manifest.get("nodes", []) or []:
        if not isinstance(node, dict):
            continue
        if node.get("material") in alpha_material_ids:
            if node.get("asset") in assets_by_id:
                intentional.add(node["asset"])
        if (str(node.get("type", "")).lower() in ("sprite", "overlay", "facemesh")
                and node.get("asset") in assets_by_id):
            intentional.add(node["asset"])
    return intentional


def _png_alpha_stats(path):
    """Returns (empty_fraction, has_semi_transparent) for an 8-bit non-interlaced RGBA PNG."""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return None
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    pos = 8
    idat = bytearray()
    width = height = bit_depth = color_type = interlace = None
    while pos + 8 <= len(data):
        length, ctype = struct.unpack_from(">I4s", data, pos)
        pos += 8
        chunk = data[pos:pos + length]
        pos += length + 4
        if ctype == b"IHDR" and len(chunk) >= 13:
            width, height, bit_depth, color_type, _comp, _filt, interlace = struct.unpack(
                ">IIBBBBB", chunk[:13])
        elif ctype == b"IDAT":
            idat.extend(chunk)
        elif ctype == b"IEND":
            break
    if (bit_depth != 8 or color_type != 6 or interlace != 0 or not width or not height):
        return None
    try:
        raw = zlib.decompress(bytes(idat))
    except zlib.error:
        return None
    bpp = 4
    stride = width * bpp
    if len(raw) < height * (stride + 1):
        return None
    prev = bytearray(stride)
    idx = 0
    min_x, min_y, max_x, max_y = width, height, -1, -1
    has_semi = False
    for y in range(height):
        ftype = raw[idx]
        idx += 1
        row = bytearray(raw[idx:idx + stride])
        idx += stride
        if ftype == 1:
            for i in range(bpp, stride):
                row[i] = (row[i] + row[i - bpp]) & 0xFF
        elif ftype == 2:
            for i in range(stride):
                row[i] = (row[i] + prev[i]) & 0xFF
        elif ftype == 3:
            for i in range(stride):
                left = row[i - bpp] if i >= bpp else 0
                row[i] = (row[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(stride):
                a = row[i - bpp] if i >= bpp else 0
                b = prev[i]
                c = prev[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pred = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                row[i] = (row[i] + pred) & 0xFF
        elif ftype != 0:
            return None
        for x in range(width):
            alpha = row[x * bpp + 3]
            if alpha:
                if x < min_x:
                    min_x = x
                if x > max_x:
                    max_x = x
                if y < min_y:
                    min_y = y
                if y > max_y:
                    max_y = y
                if alpha < 255:
                    has_semi = True
        prev = row
    if max_x < 0:
        return (1.0, has_semi)
    bbox = (max_x - min_x + 1) * (max_y - min_y + 1)
    return (1.0 - (bbox / float(width * height)), has_semi)


def texture_empty_space_warnings(manifest, package_dir):
    """P18 empty-space WARN for declared PNG textures (>50% transparent padding).

    Intentional transparency is preserved: alpha-blended/mask/faceTexture/sprite assets, any
    image with semi-transparent pixels, and ASTC sibling fallback images are never flagged.
    """
    intentional = _alpha_intentional_asset_ids(manifest)
    fallbacks = set()
    for a in manifest.get("assets", []) or []:
        if not isinstance(a, dict):
            continue
        rel = str(a.get("path") or a.get("uri") or "").replace("\\", "/")
        if rel.lower().endswith(".astc"):
            base = rel[:rel.rfind(".")]
            for ext in ("png", "jpg", "jpeg", "webp"):
                fallbacks.add(f"{base}.{ext}")
    warnings = []
    seen = set()
    for a in manifest.get("assets", []) or []:
        if not isinstance(a, dict):
            continue
        asset_id = a.get("id")
        rel = str(a.get("path") or a.get("uri") or "").replace("\\", "/")
        if not rel.lower().endswith(".png"):
            continue
        if asset_id in intentional or rel in fallbacks:
            continue
        full = os.path.join(package_dir, rel.replace("/", os.sep))
        if not os.path.isfile(full):
            continue
        real = os.path.realpath(full)
        if real in seen:
            continue
        seen.add(real)
        stats = _png_alpha_stats(full)
        if stats is None:
            continue
        empty_fraction, has_semi = stats
        if has_semi or empty_fraction <= TEXTURE_EMPTY_SPACE_GUIDANCE:
            continue
        pct = int(round(empty_fraction * 100))
        warnings.append(
            f"budget.textureEmpty: '{os.path.basename(full)}' is {pct}% empty transparent space, "
            f"above the 50% guidance"
        )
    return warnings


def sha256_file(filepath):
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(8192):
            h.update(chunk)
    return h.hexdigest()

def validate_astc_payload(path):
    """P4.5 mirror of AstcSupport.validatePayload. Returns (ok, error)."""
    with open(path, "rb") as f:
        data = f.read()
    if len(data) < 16:
        return False, "ASTC payload shorter than the 16-byte header"
    if data[0:4] != b"\x13\xab\xa1\x5c":
        return False, f"Invalid ASTC magic {data[0:4].hex()}"
    bx, by, bz = data[4], data[5], data[6]
    if bz != 1:
        return False, f"3D ASTC (blockZ={bz}) is not supported"
    supported = {(4, 4), (5, 4), (5, 5), (6, 5), (6, 6), (8, 5), (8, 6), (8, 8),
                 (10, 5), (10, 6), (10, 8), (10, 10), (12, 10), (12, 12)}
    if (bx, by) not in supported:
        return False, f"Unsupported ASTC block footprint {bx}x{by}"
    w = data[7] | (data[8] << 8) | (data[9] << 16)
    h = data[10] | (data[11] << 8) | (data[12] << 16)
    depth = data[13] | (data[14] << 8) | (data[15] << 16)
    if w <= 0 or h <= 0:
        return False, f"ASTC dimensions must be positive (got {w}x{h})"
    if depth != 1:
        return False, f"3D ASTC (depth={depth}) is not supported"
    if w > 2048 or h > 2048:
        return False, f"ASTC dimensions {w}x{h} exceed the engine cap 2048"
    expected = 16 + ((w + bx - 1) // bx) * ((h + by - 1) // by) * 16
    if len(data) < expected:
        return False, f"ASTC payload has {len(data) - 16} bytes, expected {expected - 16}"
    if len(data) > expected:
        return False, f"ASTC payload has {len(data) - 16} bytes, expected {expected - 16} (no mip chain is stored in the container)"
    return True, ""


def read_image_dimensions(path):
    """P4.5 mirror of ImageDimensions.read for PNG, JPEG, raw ASTC and WebP."""
    with open(path, "rb") as f:
        b = f.read(64)
    if b[:8] == b"\x89PNG\r\n\x1a\n" and len(b) >= 24:
        w, h = struct.unpack(">II", b[16:24])
        return (w, h) if w > 0 and h > 0 else None
    if b[:3] == b"\xff\xd8\xff":
        i = 2
        while i + 9 < len(b):
            if b[i] != 0xFF:
                i += 1
                continue
            marker = b[i + 1]
            if marker in (0xD8, 0xD9, 0x01) or 0xD0 <= marker <= 0xD7:
                i += 2
                continue
            if marker == 0xDA:
                break
            length = (b[i + 2] << 8) | b[i + 3]
            if length < 2:
                return None
            if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
                h = (b[i + 5] << 8) | b[i + 6]
                w = (b[i + 7] << 8) | b[i + 8]
                return (w, h) if w > 0 and h > 0 else None
            i += 2 + length
        return None
    if len(b) >= 16 and b[:4] == b"\x13\xab\xa1\x5c":
        if b[6] != 1:
            return None
        w = b[7] | (b[8] << 8) | (b[9] << 16)
        h = b[10] | (b[11] << 8) | (b[12] << 16)
        depth = b[13] | (b[14] << 8) | (b[15] << 16)
        return (w, h) if w > 0 and h > 0 and depth == 1 else None
    if len(b) >= 30 and b[:4] == b"RIFF" and b[8:12] == b"WEBP":
        kind = b[12:16]
        if kind == b"VP8 ":
            if b[23:26] != b"\x9d\x01\x2a":
                return None
            w = ((b[26] | (b[27] << 8)) & 0x3FFF)
            h = ((b[28] | (b[29] << 8)) & 0x3FFF)
            return (w, h) if w > 0 and h > 0 else None
        if kind == b"VP8L" and b[20] == 0x2F:
            bits = b[21] | (b[22] << 8) | (b[23] << 16) | (b[24] << 24)
            return ((bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1)
        if kind == b"VP8X":
            w = (b[24] | (b[25] << 8) | (b[26] << 16)) + 1
            h = (b[27] | (b[28] << 8) | (b[29] << 16)) + 1
            return (w, h)
    return None


def validate_asset_signature(filepath):
    ext = os.path.splitext(filepath)[1].lower()
    with open(filepath, "rb") as f:
        header = f.read(12)
    
    if ext == ".png":
        if header[:8] != b"\x89PNG\r\n\x1a\n":
            return False, f"Invalid PNG magic signature: {filepath}"
    elif ext in [".jpg", ".jpeg"]:
        if header[:3] != b"\xff\xd8\xff":
            return False, f"Invalid JPEG magic signature: {filepath}"
    elif ext == ".glb":
        if len(header) < 12:
            return False, f"GLB file too small for header: {filepath}"
        magic, version, length = struct.unpack("<III", header[:12])
        if magic != 0x46546C67: # 'glTF'
            return False, f"Invalid GLB magic (expected 0x46546C67): {filepath}"
        if version != 2:
            return False, f"Unsupported GLB version {version}: {filepath}"
    elif ext == ".astc":
        ok, err = validate_astc_payload(filepath)
        if not ok:
            return False, f"ASTC '{os.path.basename(filepath)}': {err}"
    return True, ""

def capture_screen_error(manifest):
    """Mirror the static capture-canvas contract; old manifests are untouched."""
    import math
    nodes = manifest.get("nodes") or []
    if not any(isinstance(n, dict) and "captureScreenRect" in n for n in nodes):
        return None
    req = manifest.get("requires") or {}
    if "sprite.captureScreen@1" not in (req.get("features") or []):
        return "captureScreenRect requires sprite.captureScreen@1"
    if req.get("faces", 1) != 1 or (manifest.get("compatibility") or {}).get("maxFaces", 1) != 1:
        return "captureScreenRect requires one face"
    if manifest.get("passes") or "renderGraph" in manifest or manifest.get("behaviors"):
        return "captureScreenRect requires a static canonical graph"
    aspect = None
    orders = set()
    for i, n in enumerate(nodes):
        r = n.get("captureScreenRect")
        if not isinstance(r, dict):
            return "Capture canvas cannot mix anchored nodes"
        vals = [r.get(k) for k in ("x", "y", "width", "height", "aspect")]
        if not all(type(v) in (int, float) and math.isfinite(v) for v in vals):
            return "Invalid captureScreenRect"
        x, y, w, h, a = vals
        if not (x >= 0 and y >= 0 and w > 0 and h > 0 and x+w <= 1.000001 and y+h <= 1.000001 and 0.1 <= a <= 10):
            return "Invalid captureScreenRect"
        if aspect is not None and aspect != a:
            return "Capture sprites require one canvas aspect"
        aspect = a
        order = n.get("renderOrder", i)
        if order in orders:
            return "Capture sprites need unique renderOrder"
        orders.add(order)
        if n.get("type") != "sprite" or n.get("anchor") or n.get("parent"):
            return "captureScreenRect requires root sprite nodes"
        for key in ("transform", "size", "stretch", "stretchMode", "flip", "flipH",
                    "flipV", "flipHorizontal", "flipVertical", "flipbook", "particles",
                    "attachment", "alignToCamera", "pivotPreset"):
            if key in n:
                return "captureScreenRect cannot combine with " + key
        m = (manifest.get("materials") or {}).get(n.get("material"))
        if not isinstance(m, dict) or m.get("template") != "unlit@1" or m.get("blend") != "alpha" or m.get("depthTest", True) or m.get("depthWrite", True):
            return "captureScreenRect requires unlit alpha material with depth disabled"
    return None


def screen_space_composition_error(manifest):
    """SS-P3 parity mirror of Kotlin `ScreenSpaceManifestContract.validationError`."""
    import math

    CAP_SCREEN_SPACE = "compose.screenSpace@1"
    CAP_FACE_INDEPENDENT = "lifecycle.faceIndependent@1"
    ALLOWED_NO_FACE = {"skipAllAndRetake", "renderFaceIndependent"}
    ALLOWED_SPACES = {"face", "screen"}
    ALLOWED_COMP_KEYS = {"target", "stage", "lifecycleScope", "mirrorPolicy"}
    ALLOWED_LAYOUT_KEYS = {
        "mode", "rect", "canvasAspect", "anchor", "size", "offset",
        "safeArea", "safeMargins", "flipH", "flipV",
    }
    ALLOWED_RECT_KEYS = {"x", "y", "width", "height"}
    ALLOWED_SIZE_KEYS = {"width", "height", "units", "preserveAspect"}
    ALLOWED_MARGIN_KEYS = {"left", "top", "right", "bottom"}
    FORBIDDEN_NODE_KEYS = (
        "captureScreenRect", "anchor", "parent", "attachment", "alignToCamera", "pivotPreset",
    )
    ALLOWED_ANCHORS = {
        "top_left", "top_center", "top_right",
        "center_left", "center", "center_right",
        "bottom_left", "bottom_center", "bottom_right",
    }
    ALLOWED_UNITS = {
        "viewportMin", "viewportMax", "viewportWidth", "viewportHeight",
        "safeMin", "safeWidth", "safeHeight",
    }

    def is_finite_num(v):
        return type(v) in (int, float) and math.isfinite(v)

    schema = (manifest.get("schema") or manifest.get("engineContract") or "").strip()
    req = manifest.get("requires") or {}
    declared_features = {
        f.strip() for f in (req.get("features") or []) if isinstance(f, str) and f.strip()
    }

    photo = manifest.get("photo")
    if isinstance(photo, dict) and "noFacePolicy" in photo and photo["noFacePolicy"] is not None:
        policy = photo["noFacePolicy"]
        if not isinstance(policy, str):
            return "photo.noFacePolicy must be a string"
        if policy not in ALLOWED_NO_FACE:
            return f"photo.noFacePolicy has unsupported value '{policy}'"
        if policy == "renderFaceIndependent" and CAP_FACE_INDEPENDENT not in declared_features:
            return f"photo.noFacePolicy '{policy}' requires feature '{CAP_FACE_INDEPENDENT}'"

    nodes = manifest.get("nodes") or []
    screen_nodes = []
    for i, n in enumerate(nodes):
        if not isinstance(n, dict):
            continue
        nid = n.get("id", f"node_{i}")
        has_space = "space" in n and n["space"] is not None
        has_comp = "composition" in n and n["composition"] is not None
        has_layout = "screenLayout" in n and n["screenLayout"] is not None
        if not (has_space or has_comp or has_layout):
            continue
        if has_space:
            if not isinstance(n["space"], str):
                return f"Node '{nid}' field 'space' must be a string"
            space_val = n["space"].strip()
            if space_val not in ALLOWED_SPACES:
                return f"Node '{nid}' has unsupported space '{space_val}' (allowed: face, screen)"
        else:
            space_val = ""
        if space_val != "screen":
            if has_comp or has_layout:
                return f"Node '{nid}' declares composition/screenLayout without space='screen'"
            continue
        screen_nodes.append((i, nid, n))

    if not screen_nodes:
        return None

    if schema != "xfilter/4":
        return f"space='screen' nodes require schema 'xfilter/4' and capability '{CAP_SCREEN_SPACE}'"

    exec_has_cap = False
    for v in (manifest.get("variants") or []):
        if not isinstance(v, dict):
            continue
        exec_map = v.get("execution") or {}
        if isinstance(exec_map, dict):
            for raw in exec_map.values():
                if not isinstance(raw, str):
                    continue
                for part in raw.split("+"):
                    tok = part.strip().split(":asset=", 1)[0].strip()
                    if tok == CAP_SCREEN_SPACE:
                        exec_has_cap = True
    if CAP_SCREEN_SPACE not in declared_features and not exec_has_cap:
        return f"space='screen' nodes require '{CAP_SCREEN_SPACE}' in requires.features or variants[].execution"

    materials = manifest.get("materials") or {}
    cameras = (manifest.get("renderGraph") or {}).get("cameras") or []

    for _, nid, n in screen_nodes:
        if n.get("type") != "sprite":
            return f"Node '{nid}' with space='screen' must have type 'sprite'"
        for fk in FORBIDDEN_NODE_KEYS:
            if fk in n and n[fk] is not None:
                if not isinstance(n[fk], str) or n[fk].strip():
                    return f"Node '{nid}' with space='screen' cannot combine with '{fk}'"

        comp = n.get("composition")
        if not isinstance(comp, dict):
            return f"Node '{nid}': missing required 'composition' object"
        for k in comp:
            if k not in ALLOWED_COMP_KEYS:
                return f"Node '{nid}': unknown composition field '{k}'"
        target = comp.get("target")
        if target not in ("capture", "displayOnly"):
            return f"Node '{nid}': unsupported composition.target '{target}'"
        stage = comp.get("stage")
        if target == "capture":
            if stage not in ("prePost", "postPost"):
                return f"Node '{nid}': composition.stage for target='capture' must be 'prePost' or 'postPost'"
        else:
            if stage not in (None, "", "displayAfterPresent"):
                return f"Node '{nid}': composition.stage for target='displayOnly' must be 'displayAfterPresent'"
        scope = comp.get("lifecycleScope", "always")
        if scope is not None and scope not in ("always", "face"):
            return f"Node '{nid}': unsupported composition.lifecycleScope '{scope}'"
        mirror = comp.get("mirrorPolicy", "never")
        if mirror is not None and mirror not in ("never", "matchCamera", "always"):
            return f"Node '{nid}': unsupported composition.mirrorPolicy '{mirror}'"

        layout = n.get("screenLayout")
        if not isinstance(layout, dict):
            return f"Node '{nid}': missing required 'screenLayout' object"
        for k in layout:
            if k not in ALLOWED_LAYOUT_KEYS:
                return f"Node '{nid}': unknown screenLayout field '{k}'"
        mode = layout.get("mode")
        if mode not in ("cover", "contain", "stretch", "anchor"):
            return f"Node '{nid}': unsupported screenLayout.mode '{mode}'"
        if "rect" in layout and layout["rect"] is not None:
            if mode == "anchor":
                return f"Node '{nid}': screenLayout.rect is not allowed when mode='anchor'"
            rect = layout["rect"]
            if not isinstance(rect, dict):
                return f"Node '{nid}': screenLayout.rect must be an object"
            for k in rect:
                if k not in ALLOWED_RECT_KEYS:
                    return f"Node '{nid}': unknown screenLayout.rect field '{k}'"
            for k in ("x", "y", "width", "height"):
                if not is_finite_num(rect.get(k)):
                    return f"Node '{nid}': screenLayout.rect.{k} must be numeric"
            if rect["width"] <= 0 or rect["height"] <= 0:
                return f"Node '{nid}': screenLayout.rect width/height must be > 0"
        elif mode == "stretch":
            return f"Node '{nid}': screenLayout.mode='stretch' requires 'rect'"

        if "canvasAspect" in layout and layout["canvasAspect"] is not None:
            if mode not in ("cover", "contain"):
                return f"Node '{nid}': screenLayout.canvasAspect is only valid for mode='cover' or 'contain'"
            ca = layout["canvasAspect"]
            if not is_finite_num(ca) or not (0.05 <= ca <= 20.0):
                return f"Node '{nid}': screenLayout.canvasAspect must be in [0.05, 20.0]"

        if mode == "anchor":
            if layout.get("anchor") not in ALLOWED_ANCHORS:
                return f"Node '{nid}': unsupported screenLayout.anchor '{layout.get('anchor')}'"
            size = layout.get("size")
            if not isinstance(size, dict):
                return f"Node '{nid}': screenLayout.mode='anchor' requires 'size' object"
            for k in size:
                if k not in ALLOWED_SIZE_KEYS:
                    return f"Node '{nid}': unknown screenLayout.size field '{k}'"
            if not is_finite_num(size.get("width")) or not is_finite_num(size.get("height")):
                return f"Node '{nid}': screenLayout.size width/height must be numeric"
            if size["width"] <= 0 or size["height"] <= 0:
                return f"Node '{nid}': screenLayout.size width/height must be > 0"
            if "units" in size and size["units"] is not None and size["units"] not in ALLOWED_UNITS:
                return f"Node '{nid}': unsupported screenLayout.size.units '{size['units']}'"
            if "preserveAspect" in size and size["preserveAspect"] is not None and not isinstance(size["preserveAspect"], bool):
                return f"Node '{nid}': screenLayout.size.preserveAspect must be a boolean"
            if "offset" in layout and layout["offset"] is not None:
                off = layout["offset"]
                if not isinstance(off, list) or len(off) != 2 or not all(is_finite_num(v) for v in off):
                    return f"Node '{nid}': screenLayout.offset must be a 2-element finite number array"
        else:
            if any(k in layout for k in ("anchor", "size", "offset")):
                return f"Node '{nid}': screenLayout anchor/size/offset are only valid when mode='anchor'"

        if "safeArea" in layout and layout["safeArea"] is not None:
            sa = layout["safeArea"]
            if not (isinstance(sa, bool) or (isinstance(sa, str) and sa.strip() in ("none", "inset"))):
                return f"Node '{nid}': unsupported screenLayout.safeArea '{sa}'"
        if "safeMargins" in layout and layout["safeMargins"] is not None:
            sm = layout["safeMargins"]
            if not isinstance(sm, dict):
                return f"Node '{nid}': screenLayout.safeMargins must be an object"
            for k in sm:
                if k not in ALLOWED_MARGIN_KEYS:
                    return f"Node '{nid}': unknown screenLayout.safeMargins field '{k}'"
            vals = {}
            for k in ALLOWED_MARGIN_KEYS:
                v = sm.get(k, 0.0)
                if not is_finite_num(v) or v < 0:
                    return f"Node '{nid}': screenLayout.safeMargins.{k} must be non-negative finite"
                vals[k] = float(v)
            if vals["left"] + vals["right"] >= 0.99 or vals["top"] + vals["bottom"] >= 0.99:
                return f"Node '{nid}': screenLayout.safeMargins opposing edges must sum to < 0.99"
        for fk in ("flipH", "flipV"):
            if fk in layout and layout[fk] is not None and not isinstance(layout[fk], bool):
                return f"Node '{nid}': screenLayout.{fk} must be a boolean"

        mat_id = (n.get("material") or "").strip() if isinstance(n.get("material"), str) else ""
        if not mat_id or not isinstance(materials.get(mat_id), dict):
            return f"Node '{nid}' with space='screen' references unknown material '{mat_id}'"
        mat_obj = materials[mat_id]
        if mat_obj.get("template") != "unlit@1":
            return f"Node '{nid}' with space='screen' requires material template 'unlit@1'"
        if target == "displayOnly" and "transfer" in mat_obj:
            return f"Node '{nid}' with composition.target='displayOnly' cannot use material facial transfer"

        if target == "displayOnly" and cameras:
            node_layer = (n.get("layer") or "default").strip() if isinstance(n.get("layer"), str) else "default"
            on_scene = False
            on_non_scene = False
            for cam in cameras:
                if not isinstance(cam, dict):
                    continue
                cam_target = (cam.get("target") or "$scene").strip()
                cam_layers = cam.get("layers")
                selects = (node_layer == "default") if not cam_layers else (node_layer in cam_layers)
                if selects:
                    if cam_target == "$scene":
                        on_scene = True
                    else:
                        on_non_scene = True
            if on_non_scene and not on_scene:
                return f"Node '{nid}' with composition.target='displayOnly' cannot be selected solely by a non-scene camera"

    return None


def validate_package(package_dir, approved_evidence=None):
    if not os.path.isdir(package_dir):
        print(f"Error: {package_dir} is not a valid directory")
        return 1

    manifest_path = os.path.join(package_dir, "manifest.json")
    if not os.path.isfile(manifest_path):
        print(f"Error: Missing manifest.json in {package_dir}")
        return 1

    try:
        with open(manifest_path, "r", encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception as e:
        print(f"Error: Failed to parse manifest.json: {e}")
        return 1

    # Schema validation
    if jsonschema:
        try:
            jsonschema.validate(instance=manifest, schema=XFILTER3_SCHEMA)
        except jsonschema.ValidationError as e:
            print(f"Schema Validation Error: {e.message}")
            return 1
    else:
        # Fallback check
        if "id" not in manifest or "name" not in manifest:
            print("Error: manifest.json missing required 'id' or 'name'")
            return 1

    # XACA X3: opt-in xfilter/4 visual contract/variants (strict, engine-approval gated).
    schema = manifest.get("schema") or manifest.get("engineContract") or ""
    if schema == "xfilter/4":
        top_error = validate_xfilter4_top_level(manifest)
        if top_error:
            print(f"Error: {top_error}")
            return 1
        contract_result = validate_xfilter4_contract(manifest, approved_evidence)
        if not contract_result.is_valid:
            print(f"Error: {contract_result.error_reason}")
            return 1
        for warn in contract_result.warnings:
            print(f"Warning: {warn}")

    capture_error = capture_screen_error(manifest)
    if capture_error:
        print("Error: " + capture_error)
        return 1

    screen_error = screen_space_composition_error(manifest)
    if screen_error:
        print("Error: " + screen_error)
        return 1

    # Validate assets
    assets = manifest.get("assets", [])
    total_bytes = 0
    for a in assets:
        # `uri` is the glTF-style spelling the three xfilter/3 packages use; the engine's installer
        # accepts either (`optString("path", optString("uri"))`), so this tool must too or it rejects
        # packages the runtime loads.
        asset_path = a.get("path") or a.get("uri")
        if not asset_path:
            print("Error: Asset entry missing 'path' (or 'uri')")
            return 1

        full_path = os.path.join(package_dir, asset_path)
        if not os.path.isfile(full_path):
            print(f"Error: Declared asset file does not exist: {full_path}")
            return 1

        actual_size = os.path.getsize(full_path)
        total_bytes += actual_size

        declared_bytes = a.get("bytes")
        if declared_bytes is not None and declared_bytes > 0 and actual_size != declared_bytes:
            print(f"Error: Asset byte count mismatch for {asset_path}: expected {declared_bytes}, got {actual_size}")
            return 1

        declared_sha = a.get("sha256")
        if declared_sha:
            actual_sha = sha256_file(full_path)
            if actual_sha.lower() != declared_sha.lower():
                print(f"Error: SHA-256 hash mismatch for {asset_path}: expected {declared_sha}, got {actual_sha}")
                return 1

        ok, sig_err = validate_asset_signature(full_path)
        if not ok:
            print(f"Error: {sig_err}")
            return 1

    # Validate post nodes (README Section 5.9). Mirrors `PostRenderer.SUPPORTED_EFFECTS` — the
    # previous three-entry list rejected `bilateral` and `warp`, both of which the renderer
    # implements and three shipped packages use, so the corpus gate failed on packages that load.
    allowlisted_post_effects = {
        "colorGrade", "blur", "skinSoften", "bilateral", "softFocus", "warp",
        "colorMatrix", "vignette", "lut", "grain", "sharpen", "depthFade"
    }
    forbidden_post_keys = {"shader", "vertexShader", "fragmentShader", "glsl", "script", "code", "source"}
    for n in manifest.get("nodes", []):
        if n.get("type") == "post":
            for fk in forbidden_post_keys:
                if fk in n or fk in (n.get("params") or {}):
                    print(f"Error: Post node '{n.get('id')}' contains forbidden custom shader/script key '{fk}'")
                    return 1
            effect = n.get("effect")
            if effect not in allowlisted_post_effects:
                print(f"Error: Post node '{n.get('id')}' uses unsupported effect '{effect}'")
                return 1

    # Category 9 Phase 2: budgets — declaration wellformedness and the directory-total byte rule.
    budget_errors, budget_warnings = validate_budgets(manifest, package_dir)
    if budget_errors:
        for err in budget_errors:
            print(f"Error: {err}")
        return 1
    for warn in budget_warnings:
        print(f"Warning: {warn}")
    # P4.3: WARN-first pass-usage diagnostics, mirrored from engine `PassUsageAnalysis`.
    for warn in analyze_pass_usage(manifest):
        print(f"Warning: {warn}")

    print(f"Package '{manifest.get('id')}' ({manifest.get('name')}) validated successfully.")
    print(f"Validated {len(assets)} assets, total uncompressed size: {total_bytes} bytes.")
    print(f"Package directory size: {directory_bytes(package_dir)} bytes.")
    return 0

if __name__ == "__main__":
    _args = sys.argv[1:]
    _evidence = None
    if "--evidence" in _args:
        _idx = _args.index("--evidence")
        if _idx + 1 >= len(_args):
            print("Usage: python validate_package.py <package_dir> [--evidence <approved_evidence.json>]")
            sys.exit(1)
        with open(_args[_idx + 1], "r", encoding="utf-8") as _f:
            _loaded = json.load(_f)
        _evidence = _loaded.get("approved", []) if isinstance(_loaded, dict) else _loaded
        del _args[_idx:_idx + 2]
    if len(_args) < 1:
        print("Usage: python validate_package.py <package_dir> [--evidence <approved_evidence.json>]")
        sys.exit(1)

    sys.exit(validate_package(_args[0], approved_evidence=_evidence))
