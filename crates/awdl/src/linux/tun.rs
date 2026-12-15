//! The tunnel the kernel's IPv6 stack sees as a network interface.
//!
//! # Why a tunnel and not the vif
//!
//! The obvious thing is to let the kernel use `wonder0` directly: it is a real interface,
//! it has a link-local address, and a `ServerSocket` binds to it without help. That was
//! tried, and the discovery test that followed proved it wrong in a way that is easy to
//! miss — the request was answered, the answer was two hundred bytes on `wonder0`, and not
//! one frame left the radio, because `wonder0` is a mac80211 vif and the AWDL path this
//! project drives does not go through mac80211's transmit at all.
//!
//! So the interface the kernel uses has to be one whose every packet this process can see.
//! That is a TUN device: writing to the descriptor is the only way a packet reaches it, so
//! a packet that is written is a packet that gets framed and transmitted, and nothing is
//! silently handled by a stack that assumes a distribution system.
//!
//! # `IFF_NO_PI`
//!
//! Without it, every read and write carries a four-byte prefix naming the protocol. With
//! it, the descriptor carries bare IP packets, which is what the frame builder wants and
//! what keeps a stray prefix from being framed as payload.
//!
//! # `IFF_VNET_HDR`
//!
//! [`TunDevice::open_vnet`] adds a ten-byte `virtio_net_hdr` in front of every packet in
//! both directions, which is what lets one write hand the kernel a run of TCP segments
//! ([`crate::gro`]). No `TUNSETOFFLOAD` is issued, so nothing changes in what the kernel
//! hands *up*: packets stay MTU-sized with complete checksums (checked on a 6.18 host:
//! all-zero headers). The header on a read is stripped here, and a `NEEDS_CSUM` one is
//! completed ([`crate::gro::finish_read`]), so the link's parsers see exactly the bytes a
//! plain tun would give them.

use std::ffi::CString;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::raw::{c_char, c_void};

use crate::gro::{self, VNET_HDR_LEN};
use crate::link::Tunnel;

/// The header of a write that is just a packet, at an address that outlives any `writev`.
static PLAIN: [u8; VNET_HDR_LEN] = gro::PLAIN_HEADER;

/// A TUN interface with its descriptor.
pub struct TunDevice {
    fd: OwnedFd,
    name: String,
    /// Opened with `IFF_VNET_HDR`: every read and write carries a `virtio_net_hdr`.
    vnet: bool,
}

impl TunDevice {
    /// Create (or attach to) the TUN interface called `name`.
    ///
    /// Requires `CAP_NET_ADMIN`. Android puts the device node at `/dev/tun`; a desktop
    /// kernel puts it at `/dev/net/tun`, and both are tried so the binary is runnable on
    /// either without a flag.
    pub fn open(name: &str) -> io::Result<Self> {
        Self::open_with(name, false)
    }

    /// [`TunDevice::open`] with `IFF_VNET_HDR`, for receive coalescing.
    pub fn open_vnet(name: &str) -> io::Result<Self> {
        Self::open_with(name, true)
    }

    fn open_with(name: &str, vnet: bool) -> io::Result<Self> {
        let mut last = None;
        for path in ["/dev/tun", "/dev/net/tun"] {
            match Self::open_at(path, name, vnet) {
                Ok(device) => return Ok(device),
                Err(err) => last = Some(err),
            }
        }
        Err(last.unwrap_or_else(|| io::Error::new(io::ErrorKind::NotFound, "no TUN device node")))
    }

