#include "serial_port.h"

#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <stdexcept>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <termios.h>
#include <unistd.h>

namespace artisan {
namespace {
[[noreturn]] void fail(const char* operation) {
    throw std::runtime_error(std::string(operation) + ": " + std::strerror(errno));
}
void configure_fd(int fd) {
    if (fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) fail("Set close-on-exec");
    const int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) fail("Set nonblocking");
}
int remaining(std::chrono::steady_clock::time_point deadline) {
    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
    return ms > 0 ? static_cast<int>(ms) : 0;
}
}

SerialPort::SerialPort(int fd, int cancel_read, int cancel_write)
    : fd_(fd), cancel_read_(cancel_read), cancel_write_(cancel_write) {}

std::shared_ptr<SerialPort> SerialPort::open(const std::string& path, int baud) {
    if (baud != 115200) throw std::invalid_argument("Only 115200 baud is supported");
    int fd = ::open(path.c_str(), O_RDWR | O_NOCTTY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) fail("Open serial device");
    int cancellation[2] = {-1, -1};
    bool exclusive = false;
    try {
        if (flock(fd, LOCK_EX | LOCK_NB) < 0) fail("Lock serial device");
        // Blocks subsequent ordinary opens, including clients that ignore flock.
        // Existing descriptors and privileged openers still require external handover.
        if (ioctl(fd, TIOCEXCL) < 0) fail("Claim exclusive serial device");
        exclusive = true;
        termios settings{};
        if (tcgetattr(fd, &settings) < 0) fail("Read serial settings");
        cfmakeraw(&settings);
        settings.c_cflag &= ~(CSIZE | PARENB | CSTOPB | CRTSCTS | HUPCL);
        settings.c_cflag |= CS8 | CLOCAL | CREAD;
        settings.c_cc[VMIN] = 0;
        settings.c_cc[VTIME] = 0;
        if (cfsetispeed(&settings, B115200) < 0 || cfsetospeed(&settings, B115200) < 0) fail("Set baud rate");
        if (tcsetattr(fd, TCSANOW, &settings) < 0) fail("Apply serial settings");
        if (pipe(cancellation) < 0) fail("Create cancellation pipe");
        configure_fd(cancellation[0]);
        configure_fd(cancellation[1]);
        std::unique_ptr<SerialPort> port(new SerialPort(fd, cancellation[0], cancellation[1]));
        fd = -1;
        cancellation[0] = cancellation[1] = -1;
        return std::shared_ptr<SerialPort>(std::move(port));
    } catch (...) {
        if (fd >= 0) {
            if (exclusive) ioctl(fd, TIOCNXCL);
            ::close(fd);
        }
        if (cancellation[0] >= 0) ::close(cancellation[0]);
        if (cancellation[1] >= 0) ::close(cancellation[1]);
        throw;
    }
}

SerialPort::~SerialPort() {
    close();
    ::close(cancel_read_);
    ::close(cancel_write_);
}

void SerialPort::ensure_open() {
    if (closed_.load()) throw std::runtime_error("Serial port is closed");
}

int SerialPort::wait(short events, int timeout_ms) {
    const auto has_deadline = timeout_ms >= 0;
    const auto deadline = has_deadline
        ? std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms)
        : std::chrono::steady_clock::time_point{};
    for (;;) {
        ensure_open();
        pollfd descriptors[2] = {{fd_, events, 0}, {cancel_read_, POLLIN, 0}};
        const int poll_timeout = has_deadline ? remaining(deadline) : -1;
        const int result = poll(descriptors, 2, poll_timeout);
        if (result < 0) {
            if (errno == EINTR) continue;
            fail("Poll serial device");
        }
        ensure_open();
        if (result == 0) return 0;
        if (descriptors[0].revents & (POLLERR | POLLHUP | POLLNVAL))
            throw std::runtime_error("Serial device disconnected or poll failed");
        if (descriptors[0].revents & events) return 1;
    }
}

int SerialPort::read(uint8_t* buffer, size_t size, int timeout_ms) {
    if (size == 0 || timeout_ms < 0) throw std::invalid_argument("Invalid read arguments");
    std::lock_guard<std::mutex> lock(read_mutex_);
    if (timeout_ms == 0) {
        if (!wait(POLLIN, 0)) return 0;
        const auto count = ::read(fd_, buffer, size);
        if (count > 0) return static_cast<int>(count);
        if (count == 0) throw std::runtime_error("Serial device reached end of stream");
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) fail("Read serial device");
        return 0;
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    for (;;) {
        if (!wait(POLLIN, remaining(deadline))) return 0;
        const auto count = ::read(fd_, buffer, size);
        if (count > 0) return static_cast<int>(count);
        if (count == 0) throw std::runtime_error("Serial device reached end of stream");
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) fail("Read serial device");
        if (remaining(deadline) == 0) return 0;
    }
}

void SerialPort::write(const uint8_t* buffer, size_t size) {
    std::lock_guard<std::mutex> lock(write_mutex_);
    size_t offset = 0;
    while (offset < size) {
        ensure_open();
        const auto count = ::write(fd_, buffer + offset, size - offset);
        if (count > 0) {
            offset += static_cast<size_t>(count);
        } else if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            wait(POLLOUT, -1);
        } else if (count < 0 && errno != EINTR) {
            fail("Write serial device (frame may be partially sent)");
        }
    }
}

void SerialPort::close() {
    if (!closed_.exchange(true)) {
        const uint8_t signal = 1;
        // Keep the pipe readable for every waiter; never drain it.
        while (::write(cancel_write_, &signal, 1) < 0 && errno == EINTR) {}
    }
    // No serial descriptor is released until all I/O is finished. This prevents fd reuse races.
    std::scoped_lock lock(read_mutex_, write_mutex_);
    if (fd_ >= 0) {
        // All I/O has joined before admitting another opener. Also permits PTY reuse.
        ioctl(fd_, TIOCNXCL);
        ::close(fd_);
        fd_ = -1;
    }
}
}
