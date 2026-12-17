#!/usr/bin/env python3
"""Host-only tests for the P4.3 pass-usage mirror in tools/validate_package.py."""

from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

_MODULE_PATH = Path(__file__).resolve().parent / "validate_package.py"
_spec = importlib.util.spec_from_file_location("validate_package", _MODULE_PATH)
vp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vp)


class PassUsageMirrorTest(unittest.TestCase):

    def test_empty_stage_and_unread_output_warn(self):
        manifest = {
            "nodes": [{"id": "prop", "type": "sprite"}],
            "passes": [
                {"id": "occluder_stage", "stage": "occluders"},
                {"id": "dead_write", "template": "post.grain@1", "reads": ["$scene"], "writes": "$rt:unused"},
            ],
        }
        warnings = vp.analyze_pass_usage(manifest)
        self.assertIn("pass.zeroDraw: 'occluder_stage' draws nothing", warnings)
        self.assertIn("pass.unusedOutput: 'dead_write' writes '$rt:unused' with no later reader", warnings)

    def test_consumed_graph_is_silent_and_canonical_graph_is_skipped(self):
        manifest = {
            "nodes": [{"id": "prop", "type": "sprite"}],
            "passes": [
                {"id": "stage_opaque", "stage": "opaque_nodes", "reads": ["$camera"], "writes": "$scene"},
                {"id": "soft", "template": "post.grain@1", "reads": ["$scene"], "writes": "$rt:temp"},
                {"id": "finish", "template": "post.grain@1", "reads": ["$rt:temp"], "writes": "$scene"},
            ],
        }
        self.assertEqual([], vp.analyze_pass_usage(manifest))
        self.assertEqual([], vp.analyze_pass_usage({"nodes": []}))


if __name__ == "__main__":
    unittest.main(verbosity=2)
