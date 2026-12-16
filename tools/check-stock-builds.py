#!/usr/bin/env python3
"""Which driver pack each stored factory firmware would get, decided by the real code.

For every build directory under --builds (one per firmware: `meta.json`, `abi.json.gz`
with every module's imports and exports, and `wifi/*.ko`, the factory Wi-Fi modules), this
sets up the phone the way `tools/awdl-stack.sh` sees it and runs the script's own
`preflight_check` -- `matching_packs`, `factory_driver_version`, `select_pack_by_abi` and
the real `awdld modcheck` -- on the real pack env files and modules the build staged
(`android/app/build/kernelAssets/kernel`, from `./gradlew stageKernelAssets`). It prints
the pack that would be installed, its tier, whether the boot autoload may load it without
a manual install first, and every candidate's modcheck verdict.

Fixtures, per build (in a temporary directory, removed afterwards):

  * getprop: board `canoe`, SoC `SM8850`, the build's model, a fingerprint naming the build;
    uname -r: the build's kernel release (its vermagic);
  * /proc/modules: the names in the build's modules.load files plus its Wi-Fi modules;
  * the reference modules modcheck reads (`--ref-dir`): one small ELF per vendor_dlkm and
    system_dlkm module, carrying exactly the import CRCs and export names abi.json.gz lists
    (the two tables modcheck reads, `__version_ext_*` and `__ksymtab_strings`);
  * the factory modules preflight looks for (`find_stock_ko`): the build's real
    qca_cld3_peach_v2.ko, wonder.ko (when the build has one) and mac80211.ko;
  * PCI: one WCN7851 endpoint (17cb:110e).

What this cannot see:

  * /proc/kallsyms is not part of a firmware image, so modcheck runs without it: a symbol no
    factory module imports or exports is "unverified", never "missing". On a phone the
    complete kallsyms can still turn such a name into a refusal (as cnss2's Wonder hook did
    on 16.0.5.701), and the provider decision (`provider_needed`) falls back to "is there a
    factory wonder.ko";
  * the loaded set is approximated from modules.load (on a phone it is /proc/modules);
  * nothing is loaded: struct layout, kCFI, firmware and the kernel's own insmod checks are
    out of reach, as they are for modcheck on a phone;
  * the boot autoload column assumes no manual-install record (`devices.verified` only).

Usage:
  tools/check-stock-builds.py --builds DIR [--assets DIR] [--awdld PATH] [--sh SHELL]
                              [--build NAME]... [--markdown]
The default awdld is a host build: `cargo build --release -p opairdrop-awdl --bin awdld`.
"""
import argparse
import gzip
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
SCRIPT = os.path.join(HERE, "awdl-stack.sh")


def elf_module(imports, exports):
    """A relocatable AArch64 ELF64 with the extended modversion tables and an export list."""
    names = [n for n in imports if n and len(n.encode()) <= 512]
    crcs = b"".join(struct.pack("<I", imports[n] & 0xffffffff) for n in names)
    ext_names = b"".join(n.encode() + b"\0" for n in names)
    ksym = b"".join(e.encode() + b"\0" for e in exports if e)
    sections = [("__version_ext_crcs", crcs), ("__version_ext_names", ext_names)]
    if ksym:
        sections.append(("__ksymtab_strings", ksym))
    out = bytearray(64)
    shstr = bytearray(b"\0")
    headers = [bytes(64)]
    for name, data in sections:
        while len(out) % 8:
            out.append(0)
        headers.append(struct.pack("<IIQQQQIIQQ", len(shstr), 1, 0, 0, len(out), len(data), 0, 0, 1, 0))
        shstr += name.encode() + b"\0"
        out += data
    name_off = len(shstr)
    shstr += b".shstrtab\0"
    headers.append(struct.pack("<IIQQQQIIQQ", name_off, 3, 0, 0, len(out), len(shstr), 0, 0, 1, 0))
    out += shstr
    while len(out) % 8:
        out.append(0)
    table = len(out)
    for h in headers:
        out += h
    out[0:4] = b"\x7fELF"
    out[4], out[5], out[6] = 2, 1, 1
    struct.pack_into("<HHI", out, 16, 1, 183, 1)
    struct.pack_into("<Q", out, 0x28, table)
    struct.pack_into("<H", out, 0x34, 64)
    struct.pack_into("<HHH", out, 0x3a, 64, len(headers), len(headers) - 1)
    return bytes(out)


def module_name(path):
    base = os.path.basename(path)
    return (base[:-3] if base.endswith(".ko") else base).replace("-", "_")


def write(path, text, mode=0o644):
    with open(path, "w") as f:
        f.write(text)
    os.chmod(path, mode)