    fn open_at(path: &str, name: &str, vnet: bool) -> io::Result<Self> {
        let path_c = CString::new(path)
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "path has a NUL"))?;
        // SAFETY: `path_c` is a live NUL-terminated string, and the flags are the
        // documented ones for a non-blocking descriptor that survives an exec.
        let fd = unsafe {
            libc::open(
                path_c.as_ptr(),
                libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `fd` is a freshly opened descriptor that nothing else owns.
        let fd = unsafe { OwnedFd::from_raw_fd(fd) };

        if name.len() >= libc::IFNAMSIZ {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "interface name {name} is longer than {}",
                    libc::IFNAMSIZ - 1
                ),
            ));
        }

        let mut req: libc::ifreq = unsafe { std::mem::zeroed() };
        for (slot, byte) in req.ifr_name.iter_mut().zip(name.as_bytes()) {
            *slot = *byte as c_char;
        }
        // Writing a union field is safe in Rust — only reading one is not — and this is
        // the flags half of `ifr_ifru`, which is what `TUNSETIFF` reads.
        let vnet_flag = if vnet { libc::IFF_VNET_HDR } else { 0 };
        req.ifr_ifru.ifru_flags = (libc::IFF_TUN | libc::IFF_NO_PI | vnet_flag) as libc::c_short;
        // SAFETY: `req` is a fully initialised `ifreq` and the request is `TUNSETIFF`,
        // whose argument is exactly that structure.
        let rc = unsafe { libc::ioctl(fd.as_raw_fd(), libc::TUNSETIFF as _, &mut req) };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }

        Ok(TunDevice {
            fd,
            name: name.to_string(),
            vnet,
        })
    }

    /// Whether reads and writes carry a `virtio_net_hdr`.
    pub fn vnet(&self) -> bool {
        self.vnet
    }

    /// One `writev`: a tun write is one packet, taken whole or not at all.
    fn write_iov(&self, iov: &[libc::iovec]) -> io::Result<()> {
        let want: usize = iov.iter().map(|v| v.iov_len).sum();
        // SAFETY: every `iovec` points into a slice that outlives this call, with its own
        // length, and `iov.len()` is the number of them.
        let n = unsafe { libc::writev(self.fd.as_raw_fd(), iov.as_ptr(), iov.len() as _) };
        if n < 0 {
            return Err(io::Error::last_os_error());
        }
        if n as usize != want {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                format!("wrote {n} of {want} bytes"),
            ));
        }
        Ok(())
    }

    /// The interface name the kernel gave it.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// The descriptor, for a caller that has to poll it alongside the radio's.
    pub fn fd(&self) -> RawFd {
        self.fd.as_raw_fd()
    }
}

impl Tunnel for TunDevice {
    fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>> {
        let mut header = [0u8; VNET_HDR_LEN];
        let n = if self.vnet {
            let iov = [
                libc::iovec {
                    iov_base: header.as_mut_ptr() as *mut c_void,
                    iov_len: VNET_HDR_LEN,
                },
                libc::iovec {
                    iov_base: buf.as_mut_ptr() as *mut c_void,
                    iov_len: buf.len(),
                },
            ];
            // SAFETY: both `iovec`s point into live mutable buffers with their own lengths.
            unsafe { libc::readv(self.fd.as_raw_fd(), iov.as_ptr(), 2) }
        } else {
            // SAFETY: `buf` is a live mutable slice and the length passed is its own.
            unsafe {
                libc::read(
                    self.fd.as_raw_fd(),
                    buf.as_mut_ptr() as *mut c_void,
                    buf.len(),
                )
            }
        };
        if n < 0 {
            let err = io::Error::last_os_error();
            return match err.kind() {
                io::ErrorKind::WouldBlock => Ok(None),
                io::ErrorKind::Interrupted => Ok(None),
                _ => Err(err),
            };
        }
        if !self.vnet {
            return Ok(Some(n as usize));
        }
        let len = (n as usize).saturating_sub(VNET_HDR_LEN).min(buf.len());
        gro::finish_read(&header, &mut buf[..len]);
        Ok(Some(len))
    }

    fn send(&mut self, packet: &[u8]) -> io::Result<()> {
        if self.vnet {
            return self.write_iov(&[
                libc::iovec {
                    iov_base: PLAIN.as_ptr() as *mut c_void,
                    iov_len: VNET_HDR_LEN,
                },
                libc::iovec {
                    iov_base: packet.as_ptr() as *mut c_void,
                    iov_len: packet.len(),
                },
            ]);
        }
        // SAFETY: `packet` is a live slice and the length passed is its own.
        let n = unsafe {
            libc::write(
                self.fd.as_raw_fd(),
                packet.as_ptr() as *const c_void,
                packet.len(),
            )
        };
        if n < 0 {
            return Err(io::Error::last_os_error());
        }
        if (n as usize) != packet.len() {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                format!("wrote {n} of {} bytes", packet.len()),
            ));
        }
        Ok(())
    }

    fn gso(&self) -> bool {
        self.vnet
    }

    fn send_gso(&mut self, frame: &[u8]) -> io::Result<()> {
        if !self.vnet {
            return Err(io::ErrorKind::Unsupported.into());
        }
        // SAFETY: `frame` is a live slice and the length passed is its own.
        let n = unsafe {
            libc::write(
                self.fd.as_raw_fd(),
                frame.as_ptr() as *const c_void,
                frame.len(),
            )
        };
        if n < 0 {
            return Err(io::Error::last_os_error());
        }
        if n as usize != frame.len() {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                format!("wrote {n} of {} bytes", frame.len()),
            ));
        }
        Ok(())
    }
}
