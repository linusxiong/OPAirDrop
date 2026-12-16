//! `awdld modcheck`: whether our prebuilt modules will load on this phone, decided from
//! files before Wi-Fi is touched.
//!
//! # Why a pre-check
//!
//! Swapping drivers is destructive in a fixed order. The factory `qca_cld3_peach_v2` has
//! to be unloaded before ours can be inserted, and the kernel reads our module's imports
//! only inside `init_module`, so a module built for a different system build is refused
//! *after* Wi-Fi has gone down; the best the stack script can then do is put the factory
//! driver back. Both refusals seen in the field are decided by data already on the phone:
//!
//! * `Unknown symbol` — an old ROM whose `cnss2` predates
//!   `cnss_set_vendor_wonder_priv_data`. The name is not in the kernel at all.
//! * `disagrees about version of symbol` — a build where a vendor structure changed, and
//!   the symbol's modversion CRC changed with it.
//!
//! # Where the expected CRCs come from
//!
//! Not from a `Module.symvers`: the phone has none, and the one our modules were built
//! with describes the build they were built for, which is the very thing in question. The
//! evidence is the phone's own modules. A module the kernel accepted carries, in
//! `__versions` and the extended `__version_ext_*` pair, every CRC it was checked against,
//! so a *loaded* module's import table records what the running kernel and its loaded
//! providers export. That is why `--loaded` filters the reference files: a file that is
//! not loaded (an OTA leftover, a module for other hardware) proves nothing about this
//! boot, and one that disagreed with a loaded module would turn a real verdict into noise.
//!
//! Two references that disagree on a CRC make the name unusable rather than either value
//! right — the same name with two CRCs means one of the files was stale after all.
//!
//! # Missing versus unverified
//!
//! A name no reference imports is not evidence of anything: our driver calls a few
//! functions no factory module happens to. Only a complete symbol table can say a name is
//! absent, and `/proc/kallsyms` is complete only with `CONFIG_KALLSYMS_ALL`, recognised by
//! a data symbol (`jiffies`) that a functions-only table never lists. Without it the
//! report says `kallsyms=partial` and never says `missing`.
//!
//! # What it cannot see
//!
//! CRC agreement is what modversions checks and nothing more. Layout the CRC does not
//! cover, kCFI type hashes, GKI's protected exports and firmware support still decide at
//! `insmod`. A pass means the two refusals above will not happen, not that the load will
//! succeed.
//!
//! # Output
//!
//! One line per checked module and a summary, on stdout, for a shell script to `case` on:
//!
//! ```text
//!   MODCHECK qca_cld3_peach_v2.ko ok imports=615 verified=613 unverified=2 refs=34
//!   MODCHECK wonder.ko fail imports=97 differ=1 missing=0 first_differ=cfg80211_rx_mgmt_ext refs=34
//!   MODCHECK summary fail kallsyms=complete
//! ```
//!
//! Exit 0 when every module passes, 1 when one fails, 2 (with `MODCHECK error …` lines
//! and no summary) on a bad command line or a module of ours that cannot be read -- a
//! broken pack, which the script refuses. With no reference module found (`refs=0`) there
//! is no evidence either way: every import is unverified, the summary says `noverdict`
//! and the exit is 3, which the script treats as "cannot judge", not as a pass.
//!
//! `--list` adds, under each failing module's line, every symbol that failed rather than
//! only the first, one line per class, names sorted bytewise and joined by commas:
//!
//! ```text
//!   MODCHECK wonder.ko fail imports=97 differ=2 missing=1 first_differ=cfg80211_rx_mgmt_ext refs=34
//!   MODCHECK wonder.ko differ cfg80211_rx_mgmt_ext,ieee80211_rx_irqsafe
//!   MODCHECK wonder.ko missing cnss_set_vendor_wonder_priv_data
//! ```
//!
//! # `abidump`: the same evidence, written down
//!
//! A phone whose system no pack fits yet can still say what a pack would have to match.
//! `awdld abidump` reads the same references (`--loaded`, `--ref-dir`, `--kallsyms`) and,
//! for each name in `--names` files and in the imports of the modules given, prints what
//! the phone knows about it:
//!
//! ```text
//!   ABIDUMP 1 refs=34 kallsyms=complete names=3
//!   cfg80211_rx_mgmt_ext 8d1c9a47
//!   cnss_set_vendor_wonder_priv_data absent
//!   kfree conflict
//!   ABIDUMP end lines=3 crc32=0c1f2e3d
//! ```
//!
//! The status is the CRC every reference agrees on (8 hex digits); `conflict` when two
//! disagree; otherwise `present` when a reference exports the name or kallsyms lists it;
//! otherwise `absent` when kallsyms is complete, and `unknown` when it is not. That is
//! [`modcheck`'s](run) evidence without `--provides`, so a maintainer holding the table can
//! reach the same verdict for any pack offline (`tools/abi-check.py`), adding the pack's
//! own exports where `modcheck` would. Lines are sorted bytewise; the end line counts the
//! name lines and carries the IEEE CRC-32 of every byte before it, so a table that was cut
//! or edited on its way is recognised instead of being judged. Exit 0, or 2 with one
//! `ABIDUMP error …` line on a bad command line, an unreadable `--names` file, module or
//! `--loaded` list.

use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::ffi::{OsStr, OsString};
use std::fmt;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

const EXIT_OK: i32 = 0;
const EXIT_FAIL: i32 = 1;
const EXIT_ERROR: i32 = 2;
const EXIT_NO_VERDICT: i32 = 3;

const USAGE: &str = "usage: awdld modcheck [--loaded /proc/modules] [--kallsyms /proc/kallsyms] \
                     [--ref-dir DIR]... [--provides MODULE.ko]... [--list] MODULE.ko...";

const DUMP_USAGE: &str =
    "usage: awdld abidump [--loaded /proc/modules] [--kallsyms /proc/kallsyms] \
                          [--ref-dir DIR]... [--names FILE]... [--] [MODULE.ko]...";

/// The table format `abidump` writes; bumped when a line changes meaning.
const DUMP_VERSION: u32 = 1;
/// More names than every pack together imports by an order of magnitude.
const MAX_NAMES: usize = 20_000;
/// A `--names` file is a list of symbol names, not a kallsyms.
const MAX_NAMES_FILE: u64 = 4 << 20;

// The bounds. A vendor module directory holds ~400 files, the Wi-Fi driver is 20 MB, and
// the check runs as root on a phone just before Wi-Fi is cycled, so every read is a seek
// to a section this module needs and every loop has a ceiling.
const MAX_SECTIONS: usize = 4096;
const MAX_SECTION_BYTES: u64 = 8 << 20;
/// `KSYM_NAME_LEN`: the kernel cannot have a longer symbol, so a longer one is not real.
const MAX_NAME: usize = 512;
const MAX_DEPTH: usize = 6;
const MAX_FILES: usize = 3000;
/// `/proc/kallsyms` on these phones is 15–20 MB.
const MAX_TEXT_BYTES: u64 = 64 << 20;
/// `/proc/modules` lists every user of a module on its line, which is long for the few
/// every vendor module depends on.
const MAX_LINE: usize = 64 << 10;

const ELF_MAGIC: &[u8; 4] = b"\x7fELF";
const ET_REL: u16 = 1;
const EM_AARCH64: u16 = 183;
const SHDR_SIZE: usize = 64;
const SHT_NOBITS: u32 = 8;
/// `struct modversion_info`: a `u64` CRC and a 56-byte name.
const VERSION_RECORD: usize = 64;

/// Runs `awdld modcheck`, given the arguments after `modcheck`, writes the report to
/// `out` and returns the process exit code.
///
/// It reads files and nothing else: no socket, no radio, so the stack script can call it
/// while Wi-Fi is still the factory driver's.
pub fn run<I, S, W>(args: I, out: &mut W) -> i32
where
    I: IntoIterator<Item = S>,
    S: Into<OsString>,
    W: Write,
{
    let code = check(args.into_iter().map(Into::into), out);
    let _ = out.flush();
    code
}

/// Runs `awdld abidump`, given the arguments after `abidump`, writes the table to `out`
/// and returns the process exit code: 0, or 2 after one `ABIDUMP error …` line.
///
/// Read-only like [`run`]: it opens the reference modules, the module list and kallsyms,
/// and nothing else.
pub fn abidump<I, S, W>(args: I, out: &mut W) -> i32
where
    I: IntoIterator<Item = S>,
    S: Into<OsString>,
    W: Write,
{
    let code = dump(args.into_iter().map(Into::into), out);
    let _ = out.flush();
    code
}

