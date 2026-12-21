#!/usr/bin/env python3
"""Host-only tests for Category 9 Phase 6 (P6.0) authoring-hygiene rules."""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent


def _load(name):
    spec = importlib.util.spec_from_file_location(name, _TOOLS / f"{name}.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


vp = _load("validate_package")
hygiene = _load("package_hygiene")


def glb_bytes(gltf: dict) -> bytes:
    raw = json.dumps(gltf, separators=(",", ":")).encode("utf-8")
    pad = (4 - len(raw) % 4) % 4
    raw += b" " * pad
    total = 12 + 8 + len(raw)
    return struct.pack("<III", 0x46546C67, 2, total) + struct.pack(
        "<II", len(raw), 0x4E4F534A) + raw


def png_bytes(width: int, height: int, pixels: list[tuple[int, int, int, int]]) -> bytes:
    """8-bit RGBA non-interlaced PNG; pixels are in row-major order."""
    assert len(pixels) == width * height
    raw = bytearray()
    for y in range(height):
        raw.append(0)  # filter: none
        for x in range(width):
            raw.extend(pixels[y * width + x])

    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(
            ">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(bytes(raw))) + chunk(b"IEND", b""))


def transparent_png(width=16, height=16, content=2, semi=False) -> bytes:
    pixels = []
    for y in range(height):
        for x in range(width):
            inside = (width - content) // 2 <= x < (width + content) // 2 and \
                     (height - content) // 2 <= y < (height + content) // 2
            if inside:
                pixels.append((200, 100, 50, 128 if semi else 255))
            else:
                pixels.append((0, 0, 0, 0))
    return png_bytes(width, height, pixels)


def solid_png(width=8, height=8, rgba=(200, 100, 50, 255)) -> bytes:
    return png_bytes(width, height, [rgba] * (width * height))


def astc_bytes(width=16, height=16) -> bytes:
    header = bytearray(16)
    header[0:4] = bytes([0x13, 0xAB, 0xA1, 0x5C])
    header[4], header[5], header[6] = 4, 4, 1
    for off, val in ((7, width), (10, height), (13, 1)):
        header[off] = val & 0xFF
        header[off + 1] = (val >> 8) & 0xFF
        header[off + 2] = (val >> 16) & 0xFF
    blocks = ((width + 3) // 4) * ((height + 3) // 4)
    return bytes(header) + b"\x00" * (16 * blocks)


def base_manifest(assets, materials=None, nodes=None):
    manifest = {
        "schema": "xfilter/3",
        "id": "p6_hygiene",
        "name": "P6 hygiene",
        "assets": assets,
    }
    if materials is not None:
        manifest["materials"] = materials
    if nodes is not None:
        manifest["nodes"] = nodes
    return manifest


class AuthoringHygieneTest(unittest.TestCase):

    def _tmp(self) -> Path:
        return Path(tempfile.mkdtemp(prefix="xelvic-p6-"))

    def _gltf(self, accessors, attributes, animation_max=None):
        gltf = {
            "asset": {"version": "2.0"},
            "accessors": accessors,
            "meshes": [{"primitives": [{"attributes": attributes, "mode": 4}]}],
        }
        if animation_max is not None:
            gltf["animations"] = [{
                "name": "clip",
                "samplers": [{"input": 0, "output": 0}],
                "channels": [],
            }]
        return gltf

    def test_valid_gltf_formats_and_short_clip_are_silent(self):
        accessors = [
            {"componentType": 5126, "type": "VEC3", "count": 3, "max": [18.0]},
            {"componentType": 5126, "type": "VEC3", "count": 3},
            {"componentType": 5126, "type": "VEC4", "count": 3},
            {"componentType": 5126, "type": "VEC2", "count": 3},
            {"componentType": 5121, "type": "VEC4", "count": 3, "normalized": True},
            {"componentType": 5123, "type": "VEC2", "count": 3, "normalized": True},
            {"componentType": 5121, "type": "VEC4", "count": 3},
        ]
        attrs = {
            "POSITION": 0, "NORMAL": 1, "TANGENT": 2, "TEXCOORD_0": 3,
            "COLOR_0": 4, "TEXCOORD_1": 5, "JOINTS_0": 6,
        }
        d = self._tmp()
        (d / "m.glb").write_bytes(glb_bytes(self._gltf(accessors, attrs, animation_max=18.0)))
        manifest = base_manifest([{"id": "m", "type": "model", "path": "m.glb"}])
        warns = vp.glb_authoring_warnings(manifest, str(d))
        self.assertEqual([], warns)

    def test_long_animation_and_invalid_attribute_format_warn(self):
        accessors = [
            {"componentType": 5125, "type": "VEC2", "count": 3, "max": [20.5]},
            {"componentType": 5126, "type": "VEC3", "count": 3},
        ]
        attrs = {"POSITION": 1, "TEXCOORD_0": 0}  # TEXCOORD must be VEC2 FLOAT/normalized int
        d = self._tmp()
        (d / "m.glb").write_bytes(glb_bytes(self._gltf(accessors, attrs, animation_max=20.5)))
        manifest = base_manifest([{"id": "m", "type": "model", "path": "m.glb"}])
        warns = vp.glb_authoring_warnings(manifest, str(d))
        anim = [w for w in warns if w.startswith("budget.animationLength:")]
        self.assertEqual(1, len(anim))
        self.assertIn("20.50s", anim[0])
        self.assertIn("18s guidance", anim[0])
        bad = [w for w in warns if w.startswith("budget.vertexFormat:")]
        self.assertEqual(1, len(bad))
        self.assertIn("TEXCOORD_0", bad[0])

    def test_orphan_file_warns_but_astc_fallback_and_references_do_not(self):
        d = self._tmp()
        (d / "assets").mkdir()
        (d / "assets" / "tex.astc").write_bytes(astc_bytes())
        (d / "assets" / "tex.png").write_bytes(solid_png())
        (d / "preview.jpg").write_bytes(b"\xff\xd8\xff\xe0")
        (d / "README.md").write_text("authoring notes")
        manifest = base_manifest(
            [{"id": "tex", "type": "image", "path": "assets/tex.astc"}])
        manifest["preview"] = {"path": "preview.jpg", "role": "thumbnail"}
        warns = vp.orphan_file_warnings(manifest, str(d))
        self.assertEqual(1, len(warns))
        self.assertIn("README.md", warns[0])
        self.assertNotIn("tex.png", warns[0])
        self.assertNotIn("preview.jpg", warns[0])

    def test_duplicate_texture_warns(self):
        d = self._tmp()
        data = solid_png()
        (d / "a.png").write_bytes(data)
        (d / "b.png").write_bytes(data)
        manifest = base_manifest([
            {"id": "a", "type": "image", "path": "a.png"},
            {"id": "b", "type": "image", "path": "b.png"},
        ])
        warns = vp.duplicate_texture_warnings(manifest, str(d))
        self.assertEqual(1, len(warns))
        self.assertIn("budget.textureDuplicate", warns[0])
        self.assertIn("b.png", warns[0])

    def test_empty_space_warns_only_without_intentional_transparency(self):
        d = self._tmp()
        (d / "padded.png").write_bytes(transparent_png())
        (d / "soft.png").write_bytes(transparent_png(semi=True))

        def manifest_for(mat_blend, path="padded.png", assets=None, extra=None):
            mats = {
                "mat": {"template": "unlit@1", "blend": mat_blend, "params": {"map": "tex"}},
            }
            if extra:
                mats.update(extra)
            nodes = [{"id": "n", "type": "model", "material": "mat", "asset": "tex"}]
            return base_manifest(
                assets or [{"id": "tex", "type": "image", "path": path}], mats, nodes)

        opaque = manifest_for("opaque")
        warns = vp.texture_empty_space_warnings(opaque, str(d))
        self.assertEqual(1, len(warns))
        self.assertIn("budget.textureEmpty", warns[0])
        self.assertIn("padded.png", warns[0])

        alpha = manifest_for("alpha")
        self.assertEqual([], vp.texture_empty_space_warnings(alpha, str(d)))

        soft = manifest_for("opaque", path="soft.png",
                            assets=[{"id": "tex", "type": "image", "path": "soft.png"}])
        self.assertEqual([], vp.texture_empty_space_warnings(soft, str(d)))

        # ASTC sibling fallback is never flagged for transparent padding either.
        (d / "tex.astc").write_bytes(astc_bytes())
        (d / "tex.png").write_bytes(transparent_png())
        fallback = manifest_for(
            "opaque", path="tex.astc",
            assets=[{"id": "tex", "type": "image", "path": "tex.astc"}])
        self.assertEqual([], vp.texture_empty_space_warnings(fallback, str(d)))

    def test_all_package_hygiene_passes_shipped_corpus(self):
        root = _TOOLS.parent / "app" / "src" / "main" / "assets" / "filters"
        with contextlib.redirect_stdout(io.StringIO()):
            failed, total, warnings = hygiene.run_all(str(root))
        self.assertGreaterEqual(total, 20)
        self.assertEqual(0, failed)
        self.assertTrue(any("budget.orphanFile" in w for w in warnings))
        self.assertFalse(any("budget.textureEmpty" in w for w in warnings))
        self.assertFalse(any("badge.png" in w for w in warnings))
        self.assertFalse(any("budget.animationLength" in w for w in warnings))
        self.assertFalse(any("budget.vertexFormat" in w for w in warnings))


if __name__ == "__main__":
    unittest.main(verbosity=2)
