#!/usr/bin/env python3
"""
P4.5 — ASTC authoring reference package builder.

Creates `app/src/main/assets/filters/ref_astc_texture/`:
  - `assets/badge.astc`   raw ASTC LDR 2D container, 4x4 blocks, constant-colour void-extent blocks
  - `assets/badge.png`    raster sibling fallback with the identical per-block colours
  - `manifest.json`       xfilter/3 sprite package declaring the `.astc` asset
  - `preview.jpg`         minimal thumbnail

Why void-extent blocks: the standard ASTC container is 16 bytes of header plus 16 bytes per
block. A void-extent block (block mode 0x1FC, H=0, reserved bits 3, all-ones extents, four 16-bit
UNORM endpoints) is a spec-valid LDR block that decodes to one constant RGBA colour per block.
The tool therefore authors a real, decodable ASTC asset without an external encoder, and the PNG
sibling is generated from the same per-block colours so the two surfaces agree by construction.
For photographic textures an ASTC encoder (e.g. `astcenc`) should replace the block writer; the
validation and container path are identical.

Run from the repository root:
    python -I tools/build_astc_package.py
"""

from __future__ import annotations

import hashlib
import json
import struct
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PACKAGE_DIR = ROOT / "app" / "src" / "main" / "assets" / "filters" / "ref_astc_texture"

ASTC_MAGIC = bytes([0x13, 0xAB, 0xA1, 0x5C])
BLOCK = 4
WIDTH = 64
HEIGHT = 64

# Two colours in a 4x4-block checker; PNG and ASTC use the same per-block colours.
COLOUR_A = (0xFF, 0xE6, 0x28, 0xFF)  # warm yellow
COLOUR_B = (0xE8, 0x5A, 0x8C, 0xFF)  # pink


def block_colour(bx: int, by: int) -> tuple[int, int, int, int]:
    return COLOUR_A if ((bx + by) % 2 == 0) else COLOUR_B


def astc_header(width: int, height: int, block_x: int = BLOCK, block_y: int = BLOCK) -> bytes:
    header = bytearray(16)
    header[0:4] = ASTC_MAGIC
    header[4] = block_x
    header[5] = block_y
    header[6] = 1
    for offset, value in ((7, width), (10, height), (13, 1)):
        header[offset] = value & 0xFF
        header[offset + 1] = (value >> 8) & 0xFF
        header[offset + 2] = (value >> 16) & 0xFF
    return bytes(header)


def void_extent_block(colour: tuple[int, int, int, int]) -> bytes:
    # Block mode 0x1FC (9 bits), H=0 (LDR), reserved bits 3, all-ones 13-bit extents.
    prefix = bytes([0xFC, 0xFD, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF])
    # 8-bit channels -> UNORM16 (c * 257).
    endpoints = struct.pack("<HHHH", *(c * 257 for c in colour))
    return prefix + endpoints


def make_astc(width: int, height: int) -> bytes:
    blocks_x = (width + BLOCK - 1) // BLOCK
    blocks_y = (height + BLOCK - 1) // BLOCK
    out = bytearray(astc_header(width, height))
    for by in range(blocks_y):
        for bx in range(blocks_x):
            out += void_extent_block(block_colour(bx, by))
    return bytes(out)


def make_png(width: int, height: int) -> bytes:
    sig = b"\x89PNG\r\n\x1a\n"
    ihdr_data = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    ihdr = struct.pack(">I", len(ihdr_data)) + b"IHDR" + ihdr_data + \
        struct.pack(">I", zlib.crc32(b"IHDR" + ihdr_data))
    raw = bytearray()
    for y in range(height):
        raw.append(0)  # filter none
        by = y // BLOCK
        for x in range(width):
            bx = x // BLOCK
            raw.extend(block_colour(bx, by))
    compressed = zlib.compress(bytes(raw))
    idat = struct.pack(">I", len(compressed)) + b"IDAT" + compressed + \
        struct.pack(">I", zlib.crc32(b"IDAT" + compressed))
    iend = struct.pack(">I", 0) + b"IEND" + struct.pack(">I", zlib.crc32(b"IEND"))
    return sig + ihdr + idat + iend