fn check<W: Write>(args: impl Iterator<Item = OsString>, out: &mut W) -> i32 {
    let options = match Options::parse(args, Mode::Check) {
        Ok(options) => options,
        Err(why) => {
            let _ = writeln!(out, "MODCHECK error usage: {}", one_line(&why));
            eprintln!("{USAGE}");
            return EXIT_ERROR;
        }
    };

    // Ours first: if one of them cannot be read there is nothing to judge, and the
    // reference walk would be wasted.
    let mut errors = Vec::new();
    let mut checked = Vec::new();
    for path in &options.modules {
        match read_module_file(path) {
            Ok(module) => checked.push((path, module)),
            Err(fault) => errors.push(format!("{}: {fault}", token(&file_label(path)))),
        }
    }
    let mut exports = HashSet::new();
    for path in &options.provides {
        match read_module_file(path) {
            Ok(module) => exports.extend(module.exports),
            Err(fault) => errors.push(format!("{}: {fault}", token(&file_label(path)))),
        }
    }
    // Falling back to every file would trust exactly the stale ones `--loaded` is there
    // to exclude, so an unreadable list is no verdict rather than a weaker one.
    let loaded = match options.loaded.as_deref().map(read_loaded).transpose() {
        Ok(loaded) => loaded,
        Err(err) => {
            errors.push(format!("cannot read --loaded: {err}"));
            None
        }
    };
    if !errors.is_empty() {
        for error in errors {
            let _ = writeln!(out, "MODCHECK error {}", one_line(&error));
        }
        return EXIT_ERROR;
    }

    let references = References::gather(&options.ref_dirs, loaded.as_ref());
    exports.extend(references.exports);
    let mut evidence = Evidence {
        crcs: references.crcs,
        exports,
        listed: None,
        refs: references.modules,
    };

    let mut kallsyms = Kallsyms::None;
    if let Some(path) = &options.kallsyms {
        // Only the names nothing else accounts for are looked up, so the table is
        // streamed rather than held: it is the largest thing this command reads.
        let wanted: HashSet<&[u8]> = checked
            .iter()
            .flat_map(|(_, module)| module.imports.keys())
            .filter(|name| !evidence.crcs.contains_key(*name) && !evidence.exports.contains(*name))
            .map(Vec::as_slice)
            .collect();
        match scan_kallsyms(path, &wanted) {
            Ok((status, found)) => {
                kallsyms = status;
                if status == Kallsyms::Complete {
                    evidence.listed = Some(found);
                }
            }
            Err(err) => eprintln!("awdld modcheck: cannot read {}: {err}", path.display()),
        }
    }

    let mut passed = true;
    for (path, module) in &checked {
        let tally = Tally::of(module, &evidence);
        passed &= tally.passes();
        let label = token(&file_label(path));
        let _ = writeln!(out, "{}", tally.line(&label, evidence.refs));
        if options.list {
            for line in tally.list_lines(&label) {
                let _ = writeln!(out, "{line}");
            }
        }
    }
    let no_evidence = evidence.refs == 0;
    let verdict = if no_evidence {
        "noverdict"
    } else if passed {
        "ok"
    } else {
        "fail"
    };
    let _ = writeln!(
        out,
        "MODCHECK summary {verdict} kallsyms={}",
        kallsyms.label()
    );
    if no_evidence {
        EXIT_NO_VERDICT
    } else if passed {
        EXIT_OK
    } else {
        EXIT_FAIL
    }
}

fn dump<W: Write>(args: impl Iterator<Item = OsString>, out: &mut W) -> i32 {
    let options = match Options::parse(args, Mode::Dump) {
        Ok(options) => options,
        Err(why) => {
            let _ = writeln!(out, "ABIDUMP error usage: {}", one_line(&why));
            eprintln!("{DUMP_USAGE}");
            return EXIT_ERROR;
        }
    };

    let mut errors = Vec::new();
    let mut names = BTreeSet::new();
    for path in &options.names {
        if let Err(err) = read_names(path, &mut names) {
            errors.push(format!(
                "cannot read --names {}: {err}",
                token(&file_label(path))
            ));
        }
    }
    for path in &options.modules {
        match read_module_file(path) {
            Ok(module) => names.extend(module.imports.into_keys()),
            Err(fault) => errors.push(format!("{}: {fault}", token(&file_label(path)))),
        }
    }
    if names.len() > MAX_NAMES {
        errors.push(format!("more than {MAX_NAMES} names"));
    }
    let loaded = match options.loaded.as_deref().map(read_loaded).transpose() {
        Ok(loaded) => loaded,
        Err(err) => {
            errors.push(format!("cannot read --loaded: {err}"));
            None
        }
    };
    if !errors.is_empty() {
        // One line, so that a caller reading the first line gets the whole reason.
        let _ = writeln!(out, "ABIDUMP error {}", one_line(&errors.join("; ")));
        return EXIT_ERROR;
    }

    let references = References::gather(&options.ref_dirs, loaded.as_ref());
    let mut kallsyms = Kallsyms::None;
    let mut listed = HashSet::new();
    if let Some(path) = &options.kallsyms {
        let wanted: HashSet<&[u8]> = names
            .iter()
            .filter(|name| {
                !references.crcs.contains_key(*name) && !references.exports.contains(*name)
            })
            .map(Vec::as_slice)
            .collect();
        match scan_kallsyms(path, &wanted) {
            Ok((status, found)) => {
                kallsyms = status;
                // A partial table still proves that what it lists exists; only its
                // silence means nothing.
                listed = found;
            }
            Err(err) => eprintln!("awdld abidump: cannot read {}: {err}", path.display()),
        }
    }

    let mut text = format!(
        "ABIDUMP {DUMP_VERSION} refs={} kallsyms={} names={}\n",
        references.modules,
        kallsyms.label(),
        names.len()
    );
    for name in &names {
        let status = match references.crcs.get(name) {
            Some(Some(crc)) => format!("{crc:08x}"),
            Some(None) => "conflict".into(),
            None if references.exports.contains(name) || listed.contains(name) => "present".into(),
            None if kallsyms == Kallsyms::Complete => "absent".into(),
            None => "unknown".into(),
        };
        text.push_str(&token(name));
        text.push(' ');
        text.push_str(&status);
        text.push('\n');
    }
    let _ = writeln!(
        out,
        "{text}ABIDUMP end lines={} crc32={:08x}",
        names.len(),
        crc32(text.as_bytes())
    );
    EXIT_OK
}

/// The names in one `--names` file: one per line, `#` lines and blanks skipped, and a line
/// that cannot be a symbol name (whitespace inside, a control character, too long) dropped
/// rather than reported under a name it does not have.
fn read_names(path: &Path, names: &mut BTreeSet<Vec<u8>>) -> io::Result<()> {
    let mut raw = Vec::new();
    File::open(path)?
        .take(MAX_NAMES_FILE + 1)
        .read_to_end(&mut raw)?;
    if raw.len() as u64 > MAX_NAMES_FILE {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "file too large"));
    }
    for line in raw.split(|&b| b == b'\n') {
        let name = trim_ascii(line);
        if name.is_empty()
            || name.starts_with(b"#")
            || name.len() > MAX_NAME
            || name
                .iter()
                .any(|b| b.is_ascii_whitespace() || b.is_ascii_control())
        {
            continue;
        }
        names.insert(name.to_vec());
        if names.len() > MAX_NAMES {
            break;
        }
    }
    Ok(())
}

/// `<[u8]>::trim_ascii`, which is newer than this crate's minimum Rust.
fn trim_ascii(mut bytes: &[u8]) -> &[u8] {
    while let [first, rest @ ..] = bytes {
        if !first.is_ascii_whitespace() {
            break;
        }
        bytes = rest;
    }
    while let [rest @ .., last] = bytes {
        if !last.is_ascii_whitespace() {
            break;
        }
        bytes = rest;
    }
    bytes
}

/// IEEE CRC-32 (reflected, polynomial 0xEDB88320), as zlib and Python's `zlib.crc32`
/// compute it. A table this size is checked once per report, so a bitwise loop will do.
fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = !0u32;
    for &byte in bytes {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Mode {
    Check,
    Dump,
}

#[derive(Debug, Default)]
struct Options {
    loaded: Option<PathBuf>,
    kallsyms: Option<PathBuf>,
    ref_dirs: Vec<PathBuf>,
    provides: Vec<PathBuf>,
    names: Vec<PathBuf>,
    list: bool,
    modules: Vec<PathBuf>,
}

impl Options {
    fn parse(mut args: impl Iterator<Item = OsString>, mode: Mode) -> Result<Options, String> {
        let mut options = Options::default();
        let mut files_only = false;
        while let Some(arg) = args.next() {
            if files_only {
                options.modules.push(arg.into());
                continue;
            }
            let flag = arg.to_str().unwrap_or("");
            let mut value = || {
                args.next()
                    .map(PathBuf::from)
                    .ok_or_else(|| format!("{flag} needs a value"))
            };
            match (flag, mode) {
                ("--loaded", _) => set_once(&mut options.loaded, value()?, flag)?,
                ("--kallsyms", _) => set_once(&mut options.kallsyms, value()?, flag)?,
                ("--ref-dir", _) => options.ref_dirs.push(value()?),
                ("--provides", Mode::Check) => options.provides.push(value()?),
                ("--list", Mode::Check) => options.list = true,
                ("--names", Mode::Dump) => options.names.push(value()?),
                ("--", _) => files_only = true,
                _ if flag.starts_with('-') && flag.len() > 1 => {
                    return Err(format!("unknown option {flag}"))
                }
                _ => options.modules.push(arg.into()),
            }
        }
        match mode {
            Mode::Check if options.modules.is_empty() => Err("no module to check".into()),
            Mode::Dump if options.modules.is_empty() && options.names.is_empty() => {
                Err("no --names file and no module to take names from".into())
            }
            _ => Ok(options),
        }
    }
}

fn set_once(slot: &mut Option<PathBuf>, value: PathBuf, flag: &str) -> Result<(), String> {
    if slot.replace(value).is_some() {
        return Err(format!("{flag} given twice"));
    }
    Ok(())
}

/// What one module file says about the symbols it needs and the ones it brings.
#[derive(Debug, Default, PartialEq, Eq)]
struct ModuleAbi {
    /// Every import with the CRC it was built against. Sorted, so that "first" in a
    /// report means the same symbol on every run.
    imports: BTreeMap<Vec<u8>, u32>,
    exports: Vec<Vec<u8>>,
}

/// Why a file could not be read as a module.
#[derive(Debug, PartialEq, Eq)]
enum Fault {
    NotElf,
    Truncated,
    Invalid(String),
    Io(String),
}

impl fmt::Display for Fault {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Fault::NotElf => f.write_str("not an ELF file"),
            Fault::Truncated => f.write_str("truncated"),
            Fault::Invalid(why) | Fault::Io(why) => f.write_str(why),
        }
    }
}

