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
import struct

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
            if schema == "xfilter/3":
                errors.append(
                    f"budget.unknownKey: unknown budgets key '{key}' in xfilter/3 manifest (fails closed)"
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

def validate_package(package_dir):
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
    if len(sys.argv) < 2:
        print("Usage: python validate_package.py <package_dir>")
        sys.exit(1)

    sys.exit(validate_package(sys.argv[1]))
