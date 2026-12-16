#!/usr/bin/env python3
"""Checks every bundled driver pack against a phone's ABI table, offline.

An unsupported SM8850 phone reports, through the crash telemetry, the table `awdld abidump`
wrote on it: for each symbol a bundled pack imports, the CRC the phone's loaded factory
modules were accepted with, or what else the phone knows about the name. This script reads
that table back -- from a GlitchTip/Sentry event JSON, where it is split over the extras
`abi_table_1`, `abi_table_2`, ..., or from a raw dump -- and gives each pack under
`kernel/packs` the verdict `awdld modcheck` would give it on that phone:

    pack x9u-kmi6: fail
      qca_cld3_peach_v2.ko differ cfg80211_inform_bss_frame_data want=a8c56d7b have=bc699095
    pack x9u-kmi6a17: ok
    fits: x9u-kmi6a17

The rules are modcheck's (crates/awdl/src/modcheck.rs), with every module of the pack
passed as `--provides`, as `pack_modcheck` in tools/awdl-stack.sh does:

  * the table's CRC equal to the pack's: verified; different: differ (a failure);
  * `conflict`, `present`, `unknown`: unverified;
  * `absent` (a complete kallsyms does not list it and no factory module exports it):
    missing (a failure), unless one of the pack's own modules exports it;
  * a name the table does not list at all: unverified, counted as `untabled` -- the pack
    imports something the table was not built for;
  * `refs=0`: the phone had no reference module, so the verdict is `noverdict`.

The table carries a line count and a CRC-32 of everything above its end line; a table cut
short or edited on the way is refused (exit 2) instead of judged. A pass means what a
modcheck pass means: the two insmod refusals modcheck predicts will not happen. Struct
layout, kCFI and firmware are not covered.

Usage:
    tools/abi-check.py [--packs DIR] EVENT.json|DUMP.txt
    GLITCHTIP_TOKEN=... tools/abi-check.py [--packs DIR] --fetch EVENT_JSON_URL

Exit: 0 the table was valid (whatever the verdicts); 2 table truncated or altered;
3 the event has no table (a report sent without root); 1 bad arguments or unreadable input.
"""
import argparse
import gzip
import json
import os
from pathlib import Path
import re
import struct
import sys
import urllib.request
import zlib

EXIT_OK = 0
EXIT_USAGE = 1
EXIT_ALTERED = 2
EXIT_NO_TABLE = 3

MAX_NAME = 512
MAX_SECTIONS = 4096
SHT_NOBITS = 8
ET_REL = 1
EM_AARCH64 = 183
ROLES = ("provider", "qca", "mac80211", "wonder")

HEADER = re.compile(r"^ABIDUMP 1 refs=(\d+) kallsyms=(complete|partial|none) names=(\d+)$")
END = re.compile(r"^ABIDUMP end lines=(\d+) crc32=([0-9a-f]{8})$")
STATUS = re.compile(r"^(?:[0-9a-f]{8}|conflict|present|absent|unknown)$")
CHUNK_KEY = re.compile(r"^abi_table_(\d+)$")


class Usage(Exception):
    pass


class Altered(Exception):
    pass


class NoTable(Exception):
    pass


class Fault(Exception):
    """A module file that cannot be read the way modcheck reads it."""


# ---------------------------------------------------------------- the table


def table_text(document):
    """The abidump text inside an event JSON: every `abi_table_<n>` string, in order."""
    chunks = {}
    single = []

    def walk(node):
        if isinstance(node, dict):
            for key, value in node.items():
                match = CHUNK_KEY.match(str(key))
                if match and isinstance(value, str):
                    chunks.setdefault(int(match.group(1)), value)
                elif key == "abi_table" and isinstance(value, str):
                    single.append(value)
                else:
                    walk(value)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(document)
    if chunks:
        return "".join(chunks[i] for i in sorted(chunks))
    if single:
        return single[0]
    raise NoTable("the event carries no abi_table")