def fixtures(build_dir, tmp, assets, awdld):
    meta = json.load(open(os.path.join(build_dir, "meta.json")))
    abi = json.load(gzip.open(os.path.join(build_dir, "abi.json.gz"), "rt"))
    wifi = os.path.join(build_dir, "wifi")
    # Reference modules: what the phone's --ref-dir walk would read.
    for part in ("vendor_dlkm", "system_dlkm"):
        os.makedirs(os.path.join(tmp, "refs", part))
    for key, m in abi["modules"].items():
        if "error" in m or m.get("part") not in ("vendor_dlkm", "system_dlkm"):
            continue
        imports = {n: int(c, 16) for n, c in m.get("imports", {}).items()}
        exports = list(m.get("exports") or [])
        with open(os.path.join(tmp, "refs", m["part"], key.split("@")[0] + ".ko"), "wb") as f:
            f.write(elf_module(imports, exports))
    loaded = set()
    for lst in abi.get("modules_load", {}).values():
        loaded.update(module_name(x) for x in lst)
    for f in os.listdir(wifi):
        if f.endswith(".ko"):
            loaded.add(module_name(f))
    write(os.path.join(tmp, "modules"), "".join(f"{n} 4096 0 - Live 0x0\n" for n in sorted(loaded)))
    stock = os.path.join(tmp, "stock")
    os.makedirs(stock)
    for f in ("qca_cld3_peach_v2.ko", "wonder.ko", "mac80211.ko"):
        if os.path.isfile(os.path.join(wifi, f)):
            os.symlink(os.path.join(wifi, f), os.path.join(stock, f))
    pci = os.path.join(tmp, "pci", "0000:01:00.0")
    os.makedirs(pci)
    write(os.path.join(pci, "vendor"), "0x17cb\n")
    write(os.path.join(pci, "device"), "0x110e\n")
    write(os.path.join(pci, "class"), "0x028000\n")
    base = os.path.join(tmp, "base")
    os.makedirs(base)
    for f in sorted(os.listdir(assets)):
        if f.endswith(".ko") or (f.startswith("pack-") and f.endswith(".env")):
            os.symlink(os.path.join(assets, f), os.path.join(base, f))
    os.symlink(awdld, os.path.join(base, "awdld"))
    model = meta["model"]
    build = meta["build"]
    props = {
        "ro.board.platform": "canoe",
        "ro.soc.model": "SM8850",
        "ro.product.model": model,
        "ro.build.display.id": f"{model}_{build}",
        "ro.build.fingerprint": f"OPLUS/{model}/{model}:16/{build}:user/release-keys",
    }
    write(os.path.join(tmp, "props"), "".join(f"{k}={v}\n" for k, v in props.items()))
    write(os.path.join(tmp, "uname"), meta["kernel_release"] + "\n")
    write(os.path.join(tmp, "boot_id"), "00000000-stock-check\n")
    bin_dir = os.path.join(tmp, "bin")
    os.makedirs(bin_dir)
    write(os.path.join(bin_dir, "getprop"),
          f"#!/bin/sh\nsed -n \"s|^$1=||p\" '{tmp}/props' | head -n 1\n", 0o755)
    write(os.path.join(bin_dir, "uname"), f"#!/bin/sh\ncat '{tmp}/uname'\n", 0o755)
    write(os.path.join(bin_dir, "id"), "#!/bin/sh\necho 0\n", 0o755)
    return meta


# Runs after `. awdl-stack.sh` in library mode: the preflight as `boot` runs it, then every
# candidate's own verdict (to tell "a matching version fits but another was taken").
BODY = r'''
preflight_check >/dev/null 2>&1
rc=$?
chosen=$PACK_ID tier=$PACK_TIER detail=$PREFLIGHT_DETAIL
autoload=no
[ -n "$chosen" ] && [ -f "$BASE/pack-$chosen.env" ] && pack_verified_for_model "$BASE/pack-$chosen.env" && autoload=yes
echo "RESULT|$rc|$chosen|$tier|$autoload|$FACTORY_DRV_VER|$detail"
for e in $(matching_packs); do
    id=$(basename "$e" .env); id=${id#pack-}
    t=compat; pack_names_model "$e" && t=named
    dv=$( PACK_DRIVER_VERSION=; . "$e"; printf '%s' "${PACK_DRIVER_VERSION:--}" )
    pack_modcheck "$e" >/dev/null 2>&1
    case $? in 0) v=ok ;; 1) v=fail ;; 3) v=noverdict ;; *) v=error ;; esac
    echo "CAND|$id|$t|$dv|$v"
done
'''


