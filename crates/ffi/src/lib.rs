//! The boundary Android calls: a C ABI for anything that can hold pointers, and a JNI
//! shim over it for the app.
//!
//! # Nothing structured crosses
//!
//! Every export takes bytes and returns bytes or a scalar. No `java.util.Map` is ever
//! built from here, and no `java.lang.String[]` either. That is a deliberate break with
//! the predecessor, whose `Bplist.parse` returned a `Map<String, Object>` that the caller
//! then walked with `string(map, key)` / `flag(map, key, fallback)` / `list(map, key)`:
//!
//! * A map crossing the boundary has no schema, so the keys are re-derived by string
//!   literal at every call site. Fourteen of them in the legacy client, and a typo in one
//!   was silent — `flag(map, "IsAirDropable", false)` and `flag(map, "IsAirdropable",
//!   false)` are both valid programs and only one of them finds the key.
//! * A member list crossing as an array of references exhausts the JVM's local reference
//!   table at 512 entries. A share of more than a few hundred files would fail inside the
//!   JNI layer with an error that names nothing.
//!
//! So the codecs stay inside Rust, where they are typed and already tested, and what
//! crosses is the answer to a question a caller actually asked.
//!
//! # Ownership
//!
//! A buffer this library fills is Rust memory. The caller releases it with
//! [`api::opairdrop_buffer_free`] and with nothing else — in particular not `free`, and
//! not twice with different addresses. `free` zeroes the struct it is given, so a struct
//! can be filled, released, and filled again, and releasing a zeroed struct does nothing.
//!
//! # Failures
//!
//! Every export returns a non-negative status on success and a negative one on failure;
//! the constants are in [`api`]. On failure the same out-buffer holds a human-readable
//! message as UTF-8. Two out-parameters would have meant two releases for the caller to
//! keep straight, and a failure is exactly when a caller is least likely to get that
//! right.
//!
//! A panic in here aborts the process. That is the honest outcome: the release profile is
//! built with `panic = "abort"`, every failure that can be foreseen is a `Result`, and an
//! abort is loud in a way that unwinding across the boundary is not.

#![deny(unsafe_op_in_unsafe_fn)]
#![deny(missing_docs)]

pub mod api;
pub mod ble;
pub mod browse;
pub mod buffer;
pub mod jni;
pub mod livephoto;
mod livephoto_meta;

/// 往 logcat 打一行（Android），其它平台是空操作。
///
/// <p>2026-12-02：发送路径（实况拆包、写标识、补 mebx 轨）出问题时，Rust 侧没有任何
/// 观测手段，只能靠猜——一个「iPhone 收到的是一个文件」排查了两小时。加这条通道之后，
/// 每步的输入输出都能在 logcat 里看到。
pub(crate) fn debug_log(tag: &str, message: &str) {
    #[cfg(target_os = "android")]
    {
        use std::ffi::CString;
        extern "C" {
            fn __android_log_write(prio: i32, tag: *const u8, text: *const u8) -> i32;
        }
        if let (Ok(name), Ok(text)) = (CString::new(tag), CString::new(message)) {
            // 4 = ANDROID_LOG_INFO
            unsafe {
                __android_log_write(4, name.as_ptr(), text.as_ptr());
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        // 主机上（cargo test）也要能看见，否则这些诊断只在真机 logcat 里有，
        // 一条链路要跑设备才知道卡在哪。
        eprintln!("{tag}: {message}");
    }
}
/// Puts a panic's message where the app's crash report can read it.
///
/// The release profile aborts on panic, and Rust's default hook writes the message to
/// stderr, which on Android is `/dev/null`: the tombstone for the abort then says `SIGABRT`
/// and nothing else. `android_set_abort_message` is bionic's slot for exactly this — the
/// tombstone carries it as `abort_message`, and the app reads it back from
/// `ApplicationExitInfo` at its next start (`crash/Tombstone.java` in the app). The message
/// also goes to logcat, and the previous hook still runs afterwards.
pub(crate) fn install_panic_message() {
    use std::sync::Once;
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        let previous = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            let text = format!("rust panic in opairdrop_ffi: {info}");
            #[cfg(target_os = "android")]
            {
                extern "C" {
                    fn android_set_abort_message(msg: *const std::ffi::c_char);
                }
                if let Ok(message) = std::ffi::CString::new(text.replace('\0', " ")) {
                    // SAFETY: a valid NUL-terminated string; bionic copies it.
                    unsafe { android_set_abort_message(message.as_ptr()) };
                }
            }
            debug_log("OPAirDrop-rust", &text);
            previous(info);
        }));
    });
}

pub mod respond;
pub mod send;
pub mod serve;
pub mod settings;

pub use api::{Report, ABI_VERSION};
pub use buffer::OpairdropBuffer;
