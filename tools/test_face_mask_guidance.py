#!/usr/bin/env python3
"""Host-only tests for the P4.7 face-mask size guidance mirror in tools/validate_package.py."""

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


def png_header(w, h):
    return b"\x89PNG\r\n\x1a\n" + struct.pack(">I", 13) + b"IHDR" + struct.pack(">II", w, h) + b"\x08\x06\x00\x00\x00"


class FaceMaskGuidanceMirrorTest(unittest.TestCase):

    def _package(self, mask_name, data, node, mask_param=True):
        tmp = Path(tempfile.mkdtemp(prefix="xelvic-p47-"))
        (tmp / mask_name).write_bytes(data)
        manifest = {
            "schema": "xfilter/3",
            "id": "p47",
            "name": "P4.7",
            "assets": [{"id": "m", "type": "mask", "path": mask_name}],
            "materials": {
                "mat": {"template": "faceTexture@1", "params": {"map": "m", **({"mask": "m"} if mask_param else {})}},
            },
            "nodes": [node],
        }
        return manifest, str(tmp)

    def test_role_inference_is_explicit_only(self):
        self.assertEqual(vp._infer_face_mask_role({"type": "eyeColor"}), ("eye color", 64))
        self.assertEqual(vp._infer_face_mask_role({"type": "recolor", "mask": "$mask:lips"}), ("lips", 250))
        self.assertEqual(vp._infer_face_mask_role({"type": "faceMesh", "region": "eyeshadow"}), ("lashes/eyeshadow", 300))
        self.assertEqual(vp._infer_face_mask_role({"type": "post", "mask": "$mask:skin"}), ("blush/face paint", 450))
        self.assertIsNone(vp._infer_face_mask_role({"type": "faceMesh", "region": "nose_bridge"}))
        self.assertIsNone(vp._infer_face_mask_role({"type": "sprite"}))

    def test_oversized_lips_mask_warns_and_unknown_stays_silent(self):
        manifest, d = self._package("lips.png", png_header(512, 512),
                                    {"id": "lip", "type": "recolor", "mask": "$mask:lips", "material": "mat"})
        warns = vp.face_mask_size_warnings(manifest, d)
        self.assertEqual(len(warns), 1)
        self.assertIn("lips.png", warns[0])
        self.assertIn("512x512", warns[0])
        self.assertIn("lips guidance of 250px", warns[0])

        manifest, d = self._package("lips.png", png_header(250, 250),
                                    {"id": "lip", "type": "recolor", "mask": "$mask:lips", "material": "mat"})
        self.assertEqual(vp.face_mask_size_warnings(manifest, d), [])

        manifest, d = self._package("x.png", png_header(1024, 1024),
                                    {"id": "s", "type": "sprite", "material": "mat"})
        self.assertEqual(vp.face_mask_size_warnings(manifest, d), [])

        manifest, d = self._package("lips.png", png_header(512, 512),
                                    {"id": "lip", "type": "recolor", "mask": "$mask:lips", "material": "mat"},
                                    mask_param=False)
        self.assertEqual(vp.face_mask_size_warnings(manifest, d), [])

    def test_astc_and_webp_mask_dimensions_are_checked(self):
        astc = bytearray(16 + 16 * (256 // 4) * (256 // 4))
        astc[0:4] = bytes([0x13, 0xAB, 0xA1, 0x5C])
        astc[4], astc[5], astc[6] = 4, 4, 1
        astc[7], astc[10], astc[13] = 0, 0, 1
        astc[8], astc[11], astc[14] = 1, 1, 0  # 256, 256
        manifest, d = self._package("eye.astc", bytes(astc),
                                    {"id": "eye", "type": "eyeColor", "material": "mat"})
        warns = vp.face_mask_size_warnings(manifest, d)
        self.assertEqual(len(warns), 1)
        self.assertIn("eye color guidance of 64px", warns[0])

        webp = bytearray(30)
        webp[0:4] = b"RIFF"; webp[8:12] = b"WEBP"; webp[12:16] = b"VP8X"
        for off, val in ((24, 599), (27, 399)):
            webp[off] = val & 0xFF; webp[off + 1] = (val >> 8) & 0xFF; webp[off + 2] = (val >> 16) & 0xFF
        manifest, d = self._package("blush.webp", bytes(webp),
                                    {"id": "b", "type": "faceMesh", "region": "face_oval", "material": "mat"})
        warns = vp.face_mask_size_warnings(manifest, d)
        self.assertEqual(len(warns), 1)
        self.assertIn("600x400", warns[0])
        self.assertIn("450px", warns[0])


if __name__ == "__main__":
    unittest.main()
