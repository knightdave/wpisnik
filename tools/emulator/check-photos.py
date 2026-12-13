"""Check the exact WebP containers in the test site's new commit, in Markdown order."""

import hashlib
from pathlib import Path
import struct
import sys


def dimensions(data):
    # The four opaque fixtures must each be one lossy still. Refuse extra chunks
    # (including EXIF, XMP and ICC), any trailing bytes and truncated frames.
    if len(data) < 30 or data[:4] != b"RIFF" or data[8:16] != b"WEBPVP8 ":
        raise ValueError("expected a single lossy WebP")
    total = int.from_bytes(data[4:8], "little")
    size = int.from_bytes(data[16:20], "little")
    if total + 8 != len(data) or size < 10 or 20 + size + size % 2 != len(data):
        raise ValueError("extra or incomplete data")
    if data[20] & 1 or data[23:26] != b"\x9d\x01\x2a" or b"synthetic-gps-marker" in data:
        raise ValueError("expected a key frame without the source marker")
    return struct.unpack_from("<HH", data, 26)


def check(directory):
    for index, expected in enumerate([(400, 800), (96, 64), (128, 80), (2048, 1024)], 1):
        name = f"quiet-bay-{index}.webp"
        data = (directory / name).read_bytes()
        try:
            width, height = dimensions(data)
        except ValueError as error:
            # Report only container structure for these synthetic files.
            tag = data[12:16].hex()
            raise ValueError(f"{name} {len(data)} bytes, first chunk {tag}: {error}") from error
        if (width, height) != expected:
            raise ValueError(f"{name} has size {width}x{height}, expected {expected}")
        print(f"{name} {width}x{height} {hashlib.sha256(data).hexdigest()}")


if __name__ == "__main__":
    try:
        check(Path(sys.argv[1]))
    except ValueError as error:
        print(error, file=sys.stderr)
        sys.exit(1)
    except OSError:
        print("could not read photo evidence", file=sys.stderr)
        sys.exit(2)