def parse_table(text):
    """Verifies and parses a dump; returns (refs, kallsyms, {name: status})."""
    if not text.startswith("ABIDUMP"):
        if "missing" in text.lower():
            raise NoTable(f"abi table missing: {text.strip()[:200]}")
        raise Altered("does not start with an ABIDUMP header")
    lines = text.split("\n")
    end_at = None
    for i in range(len(lines) - 1, -1, -1):
        if lines[i].startswith("ABIDUMP end"):
            end_at = i
            break
    if end_at is None:
        raise Altered("no end line (cut short)")
    if any(line.strip() for line in lines[end_at + 1:]):
        raise Altered("text after the end line")
    end = END.match(lines[end_at])
    if not end:
        raise Altered(f"bad end line: {lines[end_at][:120]}")
    body = "\n".join(lines[:end_at]) + "\n"
    actual = zlib.crc32(body.encode("utf-8")) & 0xFFFFFFFF
    if f"{actual:08x}" != end.group(2):
        raise Altered(f"crc32 {actual:08x} != {end.group(2)}")
    header = HEADER.match(lines[0])
    if not header:
        raise Altered(f"bad header: {lines[0][:120]}")
    rows = lines[1:end_at]
    if len(rows) != int(end.group(1)) or len(rows) != int(header.group(3)):
        raise Altered(f"{len(rows)} name lines, header says {header.group(3)}, end says {end.group(1)}")
    table = {}
    previous = None
    for row in rows:
        parts = row.split(" ")
        if len(parts) != 2 or not parts[0] or not STATUS.match(parts[1]):
            raise Altered(f"bad line: {row[:120]}")
        name = parts[0]
        if previous is not None and name.encode() <= previous.encode():
            raise Altered(f"lines out of order at {name}")
        previous = name
        table[name] = parts[1]
    return int(header.group(1)), header.group(2), table


# ---------------------------------------------------------------- module files


def read_module(data):
    """(imports {name: crc}, exports set) of an ELF64 LE AArch64 relocatable object."""
    if len(data) < 4 or data[:4] != b"\x7fELF":
        raise Fault("not an ELF file")
    if len(data) < 64:
        raise Fault("truncated")
    if data[4] != 2 or data[5] != 1:
        raise Fault("not little-endian ELF64")
    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    if e_type != ET_REL or e_machine != EM_AARCH64:
        raise Fault("not an AArch64 relocatable object")
    shoff = struct.unpack_from("<Q", data, 0x28)[0]
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", data, 0x3A)
    if shentsize != 64:
        raise Fault("unexpected section header size")
    if shnum == 0 or shnum > MAX_SECTIONS:
        raise Fault("unsupported section count")
    if shstrndx == 0 or shstrndx >= shnum:
        raise Fault("bad section name table index")
    if shoff + shnum * 64 > len(data):
        raise Fault("truncated")
    sections = []
    for i in range(shnum):
        name, kind, _flags, _addr, offset, size = struct.unpack_from("<IIQQQQ", data, shoff + i * 64)
        sections.append((name, kind, offset, size))

    def payload(section):
        _name, kind, offset, size = section
        if kind == SHT_NOBITS:
            return b""
        if offset + size > len(data):
            raise Fault("truncated")
        return data[offset:offset + size]

    names = payload(sections[shstrndx])

    def section_name(section):
        tail = names[section[0]:section[0] + MAX_NAME + 1]
        end = tail.find(b"\0")
        return tail[:end] if end >= 0 else None

    def find(wanted):
        for section in sections:
            if section_name(section) == wanted:
                return payload(section)
        return None

    imports = {}

    def add(name, crc):
        known = imports.get(name)
        if known is not None and known != crc:
            raise Fault(f"two CRCs for {name} in one module")
        imports[name] = crc

    versions = find(b"__versions")
    if versions is not None:
        if len(versions) % 64:
            raise Fault("__versions is not a whole number of records")
        for at in range(0, len(versions), 64):
            crc = struct.unpack_from("<Q", versions, at)[0] & 0xFFFFFFFF
            field = versions[at + 8:at + 64]
            end = field.find(b"\0")
            if end < 0:
                raise Fault("unterminated name in __versions")
            if end:
                add(field[:end].decode("utf-8", "replace"), crc)
    crcs, ext_names = find(b"__version_ext_crcs"), find(b"__version_ext_names")
    if (crcs is None) != (ext_names is None):
        raise Fault("only one of the extended modversion sections")
    if crcs is not None:
        if len(crcs) % 4:
            raise Fault("__version_ext_crcs is not a whole number of CRCs")
        rest = ext_names
        for at in range(0, len(crcs), 4):
            end = rest.find(b"\0")
            if end < 0:
                raise Fault("fewer extended version names than CRCs")
            name = rest[:end]
            if not name or len(name) > MAX_NAME:
                raise Fault("bad extended version name")
            add(name.decode("utf-8", "replace"), struct.unpack_from("<I", crcs, at)[0])
            rest = rest[end + 1:]
        if rest.strip(b"\0"):
            raise Fault("more extended version names than CRCs")
    exports = set()
    strings = find(b"__ksymtab_strings")
    if strings is not None:
        for name in strings.split(b"\0"):
            if name and len(name) <= MAX_NAME:
                exports.add(name.decode("utf-8", "replace"))
    return imports, exports


