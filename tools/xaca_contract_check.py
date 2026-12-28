#!/usr/bin/env python3
"""XACA X3: standalone xfilter/4 visual-contract checker.

Mirrors the Kotlin `XFilter4ContractValidator` via the shared Python implementation in
`validate_package.py`. Validates structure and references only; variant selection is X4. A
`certified` variant passes only when its certification matches engine-approved evidence supplied
with `--evidence <json>` (the package can never self-certify).
"""

import importlib.util
import json
import sys
from pathlib import Path

_TOOLS = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("validate_package", _TOOLS / "validate_package.py")
vp = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vp)


def load_manifest(target):
    path = Path(target)
    if path.is_dir():
        path = path / "manifest.json"
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def load_evidence(path):
    with open(path, "r", encoding="utf-8") as f:
        loaded = json.load(f)
    return loaded.get("approved", []) if isinstance(loaded, dict) else loaded


def check_manifest(manifest, approved_evidence=None):
    """Returns (ok, error_reason, warnings)."""
    if not isinstance(manifest, dict):
        return False, "xaca.contract: manifest must be a JSON object", []
    if manifest.get("schema") != "xfilter/4":
        return False, f"manifest schema is '{manifest.get('schema')}', not xfilter/4", []
    top_error = vp.validate_xfilter4_top_level(manifest)
    if top_error:
        return False, top_error, []
    result = vp.validate_xfilter4_contract(manifest, approved_evidence)
    return result.is_valid, result.error_reason, result.warnings


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    evidence = None
    if "--evidence" in args:
        idx = args.index("--evidence")
        if idx + 1 >= len(args):
            print("Usage: python xaca_contract_check.py <manifest_or_package_dir> [--evidence <json>]")
            return 2
        evidence = load_evidence(args[idx + 1])
        del args[idx:idx + 2]
    if len(args) != 1:
        print("Usage: python xaca_contract_check.py <manifest_or_package_dir> [--evidence <json>]")
        return 2

    manifest = load_manifest(args[0])
    ok, error_reason, warnings = check_manifest(manifest, evidence)
    for warn in warnings:
        print(f"Warning: {warn}")
    if not ok:
        print(f"Error: {error_reason}")
        return 1
    print(f"xfilter/4 visual contract valid: {manifest.get('id')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
