#!/usr/bin/env python3
"""SS-P3 parity tests for `compose.screenSpace@1` and `lifecycle.faceIndependent@1` in Python validators."""

import copy
import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("validate_package", _TOOLS / "validate_package.py")
vp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vp)

_spec_xc = importlib.util.spec_from_file_location("xaca_contract_check", _TOOLS / "xaca_contract_check.py")
xc = importlib.util.module_from_spec(_spec_xc)
_spec_xc.loader.exec_module(xc)


def _valid_screen_space_manifest():
    return {
        "schema": "xfilter/4",
        "id": "py_ssp3_valid",
        "name": "SS-P3 Valid",
        "version": "1.0.0",
        "requires": {
            "features": ["compose.screenSpace@1", "lifecycle.faceIndependent@1"]
        },
        "assets": [
            {"id": "tex_frame", "type": "image", "path": "assets/frame.png"}
        ],
        "materials": {
            "mat_frame": {
                "template": "unlit@1",
                "blend": "alpha",
                "depthTest": False,
                "depthWrite": False,
                "params": {"map": "tex_frame"},
            }
        },
        "nodes": [
            {
                "id": "grade",
                "type": "post",
                "effect": "colorGrade",
                "renderOrder": 1,
            },
            {
                "id": "post_frame",
                "type": "sprite",
                "space": "screen",
                "asset": "tex_frame",
                "material": "mat_frame",
                "renderOrder": 10,
                "composition": {
                    "target": "capture",
                    "stage": "postPost",
                    "lifecycleScope": "always",
                    "mirrorPolicy": "never",
                },
                "screenLayout": {
                    "mode": "anchor",
                    "anchor": "bottom_right",
                    "safeArea": "inset",
                    "size": {
                        "width": 0.28,
                        "height": 0.12,
                        "units": "viewportMin",
                        "preserveAspect": True,
                    },
                    "offset": [-0.04, -0.04],
                },
            },
            {
                "id": "display_hud",
                "type": "sprite",
                "space": "screen",
                "asset": "tex_frame",
                "material": "mat_frame",
                "renderOrder": 20,
                "composition": {
                    "target": "displayOnly",
                    "stage": "displayAfterPresent",
                    "lifecycleScope": "always",
                    "mirrorPolicy": "never",
                },
                "screenLayout": {
                    "mode": "contain",
                    "safeArea": True,
                },
            },
        ],
        "photo": {
            "noFacePolicy": "renderFaceIndependent",
        },
        "visualContract": {
            "requiredEffects": [
                {
                    "id": "eff_grade",
                    "nodes": ["grade"],
                    "passes": [],
                    "materials": [],
                    "assets": [],
                    "parameters": [],
                },
                {
                    "id": "eff_frame",
                    "nodes": ["post_frame"],
                    "passes": [],
                    "materials": ["mat_frame"],
                    "assets": ["tex_frame"],
                    "parameters": [],
                },
                {
                    "id": "eff_hud",
                    "nodes": ["display_hud"],
                    "passes": [],
                    "materials": ["mat_frame"],
                    "assets": ["tex_frame"],
                    "parameters": [],
                },
            ],
            "preserve": {
                "conditionalVisibility": True,
                "animations": True,
                "triggers": True,
                "faceLifecycle": True,
                "userParameters": True,
                "multiFace": True,
            },
        },
        "capabilityRequirements": [],
        "variants": [
            {
                "id": "universal",
                "status": "experimental",
                "assets": ["tex_frame"],
                "execution": {
                    "eff_grade": "post.colorGrade@1",
                    "eff_frame": "compose.screenSpace@1",
                    "eff_hud": "compose.screenSpace@1",
                },
            }
        ],
        "budgets": {"maxPackageBytes": 1048576, "maxNodes": 16},
    }


class ScreenSpaceContractParityTest(unittest.TestCase):
    def test_valid_xfilter4_screen_space_manifest_passes(self):
        manifest = _valid_screen_space_manifest()
        self.assertIsNone(vp.screen_space_composition_error(manifest))
        ok, err, _ = xc.check_manifest(manifest)
        self.assertTrue(ok, f"Expected valid xfilter/4 manifest, got: {err}")

    def test_rejects_xfilter3_screen_space(self):
        m = _valid_screen_space_manifest()
        m["schema"] = "xfilter/3"
        self.assertIsNotNone(vp.screen_space_composition_error(m))

    def test_rejects_missing_screen_space_capability(self):
        m = _valid_screen_space_manifest()
        m["requires"]["features"] = ["lifecycle.faceIndependent@1"]
        m["variants"][0]["execution"]["eff_frame"] = "node.sprite@1"
        m["variants"][0]["execution"]["eff_hud"] = "node.sprite@1"
        self.assertIsNotNone(vp.screen_space_composition_error(m))

    def test_rejects_display_only_post_post_stage(self):
        m = _valid_screen_space_manifest()
        m["nodes"][2]["composition"]["stage"] = "postPost"
        ok, err, _ = xc.check_manifest(m)
        self.assertFalse(ok)
        self.assertIn("displayAfterPresent", err)

    def test_rejects_unknown_layout_field(self):
        m = _valid_screen_space_manifest()
        m["nodes"][1]["screenLayout"]["extraKey"] = 1
        ok, _, _ = xc.check_manifest(m)
        self.assertFalse(ok)

    def test_rejects_render_face_independent_without_capability(self):
        m = _valid_screen_space_manifest()
        m["requires"]["features"] = ["compose.screenSpace@1"]
        ok, err, _ = xc.check_manifest(m)
        self.assertFalse(ok)
        self.assertIn("lifecycle.faceIndependent@1", err)

    def test_rejects_display_only_solely_on_non_scene_camera(self):
        m = _valid_screen_space_manifest()
        m["renderGraph"] = {
            "layers": ["default", "hud_only"],
            "renderTargets": [{"id": "rt_aux", "format": "rgba8", "clearColor": "color"}],
            "cameras": [
                {"id": "cam_aux", "target": "$rt:rt_aux", "layers": ["hud_only"]},
                {"id": "cam_scene", "target": "$scene", "layers": ["default"]},
            ],
        }
        m["nodes"][2]["layer"] = "hud_only"
        self.assertIsNotNone(vp.screen_space_composition_error(m))


if __name__ == "__main__":
    unittest.main()