impl From<io::Error> for Fault {
    fn from(err: io::Error) -> Self {
        // A section that ends past the file is caught before reading; this is the file
        // shrinking underneath us, which means the same thing.
        if err.kind() == io::ErrorKind::UnexpectedEof {
            Fault::Truncated
        } else {
            Fault::Io(err.to_string())
        }
    }
}

fn invalid(why: impl Into<String>) -> Fault {
    Fault::Invalid(why.into())
}

struct Section {
    name: u32,
    kind: u32,
    offset: u64,
    size: u64,
}

fn read_module_file(path: &Path) -> Result<ModuleAbi, Fault> {
    read_module(&mut File::open(path)?)
}

/// Reads the import and export tables of an ELF64 little-endian AArch64 relocatable
/// object, touching only its header, section table, section names and those tables.
fn read_module<R: Read + Seek>(file: &mut R) -> Result<ModuleAbi, Fault> {
    let len = file.seek(SeekFrom::End(0))?;
    let head = read_at(file, 0, len.min(64) as usize)?;
    if head.len() < ELF_MAGIC.len() || head[..ELF_MAGIC.len()] != ELF_MAGIC[..] {
        return Err(Fault::NotElf);
    }
    if head.len() < 64 {
        return Err(Fault::Truncated);
    }
    if head[4] != 2 || head[5] != 1 {
        return Err(invalid("not little-endian ELF64"));
    }
    if le16(&head, 16) != ET_REL || le16(&head, 18) != EM_AARCH64 {
        return Err(invalid("not an AArch64 relocatable object"));
    }
    let table_offset = le64(&head, 0x28);
    let entry_size = le16(&head, 0x3a) as usize;
    let count = le16(&head, 0x3c) as usize;
    let names_index = le16(&head, 0x3e) as usize;
    if entry_size != SHDR_SIZE {
        return Err(invalid("unexpected section header size"));
    }
    // Zero also stands for "more than 65279, see section 0": far past the bound anyway.
    if count == 0 || count > MAX_SECTIONS {
        return Err(invalid("unsupported section count"));
    }
    if names_index == 0 || names_index >= count {
        return Err(invalid("bad section name table index"));
    }
    let table_len = count * SHDR_SIZE;
    within(table_offset, table_len as u64, len)?;
    let table = read_at(file, table_offset, table_len)?;
    let sections: Vec<Section> = table
        .chunks_exact(SHDR_SIZE)
        .map(|h| Section {
            name: le32(h, 0),
            kind: le32(h, 4),
            offset: le64(h, 24),
            size: le64(h, 32),
        })
        .collect();

    let names = payload(file, &sections[names_index], len)?;
    let find = |wanted: &[u8]| {
        sections
            .iter()
            .find(|s| c_string(&names, s.name as usize) == Some(wanted))
    };
    let mut read = |wanted: &[u8]| find(wanted).map(|s| payload(file, s, len)).transpose();

    let mut module = ModuleAbi::default();
    if let Some(raw) = read(b"__versions")? {
        basic_versions(&raw, &mut module.imports)?;
    }
    match (read(b"__version_ext_crcs")?, read(b"__version_ext_names")?) {
        (Some(crcs), Some(names)) => extended_versions(&crcs, &names, &mut module.imports)?,
        (None, None) => {}
        _ => return Err(invalid("only one of the extended modversion sections")),
    }
    if let Some(raw) = read(b"__ksymtab_strings")? {
        // It also holds each export's namespace, usually empty. A namespace taken for a
        // symbol only adds a name nobody imports.
        module.exports = raw
            .split(|&b| b == 0)
            .filter(|name| !name.is_empty() && name.len() <= MAX_NAME)
            .map(<[u8]>::to_vec)
            .collect();
    }
    Ok(module)
}

/// `__versions`: one record per import whose name fits 55 bytes.
fn basic_versions(raw: &[u8], imports: &mut BTreeMap<Vec<u8>, u32>) -> Result<(), Fault> {
    if raw.len() % VERSION_RECORD != 0 {
        return Err(invalid("__versions is not a whole number of records"));
    }
    for record in raw.chunks_exact(VERSION_RECORD) {
        let field = &record[8..];
        let end = field
            .iter()
            .position(|&b| b == 0)
            .ok_or_else(|| invalid("unterminated name in __versions"))?;
        if end > 0 {
            import(imports, &field[..end], le64(record, 0) as u32)?;
        }
    }
    Ok(())
}

/// `__version_ext_crcs` and `__version_ext_names`: every import, the names in CRC order.
/// The CRC count leads, as in the kernel's own reader; names after the last one may only
/// be padding.
fn extended_versions(
    crcs: &[u8],
    names: &[u8],
    imports: &mut BTreeMap<Vec<u8>, u32>,
) -> Result<(), Fault> {
    if crcs.len() % 4 != 0 {
        return Err(invalid("__version_ext_crcs is not a whole number of CRCs"));
    }
    let mut rest = names;
    for crc in crcs.chunks_exact(4) {
        let end = rest
            .iter()
            .position(|&b| b == 0)
            .ok_or_else(|| invalid("fewer extended version names than CRCs"))?;
        let name = &rest[..end];
        if name.is_empty() || name.len() > MAX_NAME {
            return Err(invalid("bad extended version name"));
        }
        import(imports, name, le32(crc, 0))?;
        rest = &rest[end + 1..];
    }
    if rest.iter().any(|&b| b != 0) {
        return Err(invalid("more extended version names than CRCs"));
    }
    Ok(())
}

/// Adds one import. The basic and extended tables overlap on purpose; the same name with
/// two CRCs in one file is a file we cannot say anything true about.
fn import(imports: &mut BTreeMap<Vec<u8>, u32>, name: &[u8], crc: u32) -> Result<(), Fault> {
    match imports.get(name) {
        Some(&known) if known != crc => Err(invalid(format!(
            "two CRCs for {} in one module",
            token(name)
        ))),
        Some(_) => Ok(()),
        None => {
            imports.insert(name.to_vec(), crc);
            Ok(())
        }
    }
}

fn payload<R: Read + Seek>(file: &mut R, section: &Section, len: u64) -> Result<Vec<u8>, Fault> {
    if section.kind == SHT_NOBITS {
        return Ok(Vec::new());
    }
    if section.size > MAX_SECTION_BYTES {
        return Err(invalid("section too large"));
    }
    within(section.offset, section.size, len)?;
    read_at(file, section.offset, section.size as usize)
}

fn within(offset: u64, size: u64, len: u64) -> Result<(), Fault> {
    match offset.checked_add(size) {
        Some(end) if end <= len => Ok(()),
        _ => Err(Fault::Truncated),
    }
}

fn read_at<R: Read + Seek>(file: &mut R, offset: u64, size: usize) -> Result<Vec<u8>, Fault> {
    file.seek(SeekFrom::Start(offset))?;
    let mut buf = vec![0; size];
    file.read_exact(&mut buf)?;
    Ok(buf)
}

/// The NUL-terminated name at `offset`, or `None` for one that runs off the table or past
/// [`MAX_NAME`] — which no section this reads is called.
fn c_string(table: &[u8], offset: usize) -> Option<&[u8]> {
    let tail = table.get(offset..)?;
    let tail = &tail[..tail.len().min(MAX_NAME + 1)];
    let end = tail.iter().position(|&b| b == 0)?;
    Some(&tail[..end])
}

fn le16(b: &[u8], at: usize) -> u16 {
    u16::from_le_bytes([b[at], b[at + 1]])
}

fn le32(b: &[u8], at: usize) -> u32 {
    let mut bytes = [0; 4];
    bytes.copy_from_slice(&b[at..at + 4]);
    u32::from_le_bytes(bytes)
}

fn le64(b: &[u8], at: usize) -> u64 {
    let mut bytes = [0; 8];
    bytes.copy_from_slice(&b[at..at + 8]);
    u64::from_le_bytes(bytes)
}

/// What the phone's own modules say.
#[derive(Debug, Default)]
struct References {
    /// Each import name to the CRC every reference agrees on; `None` where two disagree.
    crcs: HashMap<Vec<u8>, Option<u32>>,
    exports: HashSet<Vec<u8>>,
    modules: usize,
}

impl References {
    /// Reads the reference modules under `dirs`, only the loaded ones when `loaded` is
    /// known. A file that does not parse is someone else's problem, not a verdict.
    fn gather(dirs: &[PathBuf], loaded: Option<&HashSet<String>>) -> References {
        let mut references = References::default();
        let mut seen = HashSet::new();
        for (name, path) in find_modules(dirs) {
            if loaded.is_some_and(|loaded| !loaded.contains(&name)) {
                continue;
            }
            let Ok(mut file) = File::open(&path) else {
                continue;
            };
            // The same file reached twice (a symlinked `.ko`) would count as two
            // references agreeing with each other.
            match file.metadata().ok().and_then(|meta| identity(&path, &meta)) {
                Some(id) if !seen.insert(id) => continue,
                _ => {}
            }
            let Ok(module) = read_module(&mut file) else {
                continue;
            };
            references.modules += 1;
            for (symbol, crc) in module.imports {
                references
                    .crcs
                    .entry(symbol)
                    .and_modify(|known| {
                        if *known != Some(crc) {
                            *known = None;
                        }
                    })
                    .or_insert(Some(crc));
            }
            references.exports.extend(module.exports);
        }
        references
    }
}

