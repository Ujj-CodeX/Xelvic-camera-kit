#!/usr/bin/env python3
"""Host-only tests for the P4.5 ASTC/WebP dimension and payload mirror in tools/validate_package.py."""

from __future__ import annotations

import importlib.util
import struct
import tempfile
import unittest
from pathlib import Path

_MODULE_PATH = Path(__file__).resolve().parent / "validate_package.py"
_spec = importlib.util.spec_from_file_location("validate_package", _MODULE_PATH)
vp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vp)


def astc_header(block_x, block_y, width, height):
    h = bytearray(16)
    h[0:4] = bytes([0x13, 0xAB, 0xA1, 0x5C])
    h[4], h[5], h[6] = block_x, block_y, 1
    for off, val in ((7, width), (10, height), (13, 1)):
        h[off] = val & 0xFF
        h[off + 1] = (val >> 8) & 0xFF
        h[off + 2] = (val >> 16) & 0xFF
    return bytes(h)


class AstcWebpMirrorTest(unittest.TestCase):

    def _tmp(self, data: bytes, suffix: str) -> Path:
        tmp = Path(tempfile.mkdtemp(prefix="xelvic-p45-"))
        p = tmp / f"asset{suffix}"
        p.write_bytes(data)
        return p

    def test_valid_astc_payload_and_dimensions(self):
        blocks = (32 + 3) // 4 * ((32 + 3) // 4)
        data = astc_header(4, 4, 32, 32) + b"\x00" * (16 * blocks)
        p = self._tmp(data, ".astc")
        self.assertEqual((True, ""), vp.validate_astc_payload(str(p)))
        self.assertEqual((32, 32), vp.read_image_dimensions(str(p)))

    def test_corrupt_astc_variants_are_named(self):
        blocks = 64
        valid = astc_header(4, 4, 32, 32) + b"\x00" * (16 * blocks)
        ok, err = vp.validate_astc_payload(str(self._tmp(valid[:-16], ".astc")))
        self.assertFalse(ok)
        self.assertIn("expected", err)
        ok, err = vp.validate_astc_payload(str(self._tmp(valid + b"\x00" * 16, ".astc")))
        self.assertFalse(ok)
        self.assertIn("mip chain", err)
        bad_magic = bytearray(valid)
        bad_magic[0] = 0
        ok, err = vp.validate_astc_payload(str(self._tmp(bytes(bad_magic), ".astc")))
        self.assertFalse(ok)
        self.assertIn("magic", err)

    def test_webp_vp8x_dimensions(self):
        b = bytearray(30)
        b[0:4] = b"RIFF"
        b[8:12] = b"WEBP"
        b[12:16] = b"VP8X"
        b[24], b[25], b[26] = 255, 0, 0
        b[27], b[28], b[29] = 127, 0, 0
        p = self._tmp(bytes(b), ".webp")
        self.assertEqual((256, 128), vp.read_image_dimensions(str(p)))

    def test_shipped_reference_package_has_astc_and_fallback(self):
        root = Path(__file__).resolve().parent.parent
        pkg = root / "app" / "src" / "main" / "assets" / "filters" / "ref_astc_texture"
        self.assertTrue((pkg / "assets" / "badge.astc").is_file())
        self.assertTrue((pkg / "assets" / "badge.png").is_file())
        ok, err = vp.validate_astc_payload(str(pkg / "assets" / "badge.astc"))
        self.assertTrue(ok, err)


if __name__ == "__main__":
    unittest.main(verbosity=2)
