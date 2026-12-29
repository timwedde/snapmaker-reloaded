#![allow(unsafe_code)]

use std::{
    fs::{File, OpenOptions},
    io::{self, Read, Write},
    net::Shutdown,
    os::{
        fd::AsRawFd,
        unix::{fs::OpenOptionsExt, net::UnixStream},
    },
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

pub(super) struct Port {
    file: File,
    wake: UnixStream,
    cancel: Arc<UnixStream>,
}

impl Drop for Port {
    fn drop(&mut self) {
        // SAFETY: the owned descriptor remains open through Drop.
        unsafe {
            libc::ioctl(self.file.as_raw_fd(), libc::TIOCNXCL as _);
        }
    }
}

fn check(result: libc::c_int) -> io::Result<()> {
    if result < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn retryable(error: &io::Error) -> bool {
    matches!(
        error.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
    )
}

impl Port {
    pub fn open(path: &Path) -> io::Result<Self> {
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .custom_flags(libc::O_NOCTTY | libc::O_NONBLOCK)
            .open(path)?;
        let fd = file.as_raw_fd();
        let (wake, cancel) = UnixStream::pair()?;
        // SAFETY: file owns fd throughout. tcgetattr initializes settings before use.
        unsafe {
            check(libc::flock(fd, libc::LOCK_EX | libc::LOCK_NB))?;
            check(libc::ioctl(fd, libc::TIOCEXCL as _))?;
            let port = Self {
                file,
                wake,
                cancel: Arc::new(cancel),
            };
            let mut settings: libc::termios = std::mem::zeroed();
            check(libc::tcgetattr(fd, &mut settings))?;
            libc::cfmakeraw(&mut settings);
            settings.c_cflag &=
                !(libc::CSIZE | libc::PARENB | libc::CSTOPB | libc::CRTSCTS | libc::HUPCL);
            settings.c_cflag |= libc::CS8 | libc::CLOCAL | libc::CREAD;
            settings.c_cc[libc::VMIN] = 1;
            settings.c_cc[libc::VTIME] = 0;
            check(libc::cfsetispeed(&mut settings, libc::B115200))?;
            check(libc::cfsetospeed(&mut settings, libc::B115200))?;
            check(libc::tcsetattr(fd, libc::TCSANOW, &settings))?;
            Ok(port)
        }
    }

    pub fn cancellation(&self) -> impl Fn() + Send + Sync + 'static {
        let cancel = self.cancel.clone();
        move || {
            let _ = cancel.shutdown(Shutdown::Write);
        }
    }

    fn wait(&self, events: i16, start: Instant, timeout: Duration) -> Result<bool, String> {
        let mut fds = [
            libc::pollfd {
                fd: self.file.as_raw_fd(),
                events,
                revents: 0,
            },
            libc::pollfd {
                fd: self.wake.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        loop {
            let left = timeout.saturating_sub(start.elapsed());
            let ms = left.as_nanos().div_ceil(1_000_000).min(i32::MAX as u128) as i32;
            // SAFETY: fds contains two live descriptors and is writable for poll.
            let n = unsafe { libc::poll(fds.as_mut_ptr(), 2, ms) };
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted && start.elapsed() < timeout {
                    continue;
                }
                return Err(err.to_string());
            }
            if fds[1].revents != 0 {
                return Err("UART cancelled".into());
            }
            if fds[0].revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                return Err("UART disconnected".into());
            }
            return Ok(n > 0);
        }
    }

    pub fn read(
        &mut self,
        buf: &mut [u8],
        start: Instant,
        timeout: Duration,
    ) -> Result<usize, String> {
        while self.wait(libc::POLLIN, start, timeout)? {
            match self.file.read(buf) {
                Ok(0) => return Err("UART disconnected".into()),
                Ok(n) => return Ok(n),
                Err(e) if retryable(&e) => {
                    if start.elapsed() >= timeout {
                        break;
                    }
                }
                Err(e) => return Err(e.to_string()),
            }
        }
        Ok(0)
    }

    pub fn write(&mut self, mut bytes: &[u8]) -> Result<(), String> {
        let start = Instant::now();
        let timeout = Duration::from_secs(1);
        while !bytes.is_empty() {
            if start.elapsed() >= timeout || !self.wait(libc::POLLOUT, start, timeout)? {
                return Err("UART write timed out".into());
            }
            match self.file.write(bytes) {
                Ok(0) => return Err("UART disconnected".into()),
                Ok(n) => bytes = &bytes[n..],
                Err(e) if retryable(&e) => {}
                Err(e) => return Err(e.to_string()),
            }
        }
        Ok(())
    }
}