/// The `.ko` files under `dirs` with the name the kernel knows each by. Directories are
/// visited once each, which both stops symlink loops and keeps `/vendor/lib/modules`
/// from counting twice where it is a link to `/vendor_dlkm`.
fn find_modules(dirs: &[PathBuf]) -> Vec<(String, PathBuf)> {
    let mut found = Vec::new();
    let mut seen = HashSet::new();
    for dir in dirs {
        walk(dir, 0, &mut seen, &mut found);
    }
    found
}

fn walk(
    dir: &Path,
    depth: usize,
    seen: &mut HashSet<Identity>,
    found: &mut Vec<(String, PathBuf)>,
) {
    if depth > MAX_DEPTH || found.len() >= MAX_FILES {
        return;
    }
    let Ok(meta) = fs::metadata(dir) else { return };
    match identity(dir, &meta) {
        Some(id) if meta.is_dir() && seen.insert(id) => {}
        _ => return,
    }
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let mut entries: Vec<_> = entries.flatten().collect();
    // Only so that the file cap, if ever reached, cuts in the same place every run.
    entries.sort_by_key(|entry| entry.file_name());
    for entry in entries {
        if found.len() >= MAX_FILES {
            return;
        }
        let path = entry.path();
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        let is_dir = if kind.is_symlink() {
            fs::metadata(&path).is_ok_and(|meta| meta.is_dir())
        } else {
            kind.is_dir()
        };
        if is_dir {
            walk(&path, depth + 1, seen, found);
        } else if path.extension() == Some(OsStr::new("ko")) {
            if let Some(name) = module_name(&path) {
                found.push((name, path));
            }
        }
    }
}

/// `qca_cld3_peach_v2.ko` → `qca_cld3_peach_v2`, `altmode-glink.ko` → `altmode_glink`:
/// how `/proc/modules` spells the module a file holds.
fn module_name(path: &Path) -> Option<String> {
    Some(path.file_stem()?.to_str()?.replace('-', "_"))
}

#[cfg(unix)]
type Identity = (u64, u64);

#[cfg(unix)]
fn identity(_: &Path, meta: &fs::Metadata) -> Option<Identity> {
    use std::os::unix::fs::MetadataExt;
    Some((meta.dev(), meta.ino()))
}

#[cfg(not(unix))]
type Identity = PathBuf;

#[cfg(not(unix))]
fn identity(path: &Path, _: &fs::Metadata) -> Option<Identity> {
    fs::canonicalize(path).ok()
}

/// The module names in `/proc/modules`, the first field of each line.
fn read_loaded(path: &Path) -> io::Result<HashSet<String>> {
    let mut names = HashSet::new();
    for_each_line(File::open(path)?, |line| {
        if let Some(name) = fields(line).next() {
            names.insert(String::from_utf8_lossy(name).replace('-', "_"));
        }
        true
    })?;
    Ok(names)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Kallsyms {
    None,
    Partial,
    Complete,
}

impl Kallsyms {
    fn label(self) -> &'static str {
        match self {
            Kallsyms::None => "none",
            Kallsyms::Partial => "partial",
            Kallsyms::Complete => "complete",
        }
    }
}

/// Which of `wanted` the symbol table lists, and whether the table can be trusted to list
/// everything. Stops early once both questions are answered, which on a compatible phone
/// is before the module symbols that make up most of the file.
fn scan_kallsyms(path: &Path, wanted: &HashSet<&[u8]>) -> io::Result<(Kallsyms, HashSet<Vec<u8>>)> {
    let mut found = HashSet::new();
    let mut complete = false;
    let end = for_each_line(File::open(path)?, |line| {
        // `<addr> <type> <name>[\t[<module>]]`
        let Some(name) = fields(line).nth(2) else {
            return true;
        };
        let name = kallsyms_name(name);
        if name == b"jiffies" {
            complete = true;
        }
        if wanted.contains(name) && !found.contains(name) {
            found.insert(name.to_vec());
        }
        !(complete && found.len() == wanted.len())
    })?;
    // A table cut at the byte cap may have lost names from its end; that is a partial one.
    let status = if complete && end != LineEnd::Capped {
        Kallsyms::Complete
    } else {
        Kallsyms::Partial
    };
    Ok((status, found))
}

/// The C name behind a kallsyms entry. Clang's LTO renames promoted statics
/// `foo.llvm.<hash>`, and the old CFI scheme listed a `foo.cfi_jt` jump-table entry
/// beside each function; a module imports neither spelling.
fn kallsyms_name(name: &[u8]) -> &[u8] {
    let name = name.strip_suffix(b".cfi_jt").unwrap_or(name);
    const LLVM: &[u8] = b".llvm.";
    if let Some(at) = name.windows(LLVM.len()).rposition(|w| w == LLVM) {
        let hash = &name[at + LLVM.len()..];
        if !hash.is_empty() && hash.iter().all(u8::is_ascii_hexdigit) {
            return &name[..at];
        }
    }
    name
}

#[derive(Debug, PartialEq, Eq)]
enum LineEnd {
    Eof,
    Stopped,
    Capped,
}

/// Feeds `each` the lines of a text file until it returns `false`, the file ends, or
/// [`MAX_TEXT_BYTES`] have been read. Over-long lines are skipped, not cut: a cut name
/// would be a different name.
fn for_each_line<R: Read>(source: R, mut each: impl FnMut(&[u8]) -> bool) -> io::Result<LineEnd> {
    let mut reader = BufReader::with_capacity(64 << 10, source.take(MAX_TEXT_BYTES));
    let mut line = Vec::new();
    let mut total = 0u64;
    loop {
        line.clear();
        let n = reader.read_until(b'\n', &mut line)?;
        if n == 0 {
            return Ok(LineEnd::Eof);
        }
        total += n as u64;
        let ended = line.last() == Some(&b'\n');
        if !ended && total >= MAX_TEXT_BYTES {
            return Ok(LineEnd::Capped);
        }
        let text = if ended {
            &line[..line.len() - 1]
        } else {
            &line[..]
        };
        if text.len() <= MAX_LINE && !each(text) {
            return Ok(LineEnd::Stopped);
        }
        if total >= MAX_TEXT_BYTES {
            return Ok(LineEnd::Capped);
        }
    }
}

fn fields(line: &[u8]) -> impl Iterator<Item = &[u8]> {
    line.split(|&b| b == b' ' || b == b'\t')
        .filter(|field| !field.is_empty())
}

/// Everything a verdict is drawn from.
struct Evidence {
    crcs: HashMap<Vec<u8>, Option<u32>>,
    /// What the references and `--provides` modules export.
    exports: HashSet<Vec<u8>>,
    /// The asked-about names a *complete* kallsyms lists; `None` when there is no
    /// complete table to ask.
    listed: Option<HashSet<Vec<u8>>>,
    refs: usize,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Class {
    Verified,
    Differ,
    Missing,
    Unverified,
}

impl Evidence {
    fn classify(&self, name: &[u8], crc: u32) -> Class {
        // With nothing read from the phone there is no ground to refuse on.
        if self.refs == 0 {
            return Class::Unverified;
        }
        match self.crcs.get(name) {
            Some(Some(expected)) if *expected == crc => Class::Verified,
            Some(Some(_)) => Class::Differ,
            Some(None) => Class::Unverified,
            None => match &self.listed {
                Some(listed) if !self.exports.contains(name) && !listed.contains(name) => {
                    Class::Missing
                }
                _ => Class::Unverified,
            },
        }
    }
}

#[derive(Debug, Default, PartialEq, Eq)]
struct Tally {
    imports: usize,
    verified: usize,
    unverified: usize,
    /// The imports whose CRC the phone disagrees with, in name order.
    differ: Vec<Vec<u8>>,
    /// The imports nothing on the phone provides, in name order.
    missing: Vec<Vec<u8>>,
}

impl Tally {
    fn of(module: &ModuleAbi, evidence: &Evidence) -> Tally {
        let mut tally = Tally {
            imports: module.imports.len(),
            ..Tally::default()
        };
        for (name, &crc) in &module.imports {
            match evidence.classify(name, crc) {
                Class::Verified => tally.verified += 1,
                Class::Unverified => tally.unverified += 1,
                Class::Differ => tally.differ.push(name.clone()),
                Class::Missing => tally.missing.push(name.clone()),
            }
        }
        tally
    }

    fn passes(&self) -> bool {
        self.differ.is_empty() && self.missing.is_empty()
    }

    fn line(&self, file: &str, refs: usize) -> String {
        if self.passes() {
            return format!(
                "MODCHECK {file} ok imports={} verified={} unverified={} refs={refs}",
                self.imports, self.verified, self.unverified
            );
        }
        let mut line = format!(
            "MODCHECK {file} fail imports={} differ={} missing={}",
            self.imports,
            self.differ.len(),
            self.missing.len()
        );
        if let Some(name) = self.differ.first() {
            line.push_str(&format!(" first_differ={}", token(name)));
        }
        if let Some(name) = self.missing.first() {
            line.push_str(&format!(" first_missing={}", token(name)));
        }
        line.push_str(&format!(" refs={refs}"));
        line
    }

