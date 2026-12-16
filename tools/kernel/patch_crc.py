#!/usr/bin/env python3
"""Rewrite one imported symbol's modversion CRC in a kernel module; standard library only.

Why this exists: OnePlus has published the OnePlus 15 kernel only up to 6.12.58
(16.0.10.601). Builds on 6.12.69 (ColorOS 17 / Android 17) ship a cfg80211 whose
`cfg80211_inform_bss_frame_data` carries another CRC, and nothing else in the
import table differs (616 of 617 imports match upstream OPAirDrop's module for
that kernel). Upstream rewrote that one CRC (cyan-lamp/OPAirDrop cf77c19) and
measured 90 MB/s on an OPPO PMA120 running it. This does the same, reproducibly:
both tables (`__versions` and the extended `__version_ext_crcs`) or nothing,
and only when the old value is the expected one.

A matching CRC is a promise the source cannot keep here: if the type behind
the CRC really changed, the module runs against a layout it was not built for.
The app picks such a pack only when every other import matches the phone.

usage: patch_crc.py IN.ko OUT.ko SYMBOL OLD_CRC NEW_CRC
"""
import struct
import sys
from pathlib import Path


def cstring(data, offset):
    return data[offset:data.index(b"\0", offset)].decode()


def sections(data):
    if data[:6] != b"\x7fELF\x02\x01":
        raise ValueError("requires an uncompressed little-endian ELF64 module")
    shoff, = struct.unpack_from("<Q", data, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", data, 0x3A)
    if shentsize != 64 or not 0 < shstrndx < shnum:
        raise ValueError("unsupported section table")
    headers = [struct.unpack_from("<IIQQQQIIQQ", data, shoff + i * 64) for i in range(shnum)]
    names_off = headers[shstrndx][4]
    out = {}
    for h in headers:
        out[cstring(data, names_off + h[0])] = (h[4], h[5])  # offset, size
    return out


def patch(data, symbol, old, new):
    secs = sections(data)
    hits = 0
    if "__versions" in secs:
        off, size = secs["__versions"]
        for rec in range(off, off + size, 64):
            if cstring(data, rec + 8) == symbol:
                crc, = struct.unpack_from("<Q", data, rec)
                if crc != old:
                    raise ValueError(f"__versions: {symbol} is {crc:#010x}, expected {old:#010x}")
                struct.pack_into("<Q", data, rec, new)
                hits += 1
    if "__version_ext_names" in secs or "__version_ext_crcs" in secs:
        noff, nsize = secs["__version_ext_names"]
        coff, csize = secs["__version_ext_crcs"]
        # As the kernel reads them: one name per CRC, then only NUL padding.
        blob = data[noff:noff + nsize]
        names, at = [], 0
        for _ in range(csize // 4):
            end = blob.find(b"\0", at)
            if end <= at:
                raise ValueError("extended version names end early or hold an empty name")
            names.append(blob[at:end])
            at = end + 1
        if csize % 4 or blob[at:].strip(b"\0"):
            raise ValueError("extended version tables disagree in length")
        for i, name in enumerate(names):
            if name.decode() == symbol:
                crc, = struct.unpack_from("<I", data, coff + 4 * i)
                if crc != old:
                    raise ValueError(f"__version_ext_crcs: {symbol} is {crc:#010x}, expected {old:#010x}")
                struct.pack_into("<I", data, coff + 4 * i, new)
                hits += 1
    if hits == 0:
        raise ValueError(f"{symbol} is not imported")
    return hits


def main():
    if len(sys.argv) != 6:
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    src, dst, symbol = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3]
    old, new = int(sys.argv[4], 16), int(sys.argv[5], 16)
    data = bytearray(src.read_bytes())
    try:
        hits = patch(data, symbol, old, new)
    except (ValueError, KeyError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    dst.write_bytes(data)
    print(f"{symbol}: {old:#010x} -> {new:#010x} in {hits} table(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