def load_pack(pack_json):
    """(id, [(module file, imports, exports)]) as stageKernelAssets would stage the pack."""
    spec = json.loads(pack_json.read_text(encoding="utf-8"))
    pack_id = str(spec.get("id") or pack_json.parent.name)
    payload = (pack_json.parent / str(spec.get("payload_dir") or ".")).resolve()
    modules = []
    for role in ROLES:
        declared = (spec.get("modules") or {}).get(role)
        if not declared:
            continue
        declared = str(declared)
        raw = declared[:-3] if declared.endswith(".gz") else declared
        gz, plain = payload / (raw + ".gz"), payload / raw
        if gz.is_file() and plain.is_file():
            raise Fault(f"{raw} exists as both .ko and .ko.gz")
        if gz.is_file():
            data = gzip.decompress(gz.read_bytes())
        elif plain.is_file():
            data = plain.read_bytes()
        else:
            raise Fault(f"{role} payload {raw}(.gz) not found")
        try:
            imports, exports = read_module(data)
        except Fault as fault:
            raise Fault(f"{raw}: {fault}") from None
        modules.append((raw, imports, exports))
    return pack_id, modules


# ---------------------------------------------------------------- verdicts


def judge(modules, refs, table):
    """(verdict, report lines) for one pack's modules against the table."""
    provides = set()
    for _file, _imports, exports in modules:
        provides |= exports
    failed = False
    lines = []
    untabled = []
    for file, imports, _exports in modules:
        for name in sorted(imports, key=lambda n: n.encode()):
            crc = imports[name]
            status = table.get(name)
            if status is None:
                untabled.append(name)
            elif refs == 0:
                continue
            elif status not in ("conflict", "present", "absent", "unknown"):
                if int(status, 16) != crc:
                    failed = True
                    lines.append(f"  {file} differ {name} want={crc:08x} have={status}")
            elif status == "absent" and name not in provides:
                failed = True
                lines.append(f"  {file} missing {name}")
    if untabled:
        shown = ",".join(untabled[:20]) + (",..." if len(untabled) > 20 else "")
        lines.append(f"  untabled={len(untabled)} {shown}")
    if refs == 0:
        return "noverdict", lines
    return ("fail" if failed else "ok"), lines


def check(text, packs_dir, out):
    refs, kallsyms, table = parse_table(text)
    print(f"table: refs={refs} kallsyms={kallsyms} names={len(table)}", file=out)
    fits = []
    for pack_json in sorted(Path(packs_dir).glob("*/pack.json")):
        try:
            pack_id, modules = load_pack(pack_json)
        except (Fault, OSError, ValueError) as fault:
            print(f"pack {pack_json.parent.name}: error {fault}", file=out)
            continue
        verdict, lines = judge(modules, refs, table)
        print(f"pack {pack_id}: {verdict}", file=out)
        for line in lines:
            print(line, file=out)
        if verdict == "ok":
            fits.append(pack_id)
    print(f"fits: {' '.join(fits) if fits else 'none'}", file=out)


# ---------------------------------------------------------------- input


def read_input(path):
    raw = Path(path).read_bytes().decode("utf-8", "replace")
    try:
        document = json.loads(raw)
    except ValueError:
        return raw
    return table_text(document)


def fetch(url):
    token = os.environ.get("GLITCHTIP_TOKEN", "")
    if not token:
        raise Usage("--fetch needs an API token in the GLITCHTIP_TOKEN environment variable")
    request = urllib.request.Request(url, headers={
        "Authorization": f"Bearer {token}",
        "Accept": "application/json",
    })
    with urllib.request.urlopen(request, timeout=30) as response:
        document = json.loads(response.read().decode("utf-8", "replace"))
    return table_text(document)


class Parser(argparse.ArgumentParser):
    def error(self, message):
        raise Usage(message)


def main(argv):
    default_packs = Path(__file__).resolve().parent.parent / "kernel" / "packs"
    parser = Parser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--packs", default=str(default_packs), help="driver packs directory")
    parser.add_argument("--fetch", metavar="URL", help="download the event JSON from this URL")
    parser.add_argument("input", nargs="?", help="event JSON or raw abidump text")
    try:
        args = parser.parse_args(argv)
        if bool(args.fetch) == bool(args.input):
            raise Usage("give either an input file or --fetch URL")
        text = fetch(args.fetch) if args.fetch else read_input(args.input)
        check(text, args.packs, sys.stdout)
        return EXIT_OK
    except Usage as why:
        print(f"usage error: {why}", file=sys.stderr)
        return EXIT_USAGE
    except NoTable as why:
        print(str(why))
        return EXIT_NO_TABLE
    except Altered as why:
        print(f"table truncated or altered: {why}")
        return EXIT_ALTERED
    except OSError as why:
        print(f"cannot read input: {why}", file=sys.stderr)
        return EXIT_USAGE


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