    /// `--list`: every failed name of a failing module, one line per class.
    fn list_lines(&self, file: &str) -> Vec<String> {
        let mut lines = Vec::new();
        for (class, names) in [("differ", &self.differ), ("missing", &self.missing)] {
            if !names.is_empty() {
                let joined: Vec<String> = names.iter().map(|name| token(name)).collect();
                lines.push(format!("MODCHECK {file} {class} {}", joined.join(",")));
            }
        }
        lines
    }
}

fn file_label(path: &Path) -> Vec<u8> {
    let name = path.file_name().unwrap_or(path.as_os_str());
    name.to_string_lossy().into_owned().into_bytes()
}

/// One whitespace-free field of a report line, whatever bytes a file put there.
fn token(bytes: &[u8]) -> String {
    String::from_utf8_lossy(bytes)
        .chars()
        .map(|c| {
            if c.is_whitespace() || c.is_control() {
                '?'
            } else {
                c
            }
        })
        .collect()
}

/// A reason, kept to the one line the script reads.
fn one_line(text: &str) -> String {
    text.chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    /// A relocatable AArch64 ELF64 holding `sections`, laid out as header, payloads,
    /// section names, section table — the order `ld -r` uses, which is what puts the table
    /// last and makes a cut file lose it first.
    fn elf(sections: &[(&str, Vec<u8>)]) -> Vec<u8> {
        let mut out = vec![0u8; 64];
        let mut names = vec![0u8];
        let mut headers = vec![[0u8; SHDR_SIZE]];
        for (name, data) in sections {
            while out.len() % 8 != 0 {
                out.push(0);
            }
            headers.push(shdr(names.len(), 1, out.len(), data.len()));
            names.extend_from_slice(name.as_bytes());
            names.push(0);
            out.extend_from_slice(data);
        }
        headers.push(shdr(names.len(), 3, out.len(), names.len() + 10));
        names.extend_from_slice(b".shstrtab\0");
        out.extend_from_slice(&names);
        while out.len() % 8 != 0 {
            out.push(0);
        }
        let table = out.len();
        for header in &headers {
            out.extend_from_slice(header);
        }
        out[..4].copy_from_slice(ELF_MAGIC);
        out[4] = 2;
        out[5] = 1;
        out[6] = 1;
        out[16..18].copy_from_slice(&ET_REL.to_le_bytes());
        out[18..20].copy_from_slice(&EM_AARCH64.to_le_bytes());
        out[20..24].copy_from_slice(&1u32.to_le_bytes());
        out[0x28..0x30].copy_from_slice(&(table as u64).to_le_bytes());
        out[0x34..0x36].copy_from_slice(&64u16.to_le_bytes());
        out[0x3a..0x3c].copy_from_slice(&(SHDR_SIZE as u16).to_le_bytes());
        out[0x3c..0x3e].copy_from_slice(&(headers.len() as u16).to_le_bytes());
        out[0x3e..0x40].copy_from_slice(&(headers.len() as u16 - 1).to_le_bytes());
        out
    }

    fn shdr(name: usize, kind: u32, offset: usize, size: usize) -> [u8; SHDR_SIZE] {
        let mut h = [0u8; SHDR_SIZE];
        h[0..4].copy_from_slice(&(name as u32).to_le_bytes());
        h[4..8].copy_from_slice(&kind.to_le_bytes());
        h[24..32].copy_from_slice(&(offset as u64).to_le_bytes());
        h[32..40].copy_from_slice(&(size as u64).to_le_bytes());
        h
    }

    fn basic(entries: &[(&str, u64)]) -> Vec<u8> {
        let mut out = Vec::new();
        for (name, crc) in entries {
            let mut record = [0u8; VERSION_RECORD];
            record[..8].copy_from_slice(&crc.to_le_bytes());
            record[8..8 + name.len()].copy_from_slice(name.as_bytes());
            out.extend_from_slice(&record);
        }
        out
    }

    fn extended(entries: &[(&str, u32)]) -> (Vec<u8>, Vec<u8>) {
        let mut crcs = Vec::new();
        let mut names = Vec::new();
        for (name, crc) in entries {
            crcs.extend_from_slice(&crc.to_le_bytes());
            names.extend_from_slice(name.as_bytes());
            names.push(0);
        }
        (crcs, names)
    }

    fn strings(names: &[&str]) -> Vec<u8> {
        let mut out = Vec::new();
        for name in names {
            out.extend_from_slice(name.as_bytes());
            out.push(0);
        }
        out
    }

    /// A module as modpost writes one on these kernels: every import in the extended
    /// pair, the names short enough for a 56-byte slot in `__versions` as well.
    fn module(imports: &[(&str, u32)], exports: &[&str]) -> Vec<u8> {
        let short: Vec<(&str, u64)> = imports
            .iter()
            .filter(|(name, _)| name.len() < 56)
            .map(|&(name, crc)| (name, u64::from(crc)))
            .collect();
        let (crcs, names) = extended(imports);
        let mut sections = vec![
            (".text", vec![0xd5; 16]),
            ("__versions", basic(&short)),
            ("__version_ext_crcs", crcs),
            ("__version_ext_names", names),
        ];
        if !exports.is_empty() {
            sections.push(("__ksymtab_strings", strings(exports)));
        }
        elf(&sections)
    }

    fn parse(bytes: &[u8]) -> Result<ModuleAbi, Fault> {
        read_module(&mut Cursor::new(bytes))
    }

    struct Scratch(PathBuf);

    impl Scratch {
        fn new(test: &str) -> Scratch {
            let dir = std::env::temp_dir()
                .join(format!("opairdrop-modcheck-{}-{test}", std::process::id()));
            let _ = fs::remove_dir_all(&dir);
            fs::create_dir_all(&dir).unwrap();
            Scratch(dir)
        }

        fn write(&self, relative: &str, bytes: &[u8]) -> String {
            let path = self.0.join(relative);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(&path, bytes).unwrap();
            path.to_str().unwrap().to_owned()
        }

        fn dir(&self, relative: &str) -> String {
            let path = self.0.join(relative);
            fs::create_dir_all(&path).unwrap();
            path.to_str().unwrap().to_owned()
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn modcheck(args: &[&str]) -> (i32, Vec<String>) {
        let mut out = Vec::new();
        let code = run(args, &mut out);
        let text = String::from_utf8(out).unwrap();
        (code, text.lines().map(str::to_owned).collect())
    }

    /// A kallsyms with `jiffies`, and so with data symbols, plus `extra`.
    fn full_kallsyms(extra: &[&str]) -> Vec<u8> {
        let mut text = String::from(
            "ffffffc008000000 T _text\nffffffc009a00000 D jiffies\nffffffc008100000 T kfree\n",
        );
        for name in extra {
            text.push_str(&format!("ffffffc008200000 T {name}\n"));
        }
        text.into_bytes()
    }

    #[test]
    fn merges_basic_and_extended_versions() {
        let long = "a_symbol_name_far_too_long_for_the_fifty_six_byte_basic_slot";
        let (crcs, names) = extended(&[("kfree", 0x11), (long, 0x33)]);
        let bytes = elf(&[
            (
                "__versions",
                basic(&[("kfree", 0xdead_beef_0000_0011), ("kmalloc", 0x22)]),
            ),
            ("__version_ext_crcs", crcs),
            ("__version_ext_names", names),
            (
                "__ksymtab_strings",
                strings(&["wonder_hook", "", "wonder_ns"]),
            ),
        ]);
        let module = parse(&bytes).unwrap();
        let imports: Vec<(&[u8], u32)> = module
            .imports
            .iter()
            .map(|(n, &c)| (n.as_slice(), c))
            .collect();
        // The basic CRC is compared on its low 32 bits, so 0xdeadbeef_00000011 agrees
        // with the extended 0x11.
        assert_eq!(
            imports,
            vec![
                (long.as_bytes(), 0x33),
                (&b"kfree"[..], 0x11),
                (&b"kmalloc"[..], 0x22)
            ]
        );
        assert_eq!(
            module.exports,
            vec![b"wonder_hook".to_vec(), b"wonder_ns".to_vec()]
        );
    }

    #[test]
    fn tolerates_padding_after_the_extended_names() {
        let (crcs, mut names) = extended(&[("kfree", 1)]);
        names.extend_from_slice(&[0, 0, 0]);
        let bytes = elf(&[("__version_ext_crcs", crcs), ("__version_ext_names", names)]);
        assert_eq!(parse(&bytes).unwrap().imports.len(), 1);
    }

    #[test]
    fn conflicting_basic_and_extended_crcs_are_an_error() {
        let (crcs, names) = extended(&[("kfree", 0x12)]);
        let bytes = elf(&[
            ("__versions", basic(&[("kfree", 0x11)])),
            ("__version_ext_crcs", crcs),
            ("__version_ext_names", names),
        ]);
        assert!(matches!(parse(&bytes), Err(Fault::Invalid(why)) if why.contains("kfree")));
    }

    #[test]
    fn inconsistent_extended_tables_are_an_error() {
        let (crcs, names) = extended(&[("kfree", 1), ("kmalloc", 2)]);
        let short_names = names[..6].to_vec();
        for sections in [
            vec![("__version_ext_crcs", crcs.clone())],
            vec![
                ("__version_ext_crcs", crcs.clone()),
                ("__version_ext_names", short_names),
            ],
            vec![
                ("__version_ext_crcs", crcs[..4].to_vec()),
                ("__version_ext_names", names),
            ],
        ] {
            assert!(matches!(parse(&elf(&sections)), Err(Fault::Invalid(_))));
        }
    }

    #[test]
    fn truncated_files_are_an_error() {
        let bytes = module(&[("kfree", 1)], &[]);
        assert_eq!(parse(&bytes[..bytes.len() - 1]), Err(Fault::Truncated));
        assert_eq!(parse(&bytes[..40]), Err(Fault::Truncated));
        // The table intact, a section pointing past the end of the file.
        let mut lying = bytes.clone();
        let table = le64(&lying, 0x28) as usize;
        let size_field = table + SHDR_SIZE * 2 + 32;
        lying[size_field..size_field + 8].copy_from_slice(&(1u64 << 20).to_le_bytes());
        assert_eq!(parse(&lying), Err(Fault::Truncated));

        let s = Scratch::new("truncated");
        let cut = s.write("cut.ko", &bytes[..bytes.len() / 2]);
        let (code, lines) = modcheck(&[&cut]);
        assert_eq!(code, EXIT_ERROR);
        assert_eq!(lines, vec!["MODCHECK error cut.ko: truncated"]);
    }

    #[test]
    fn non_elf_files_are_an_error() {
        assert_eq!(
            parse(b"\x1f\x8b\x08\x00 a gzip stream, not a module"),
            Err(Fault::NotElf)
        );
        assert_eq!(parse(b""), Err(Fault::NotElf));
        let mut x86 = module(&[("kfree", 1)], &[]);
        x86[18..20].copy_from_slice(&62u16.to_le_bytes());
        assert!(matches!(parse(&x86), Err(Fault::Invalid(_))));

        let s = Scratch::new("non-elf");
        let text = s.write("wonder.ko", b"#!/system/bin/sh\n");
        let (code, lines) = modcheck(&[&text]);
        assert_eq!(code, EXIT_ERROR);
        assert_eq!(lines, vec!["MODCHECK error wonder.ko: not an ELF file"]);
    }

    #[test]
    fn verifies_against_references_and_reports_differences() {
        let s = Scratch::new("differ");
        let refs = s.dir("vendor_dlkm");
        s.write(
            "vendor_dlkm/cnss2.ko",
            &module(&[("kfree", 1), ("cnss_wlan_enable", 7)], &[]),
        );
        s.write(
            "vendor_dlkm/sub/mac80211.ko",
            &module(&[("kmalloc", 2)], &[]),
        );
        let good = s.write(
            "ours/good.ko",
            &module(&[("kfree", 1), ("kmalloc", 2), ("x", 9)], &[]),
        );
        let bad = s.write(
            "ours/qca.ko",
            &module(
                &[("kfree", 1), ("kmalloc", 3), ("cnss_wlan_enable", 8)],
                &[],
            ),
        );
        let (code, lines) = modcheck(&["--ref-dir", &refs, &good, &bad]);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(
            lines,
            vec![
                "MODCHECK good.ko ok imports=3 verified=2 unverified=1 refs=2",
                "MODCHECK qca.ko fail imports=3 differ=2 missing=0 first_differ=cnss_wlan_enable refs=2",
                "MODCHECK summary fail kallsyms=none",
            ]
        );
    }

    #[test]
    fn reports_missing_symbols_from_a_complete_kallsyms() {
        let s = Scratch::new("missing");
        let refs = s.dir("refs");
        s.write(
            "refs/cnss2.ko",
            &module(&[("kfree", 1)], &["cnss_wlan_enable"]),
        );
        let kallsyms = s.write(
            "kallsyms",
            &full_kallsyms(&[
                "memcpy\t[ipam]",
                "lto_static.llvm.1234567",
                "old_cfi.cfi_jt",
            ]),
        );
        let ours = s.write(
            "qca.ko",
            &module(
                &[
                    ("kfree", 1),
                    ("cnss_wlan_enable", 4),
                    ("memcpy", 5),
                    ("lto_static", 6),
                    ("old_cfi", 7),
                    ("cnss_set_vendor_wonder_priv_data", 8),
                    ("zz_also_gone", 9),
                ],
                &[],
            ),
        );
        let (code, lines) = modcheck(&["--kallsyms", &kallsyms, "--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(
            lines,
            vec![
                "MODCHECK qca.ko fail imports=7 differ=0 missing=2 first_missing=cnss_set_vendor_wonder_priv_data refs=1",
                "MODCHECK summary fail kallsyms=complete",
            ]
        );
    }

    #[test]
    fn a_kallsyms_without_data_symbols_never_reports_missing() {
        let s = Scratch::new("partial");
        let refs = s.dir("refs");
        s.write("refs/cnss2.ko", &module(&[("kfree", 1)], &[]));
        let kallsyms = s.write(
            "kallsyms",
            b"ffffffc008000000 T _text\nffffffc008100000 T kfree\n",
        );
        let ours = s.write("qca.ko", &module(&[("kfree", 1), ("nowhere", 2)], &[]));
        let (code, lines) = modcheck(&["--kallsyms", &kallsyms, "--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_OK);
        assert_eq!(
            lines,
            vec![
                "MODCHECK qca.ko ok imports=2 verified=1 unverified=1 refs=1",
                "MODCHECK summary ok kallsyms=partial",
            ]
        );
    }

    #[test]
    fn provides_modules_supply_their_exports() {
        let s = Scratch::new("provides");
        let refs = s.dir("refs");
        s.write("refs/cfg80211.ko", &module(&[("kfree", 1)], &[]));
        let kallsyms = s.write("kallsyms", &full_kallsyms(&[]));
        let qca = s.write("qca.ko", &module(&[("kfree", 1)], &["wlan_wonder_attach"]));
        let wonder = s.write(
            "wonder.ko",
            &module(&[("kfree", 1), ("wlan_wonder_attach", 3)], &[]),
        );
        let (code, lines) = modcheck(&[
            "--kallsyms",
            &kallsyms,
            "--ref-dir",
            &refs,
            "--provides",
            &qca,
            &wonder,
        ]);
        assert_eq!(code, EXIT_OK);
        assert_eq!(
            lines[0],
            "MODCHECK wonder.ko ok imports=2 verified=1 unverified=1 refs=1"
        );

        let (code, lines) = modcheck(&["--kallsyms", &kallsyms, "--ref-dir", &refs, &wonder]);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(
            lines[0],
            "MODCHECK wonder.ko fail imports=2 differ=0 missing=1 first_missing=wlan_wonder_attach refs=1"
        );
    }

    #[test]
    fn names_the_references_disagree_on_are_not_used() {
        let s = Scratch::new("conflict");
        let refs = s.dir("refs");
        s.write("refs/a.ko", &module(&[("kfree", 1), ("kmalloc", 2)], &[]));
        s.write("refs/b.ko", &module(&[("kfree", 9), ("kmalloc", 2)], &[]));
        let kallsyms = s.write("kallsyms", &full_kallsyms(&[]));
        let ours = s.write("ours.ko", &module(&[("kfree", 5), ("kmalloc", 2)], &[]));
        let (code, lines) = modcheck(&["--kallsyms", &kallsyms, "--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_OK);
        assert_eq!(
            lines[0],
            "MODCHECK ours.ko ok imports=2 verified=1 unverified=1 refs=2"
        );
    }

    #[test]
    fn files_of_modules_that_are_not_loaded_are_not_references() {
        let s = Scratch::new("stale");
        let refs = s.dir("refs");
        s.write("refs/live-mod.ko", &module(&[("kfree", 1)], &[]));
        s.write(
            "refs/stale.ko",
            &module(&[("kfree", 2), ("kmalloc", 3)], &[]),
        );
        let loaded = s.write(
            "modules",
            b"live_mod 16384 1 wonder, Live 0x0000000000000000 (O)\nwonder 8192 0 - Live 0x0\n",
        );
        let ours = s.write("ours.ko", &module(&[("kfree", 1), ("kmalloc", 4)], &[]));
        let (code, lines) = modcheck(&["--loaded", &loaded, "--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_OK);
        assert_eq!(
            lines[0],
            "MODCHECK ours.ko ok imports=2 verified=1 unverified=1 refs=1"
        );

        // The same files without the list: the stale one muddies `kfree` and refuses
        // `kmalloc` on evidence this boot never used.
        let (code, lines) = modcheck(&["--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(
            lines[0],
            "MODCHECK ours.ko fail imports=2 differ=1 missing=0 first_differ=kmalloc refs=2"
        );
    }

    #[test]
    fn broken_references_are_skipped_and_none_means_no_verdict() {
        let s = Scratch::new("no-refs");
        let refs = s.dir("refs");
        s.write("refs/broken.ko", b"\x7fELF\x02\x01");
        s.write("refs/notes.txt", &module(&[("kfree", 2)], &[]));
        let kallsyms = s.write("kallsyms", &full_kallsyms(&[]));
        let ours = s.write("ours.ko", &module(&[("kfree", 1), ("gone", 2)], &[]));
        let (code, lines) = modcheck(&[
            "--kallsyms",
            &kallsyms,
            "--ref-dir",
            &refs,
            "--ref-dir",
            "/nonexistent/vendor/lib/modules",
            &ours,
        ]);
        assert_eq!(code, EXIT_NO_VERDICT);
        assert_eq!(
            lines,
            vec![
                "MODCHECK ours.ko ok imports=2 verified=0 unverified=2 refs=0",
                "MODCHECK summary noverdict kallsyms=complete",
            ]
        );
    }

    #[cfg(unix)]
    #[test]
    fn a_directory_reached_twice_is_read_once() {
        let s = Scratch::new("loop");
        let refs = s.dir("vendor_dlkm");
        s.write("vendor_dlkm/cnss2.ko", &module(&[("kfree", 1)], &[]));
        std::os::unix::fs::symlink(&refs, s.0.join("vendor_dlkm/again")).unwrap();
        std::os::unix::fs::symlink(&refs, s.0.join("vendor")).unwrap();
        let vendor = s.0.join("vendor").to_str().unwrap().to_owned();
        let ours = s.write("ours.ko", &module(&[("kfree", 1)], &[]));
        let (_, lines) = modcheck(&["--ref-dir", &refs, "--ref-dir", &vendor, &ours]);
        assert_eq!(
            lines[0],
            "MODCHECK ours.ko ok imports=1 verified=1 unverified=0 refs=1"
        );
    }

    #[test]
    fn command_line_errors_are_no_verdict() {
        let s = Scratch::new("usage");
        let ours = s.write("ours.ko", &module(&[("kfree", 1)], &[]));
        for args in [
            vec![],
            vec!["--ref-dir", "/vendor/lib/modules"],
            vec!["--bogus", &ours],
            vec![&ours, "--kallsyms"],
            vec![
                "--loaded",
                "/proc/modules",
                "--loaded",
                "/proc/modules",
                &ours,
            ],
        ] {
            let (code, lines) = modcheck(&args);
            assert_eq!(code, EXIT_ERROR, "{args:?}");
            assert!(lines[0].starts_with("MODCHECK error usage: "), "{args:?}");
            assert_eq!(lines.len(), 1);
        }
        let (code, lines) = modcheck(&["--loaded", "/nonexistent/proc/modules", &ours]);
        assert_eq!(code, EXIT_ERROR);
        assert!(lines[0].starts_with("MODCHECK error cannot read --loaded: "));
    }

    #[test]
    fn kallsyms_names_lose_compiler_suffixes() {
        assert_eq!(kallsyms_name(b"foo.llvm.14916452734125573617"), b"foo");
        assert_eq!(kallsyms_name(b"foo.cfi_jt"), b"foo");
        assert_eq!(kallsyms_name(b"foo.llvm."), b"foo.llvm.");
        assert_eq!(kallsyms_name(b"foo.isra.0"), b"foo.isra.0");
    }

    /// Our pack's modules against the 15T's stock ones, when both are on this machine.
    /// The numbers are `tools/kernel/module_abi.py`'s for the same files.
    #[test]
    fn real_pack_modules_against_stock() {
        let pack = std::env::var_os("MODCHECK_PACK_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|| "/tmp/claude-0/s/769783703046/scratchpad/ko".into());
        let stock = std::env::var_os("MODCHECK_STOCK_DIR")
            .map(PathBuf::from)
            .unwrap_or_else(|| "/root/build/opd15t/stock".into());
        let qca = pack.join("qca_cld3_peach_v2.ko");
        let wonder = pack.join("wonder.ko");
        if !qca.is_file() || !wonder.is_file() || !stock.is_dir() {
            return;
        }
        let dirs = [stock.clone(), stock.join("ref")];
        let refs = dirs.iter().map(|d| d.to_str().unwrap());
        let mut args: Vec<&str> = refs.flat_map(|dir| ["--ref-dir", dir]).collect();
        args.extend([qca.to_str().unwrap(), wonder.to_str().unwrap()]);
        let (code, lines) = modcheck(&args);
        assert_eq!(code, EXIT_OK, "{lines:#?}");
        assert!(lines[0].starts_with(
            "MODCHECK qca_cld3_peach_v2.ko ok imports=615 verified=613 unverified=2 refs="
        ));
        assert!(
            lines[1].starts_with("MODCHECK wonder.ko ok imports=97 verified=97 unverified=0 refs=")
        );
        assert_eq!(lines[2], "MODCHECK summary ok kallsyms=none");

        let references = References::gather(&dirs, None);
        let evidence = Evidence {
            crcs: references.crcs,
            exports: references.exports,
            listed: None,
            refs: references.modules,
        };
        let module = read_module_file(&qca).unwrap();
        let unverified: Vec<&[u8]> = module
            .imports
            .iter()
            .filter(|(name, &crc)| evidence.classify(name, crc) == Class::Unverified)
            .map(|(name, _)| name.as_slice())
            .collect();
        assert_eq!(
            unverified,
            vec![&b"cancel_work"[..], &b"param_get_bool"[..]]
        );
    }

    fn dump_text(args: &[&str]) -> (i32, String) {
        let mut out = Vec::new();
        let code = abidump(args, &mut out);
        (code, String::from_utf8(out).unwrap())
    }

    /// The end line `abidump` would write after `body`.
    fn end_line(body: &str, lines: usize) -> String {
        format!(
            "ABIDUMP end lines={lines} crc32={:08x}",
            crc32(body.as_bytes())
        )
    }

    #[test]
    fn crc32_is_the_ieee_one() {
        assert_eq!(crc32(b"123456789"), 0xcbf4_3926);
        assert_eq!(crc32(b""), 0);
    }

    #[test]
    fn list_names_every_failing_symbol() {
        let s = Scratch::new("list");
        let refs = s.dir("refs");
        s.write(
            "refs/cnss2.ko",
            &module(&[("kfree", 1), ("kmalloc", 2), ("a_sym", 3)], &[]),
        );
        let kallsyms = s.write("kallsyms", &full_kallsyms(&[]));
        let good = s.write("good.ko", &module(&[("kfree", 1)], &[]));
        let ours = s.write(
            "ours.ko",
            &module(
                &[
                    ("kfree", 1),
                    ("kmalloc", 9),
                    ("a_sym", 8),
                    ("gone2", 2),
                    ("gone1", 1),
                ],
                &[],
            ),
        );
        let base = ["--kallsyms", &kallsyms, "--ref-dir", &refs];
        let mut listed: Vec<&str> = base.to_vec();
        listed.extend([good.as_str(), "--list", ours.as_str()]);
        let (code, lines) = modcheck(&listed);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(
            lines,
            vec![
                "MODCHECK good.ko ok imports=1 verified=1 unverified=0 refs=1",
                "MODCHECK ours.ko fail imports=5 differ=2 missing=2 first_differ=a_sym first_missing=gone1 refs=1",
                "MODCHECK ours.ko differ a_sym,kmalloc",
                "MODCHECK ours.ko missing gone1,gone2",
                "MODCHECK summary fail kallsyms=complete",
            ]
        );

        // Without the flag the output is what it always was.
        let mut plain: Vec<&str> = base.to_vec();
        plain.extend([good.as_str(), ours.as_str()]);
        let (code, lines) = modcheck(&plain);
        assert_eq!(code, EXIT_FAIL);
        assert_eq!(lines.len(), 3);
        assert!(lines.iter().all(|l| !l.contains(" differ a_sym")));

        // The flags are not shared between the two commands.
        let (code, lines) = modcheck(&["--names", &kallsyms, &ours]);
        assert_eq!(code, EXIT_ERROR);
        assert!(lines[0].starts_with("MODCHECK error usage: unknown option --names"));
        let (code, text) = dump_text(&["--list", &ours]);
        assert_eq!(code, EXIT_ERROR);
        assert!(text.starts_with("ABIDUMP error usage: unknown option --list"));
    }

    #[test]
    fn abidump_writes_every_status_sorted_and_checksummed() {
        let s = Scratch::new("dump");
        let refs = s.dir("refs");
        s.write(
            "refs/a.ko",
            &module(
                &[("kfree", 1), ("kmalloc", 0x1234_abcd), ("both", 5)],
                &["ref_export"],
            ),
        );
        s.write("refs/b.ko", &module(&[("kfree", 1), ("both", 6)], &[]));
        let names = s.write(
            "names.txt",
            b"# the bundled packs' imports\n\n  zeta_absent \r\nlisted_sym\nref_export\nbad name\n",
        );
        let ours = s.write(
            "ours.ko",
            &module(&[("kfree", 1), ("kmalloc", 7), ("both", 5)], &[]),
        );
        let complete = s.write("kallsyms", &full_kallsyms(&["listed_sym"]));
        let (code, text) = dump_text(&[
            "--kallsyms",
            &complete,
            "--ref-dir",
            &refs,
            "--names",
            &names,
            "--",
            &ours,
        ]);
        assert_eq!(code, EXIT_OK);
        let body = "ABIDUMP 1 refs=2 kallsyms=complete names=6\n\
                    both conflict\n\
                    kfree 00000001\n\
                    kmalloc 1234abcd\n\
                    listed_sym present\n\
                    ref_export present\n\
                    zeta_absent absent\n";
        assert_eq!(text, format!("{body}{}\n", end_line(body, 6)));

        // A partial table cannot call anything absent; without one nothing is listed.
        let partial = s.write(
            "kallsyms-partial",
            b"ffffffc008000000 T _text\nffffffc008100000 T listed_sym\n",
        );
        let (_, text) = dump_text(&[
            "--kallsyms",
            &partial,
            "--ref-dir",
            &refs,
            "--names",
            &names,
        ]);
        assert!(
            text.starts_with("ABIDUMP 1 refs=2 kallsyms=partial names=3\n"),
            "{text}"
        );
        assert!(text.contains("\nlisted_sym present\n"));
        assert!(text.contains("\nzeta_absent unknown\n"));
        let (_, text) = dump_text(&["--ref-dir", &refs, "--names", &names]);
        assert!(text.contains("\nlisted_sym unknown\n"));
        assert!(text.contains("kallsyms=none"));
    }

    #[test]
    fn abidump_without_references_still_writes_the_names() {
        let s = Scratch::new("dump-norefs");
        let refs = s.dir("empty");
        let kallsyms = s.write("kallsyms", &full_kallsyms(&[]));
        let ours = s.write("ours.ko", &module(&[("kfree", 1), ("gone", 2)], &[]));
        let (code, text) = dump_text(&["--kallsyms", &kallsyms, "--ref-dir", &refs, &ours]);
        assert_eq!(code, EXIT_OK);
        let body = "ABIDUMP 1 refs=0 kallsyms=complete names=2\ngone absent\nkfree present\n";
        assert_eq!(text, format!("{body}{}\n", end_line(body, 2)));
    }

    #[test]
    fn abidump_errors_are_one_line() {
        let s = Scratch::new("dump-errors");
        let ours = s.write("ours.ko", &module(&[("kfree", 1)], &[]));
        let broken = s.write("broken.ko", b"not a module");
        for (args, prefix) in [
            (vec![], "ABIDUMP error usage: no --names file"),
            (
                vec!["--ref-dir", "/vendor/lib/modules"],
                "ABIDUMP error usage: no --names",
            ),
            (
                vec!["--bogus", ours.as_str()],
                "ABIDUMP error usage: unknown option --bogus",
            ),
            (
                vec![ours.as_str(), "--names"],
                "ABIDUMP error usage: --names needs a value",
            ),
            (
                vec!["--names", "/nonexistent/names.txt"],
                "ABIDUMP error cannot read --names names.txt: ",
            ),
            (
                vec![broken.as_str()],
                "ABIDUMP error broken.ko: not an ELF file",
            ),
            (
                vec!["--loaded", "/nonexistent/proc/modules", ours.as_str()],
                "ABIDUMP error cannot read --loaded: ",
            ),
        ] {
            let (code, text) = dump_text(&args);
            assert_eq!(code, EXIT_ERROR, "{args:?}");
            assert!(text.starts_with(prefix), "{args:?}: {text}");
            assert_eq!(text.lines().count(), 1, "{args:?}: {text}");
        }
    }

    fn json_string(text: &str) -> String {
        let mut out = String::from("\"");
        for c in text.chars() {
            match c {
                '"' => out.push_str("\\\""),
                '\\' => out.push_str("\\\\"),
                '\n' => out.push_str("\\n"),
                c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
                c => out.push(c),
            }
        }
        out.push('"');
        out
    }

    /// `tools/abi-check.py` on (exit code, stdout).
    fn abi_check(packs: &str, input: &str) -> (i32, String) {
        let script = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../tools/abi-check.py");
        let output = std::process::Command::new("python3")
            .arg(script)
            .arg("--packs")
            .arg(packs)
            .arg(input)
            .output()
            .unwrap();
        (
            output.status.code().unwrap_or(-1),
            String::from_utf8_lossy(&output.stdout).into_owned(),
        )
    }

    fn checker_verdicts(text: &str) -> BTreeMap<String, String> {
        text.lines()
            .filter_map(|line| line.strip_prefix("pack "))
            .filter_map(|rest| rest.split_once(": "))
            .map(|(id, verdict)| (id.to_owned(), verdict.to_owned()))
            .collect()
    }

    /// The table a phone sends, judged offline by `tools/abi-check.py`, gives every pack
    /// the verdict `modcheck` gives it on the phone -- and a table that was cut or edited on
    /// its way gives none.
    #[test]
    fn abidump_round_trips_through_the_maintainer_script() {
        let python = std::process::Command::new("python3")
            .arg("--version")
            .output()
            .is_ok_and(|out| out.status.success());
        if !python {
            eprintln!("python3 not found; skipping the abi-check.py round trip");
            return;
        }
        let s = Scratch::new("roundtrip");
        let refs = s.dir("refs");
        s.write(
            "refs/cnss2.ko",
            &module(&[("kfree", 1), ("cnss_wlan_enable", 7)], &["cnss_hook"]),
        );
        s.write(
            "refs/cfg80211.ko",
            &module(&[("kmalloc", 2), ("cfg80211_rx", 0x1234_abcd)], &[]),
        );
        // Not loaded: a stale file that would otherwise muddy `kfree`.
        s.write("refs/stale.ko", &module(&[("kfree", 99)], &[]));
        let loaded = s.write(
            "modules",
            b"cnss2 16384 1 - Live 0x0\ncfg80211 8192 1 cnss2, Live 0x0\n",
        );
        let kallsyms = s.write("kallsyms", &full_kallsyms(&["memcpy"]));
        let norefs = s.dir("norefs");

        let qca_good = module(
            &[
                ("kfree", 1),
                ("kmalloc", 2),
                ("cnss_wlan_enable", 7),
                ("memcpy", 5),
                ("cnss_hook", 11),
            ],
            &["wlan_attach"],
        );
        let wonder = |rx_crc: u32| {
            module(
                &[("kfree", 1), ("wlan_attach", 3), ("cfg80211_rx", rx_crc)],
                &[],
            )
        };
        let packs = [
            ("good", qca_good.clone(), wonder(0x1234_abcd)),
            ("tampered", qca_good.clone(), wonder(0x1234_abce)),
            (
                "missing",
                module(&[("kfree", 1), ("gone_symbol", 4)], &["wlan_attach"]),
                wonder(0x1234_abcd),
            ),
        ];
        let mut all_modules = Vec::new();
        for (id, qca, wonder) in &packs {
            s.write(
                &format!("packs/{id}/pack.json"),
                format!(
                    "{{\"schema\": 1, \"id\": \"{id}\", \"modules\": \
                     {{\"qca\": \"qca_cld3_peach_v2.ko.gz\", \"wonder\": \"wonder.ko\"}}}}"
                )
                .as_bytes(),
            );
            let q = s.write(&format!("packs/{id}/qca_cld3_peach_v2.ko"), qca);
            let w = s.write(&format!("packs/{id}/wonder.ko"), wonder);
            all_modules.push((id.to_string(), q, w));
        }
        let packs_dir = s.0.join("packs").to_str().unwrap().to_owned();
        let names = s.write("pack-symbols.txt", b"extra_name\n");

        for (label, refs_dir) in [("refs", refs.as_str()), ("norefs", norefs.as_str())] {
            let mut expected = BTreeMap::new();
            let mut failing = Vec::new();
            for (id, qca, wonder) in &all_modules {
                let (code, lines) = modcheck(&[
                    "--loaded",
                    &loaded,
                    "--kallsyms",
                    &kallsyms,
                    "--ref-dir",
                    refs_dir,
                    "--provides",
                    qca,
                    "--provides",
                    wonder,
                    "--",
                    qca,
                    wonder,
                ]);
                let verdict = match code {
                    EXIT_OK => "ok",
                    EXIT_FAIL => "fail",
                    EXIT_NO_VERDICT => "noverdict",
                    other => panic!("modcheck {id}: exit {other}: {lines:?}"),
                };
                expected.insert(id.clone(), verdict.to_owned());
                for line in &lines {
                    for key in ["first_differ=", "first_missing="] {
                        if let Some(at) = line.find(key) {
                            let name = line[at + key.len()..].split(' ').next().unwrap();
                            let class = if key == "first_differ=" {
                                "differ"
                            } else {
                                "missing"
                            };
                            failing.push((id.clone(), format!(" {class} {name}")));
                        }
                    }
                }
            }
            if label == "refs" {
                assert_eq!(expected["good"], "ok");
                assert_eq!(expected["tampered"], "fail");
                assert_eq!(expected["missing"], "fail");
            } else {
                assert!(expected.values().all(|v| v == "noverdict"), "{expected:?}");
            }

            let mut args = vec![
                "--loaded",
                &loaded,
                "--kallsyms",
                &kallsyms,
                "--ref-dir",
                refs_dir,
                "--names",
                &names,
                "--",
            ];
            for (_, q, w) in &all_modules {
                args.push(q);
                args.push(w);
            }
            let (code, dump) = dump_text(&args);
            assert_eq!(code, EXIT_OK, "{dump}");
            assert!(dump.contains("\nextra_name "));
            let raw = s.write(&format!("dump-{label}.txt"), dump.as_bytes());

            // The event as GlitchTip exports it: the table split over three extras at
            // arbitrary points, keys out of order.
            let (a, b) = (dump.len() / 3 + 1, 2 * dump.len() / 3 - 2);
            let event = format!(
                "{{\"event_id\": \"0\", \"extra\": {{\"abi_table_2\": {}, \"abi_table_1\": {}, \
                 \"abi_table_3\": {}, \"device\": \"model=PLZ110\"}}}}",
                json_string(&dump[a..b]),
                json_string(&dump[..a]),
                json_string(&dump[b..]),
            );
            let json = s.write(&format!("event-{label}.json"), event.as_bytes());

            for input in [&raw, &json] {
                let (code, out) = abi_check(&packs_dir, input);
                assert_eq!(code, 0, "{out}");
                assert_eq!(checker_verdicts(&out), expected, "{label}: {out}");
                for (id, needle) in &failing {
                    let section = out
                        .split("\npack ")
                        .find(|part| part.starts_with(&format!("{id}: ")))
                        .unwrap_or("");
                    assert!(section.contains(needle.as_str()), "{id} {needle}: {out}");
                }
            }
        }

        // An edited CRC and a table cut short are refused, not judged.
        let dump = fs::read_to_string(s.0.join("dump-refs.txt")).unwrap();
        assert!(dump.contains("\ncfg80211_rx 1234abcd\n"));
        let edited = s.write(
            "edited.txt",
            dump.replace("\ncfg80211_rx 1234abcd\n", "\ncfg80211_rx 1234abce\n")
                .as_bytes(),
        );
        let lines: Vec<&str> = dump.lines().collect();
        let cut = s.write(
            "cut.txt",
            (lines[..lines.len() - 2].join("\n") + "\n").as_bytes(),
        );
        let gone = s.write("gone.txt", lines[..lines.len() - 3].join("\n").as_bytes());
        for input in [&edited, &cut, &gone] {
            let (code, out) = abi_check(&packs_dir, input);
            assert_eq!(code, 2, "{input}: {out}");
            assert!(out.contains("table truncated or altered"), "{out}");
            assert!(!out.contains("pack "), "{out}");
        }

        // A report sent without root says so instead of carrying a table.
        let no_root = s.write(
            "no-root.json",
            b"{\"extra\": {\"abi_table\": \"missing (no root)\"}}",
        );
        let (code, out) = abi_check(&packs_dir, &no_root);
        assert_eq!(code, 3, "{out}");
        assert!(out.contains("missing"), "{out}");
    }
}