def run_build(build_dir, assets, awdld, shell):
    tmp = tempfile.mkdtemp(prefix="stockbuild-")
    try:
        meta = fixtures(build_dir, tmp, assets, awdld)
        env = dict(os.environ)
        env.update({
            "AWDL_STACK_LIB": "1",
            "BASE": os.path.join(tmp, "base"),
            "PROC_MODULES": os.path.join(tmp, "modules"),
            "PROC_KALLSYMS": os.path.join(tmp, "no-kallsyms"),
            "STOCK_KO_DIRS": os.path.join(tmp, "stock"),
            "MODCHECK_REF_DIRS": os.path.join(tmp, "refs", "vendor_dlkm") + " "
                                 + os.path.join(tmp, "refs", "system_dlkm"),
            "SYS_PCI": os.path.join(tmp, "pci"),
            "BOOT_ID_FILE": os.path.join(tmp, "boot_id"),
            "PATH": os.path.join(tmp, "bin") + os.pathsep + env.get("PATH", ""),
        })
        for k in ("PACK", "BOOT_AUTOLOAD"):
            env.pop(k, None)
        out = subprocess.run([shell, "-c", f". '{SCRIPT}'\n{BODY}"], env=env, capture_output=True,
                             text=True, timeout=600).stdout
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    result, cands = None, []
    for line in out.splitlines():
        parts = line.split("|")
        if parts[0] == "RESULT":
            result = parts[1:]
        elif parts[0] == "CAND":
            cands.append(parts[1:])
    return meta, result, cands


def kmi(release):
    m = re.match(r"^(\d+\.\d+)\.\d+-(android\d+-\d+)", release)
    return f"{m.group(1)}-{m.group(2)}" if m else release


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--builds", required=True, help="root of the stored factory builds")
    ap.add_argument("--assets", default=os.path.join(REPO, "android/app/build/kernelAssets/kernel"))
    ap.add_argument("--awdld", default=os.path.join(REPO, "target/release/awdld"))
    ap.add_argument("--sh", default=os.environ.get("TEST_SH", "sh"))
    ap.add_argument("--build", action="append", default=[])
    ap.add_argument("--markdown", action="store_true")
    a = ap.parse_args(argv)
    for path, what in ((a.assets, "staged assets (./gradlew stageKernelAssets)"),
                       (a.awdld, "a host awdld (cargo build --release -p opairdrop-awdl --bin awdld)")):
        if not os.path.exists(path):
            sys.exit(f"missing {what}: {path}")
    awdld = os.path.abspath(a.awdld)
    # A build still being written (`*.tmp`, or no meta.json yet) is not one yet.
    builds = sorted(d for d in os.listdir(a.builds)
                    if not d.startswith("_") and not d.endswith(".tmp")
                    and os.path.isfile(os.path.join(a.builds, d, "abi.json.gz"))
                    and os.path.isfile(os.path.join(a.builds, d, "meta.json")))
    if a.build:
        builds = [b for b in builds if b in a.build]
    rows, flagged = [], []
    for b in builds:
        meta, result, cands = run_build(os.path.join(a.builds, b), os.path.abspath(a.assets), awdld, a.sh)
        if result is None:
            rows.append((b, meta["model"], kmi(meta["kernel_release"]), meta.get("qcacld_version", "?"),
                         "yes" if meta.get("has_wonder") else "no", "SCRIPT ERROR", "", "", "", ""))
            flagged.append((b, "the script printed no result"))
            continue
        rc, chosen, tier, autoload, fdv, detail = result
        fits = [c for c in cands if c[3] == "ok"]
        cand_text = " ".join(f"{c[0]}:{c[1][0]}:{c[2]}:{c[3]}" for c in cands) or "none"
        note = ""
        if rc != "0":
            note = f"rc={rc} {detail}"
            flagged.append((b, note))
        else:
            chosen_dv = next((c[2] for c in cands if c[0] == chosen), "-")
            if fdv and chosen_dv != fdv and any(c[2] == fdv for c in fits):
                note = "a pack of the factory version fits, another was taken"
                flagged.append((b, note))
        rows.append((b, meta["model"], kmi(meta["kernel_release"]), fdv or meta.get("qcacld_version", "?"),
                     "yes" if meta.get("has_wonder") else "no",
                     chosen if rc == "0" else "—", tier if rc == "0" else "",
                     ("yes" if autoload == "yes" else "after manual install") if rc == "0" else "",
                     cand_text, note))
    head = ("build", "model", "kernel", "qcacld", "wonder", "pack", "tier", "boot autoload", "candidates", "note")
    if a.markdown:
        print("| " + " | ".join(head) + " |")
        print("|" + "---|" * len(head))
        for r in rows:
            print("| " + " | ".join(x.replace("|", "/") for x in r) + " |")
    else:
        for r in rows:
            print("\t".join(r))
    print(f"\n{len(rows)} builds, {len(flagged)} flagged", file=sys.stderr)
    for b, why in flagged:
        print(f"  {b}: {why}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