def make_minimal_jpeg() -> bytes:
    return bytes([
        0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
        0x01, 0x01, 0x00, 0x48, 0x00, 0x48, 0x00, 0x00, 0xFF, 0xDB, 0x00, 0x43,
        0x00, 0x08, 0x06, 0x06, 0x07, 0x06, 0x05, 0x08, 0x07, 0x07, 0x07, 0x09,
        0x09, 0x08, 0x0A, 0x0C, 0x14, 0x0D, 0x0C, 0x0B, 0x0B, 0x0C, 0x19, 0x12,
        0x13, 0x0F, 0x14, 0x1D, 0x1A, 0x1F, 0x1E, 0x1D, 0x1A, 0x1C, 0x1C, 0x20,
        0x24, 0x2E, 0x27, 0x20, 0x22, 0x2C, 0x23, 0x1C, 0x1C, 0x28, 0x37, 0x29,
        0x2C, 0x30, 0x31, 0x34, 0x34, 0x34, 0x1F, 0x27, 0x39, 0x3D, 0x38, 0x32,
        0x3C, 0x2E, 0x33, 0x34, 0x32, 0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01,
        0x00, 0x01, 0x01, 0x01, 0x11, 0x00, 0xFF, 0xC4, 0x00, 0x1F, 0x00, 0x00,
        0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
        0x09, 0x0A, 0x0B, 0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F,
        0x00, 0x7F, 0x00, 0xBF, 0xFF, 0xD9
    ])


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def build() -> None:
    (PACKAGE_DIR / "assets").mkdir(parents=True, exist_ok=True)
    astc = make_astc(WIDTH, HEIGHT)
    png = make_png(WIDTH, HEIGHT)
    jpeg = make_minimal_jpeg()
    (PACKAGE_DIR / "assets" / "badge.astc").write_bytes(astc)
    (PACKAGE_DIR / "assets" / "badge.png").write_bytes(png)
    (PACKAGE_DIR / "preview.jpg").write_bytes(jpeg)

    manifest = {
        "schema": "xfilter/3",
        "id": "ref_astc_texture",
        "name": "ASTC Badge Reference",
        "version": "1.0.0",
        "description": "ASTC authoring reference: sprite texture declared as a raw .astc asset with a sibling PNG fallback for devices without ASTC LDR support.",
        "requires": {
            "runtime": 3,
            "features": ["node.sprite@1", "material.unlit@1", "blend.alpha@1"],
            "faces": 1
        },
        "materials": {
            "mat_badge": {
                "template": "unlit@1",
                "params": {"map": "badge"},
                "blend": "alpha"
            }
        },
        "nodes": [
            {
                "id": "badge_node",
                "type": "sprite",
                "anchor": "cheek_left",
                "material": "mat_badge",
                "asset": "badge",
                "size": {"widthFW": 0.18, "heightFW": 0.18},
                "transform": {"position": [0.0, 0.0, 0.02], "rotationFollow": "full"}
            }
        ],
        "preview": {"path": "preview.jpg", "role": "thumbnail"},
        "assets": [
            {
                "id": "badge",
                "type": "image",
                "path": "assets/badge.astc",
                "sha256": sha256(astc),
                "bytes": len(astc)
            }
        ],
        "tiers": {
            "A": {"textureMaxSize": 1024},
            "B": {"textureMaxSize": 512},
            "C": {"textureMaxSize": 256}
        }
    }
    (PACKAGE_DIR / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {PACKAGE_DIR}")
    print(f"  badge.astc {len(astc)} bytes (sha256 {sha256(astc)[:16]}...)")
    print(f"  badge.png  {len(png)} bytes")


if __name__ == "__main__":
    build()
