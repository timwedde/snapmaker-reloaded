#include "serial_port.h"

#include <cassert>
#include <cerrno>
#include <chrono>
#include <future>
#include <iostream>
#include <poll.h>
#include <stdexcept>
#include <vector>
#include <fcntl.h>
#include <termios.h>
#include <unistd.h>

int main() {
    const int master = posix_openpt(O_RDWR | O_NOCTTY | O_NONBLOCK);
    assert(master >= 0 && grantpt(master) == 0 && unlockpt(master) == 0);
    const std::string path = ptsname(master);
    const int inspection = ::open(path.c_str(), O_RDWR | O_NOCTTY);
    assert(inspection >= 0);
    termios settings{};
    assert(tcgetattr(inspection, &settings) == 0);
    settings.c_cflag |= HUPCL;
    assert(tcsetattr(inspection, TCSANOW, &settings) == 0);
    auto port = artisan::SerialPort::open(path, 115200);
    assert(tcgetattr(inspection, &settings) == 0);
    assert((settings.c_cflag & HUPCL) == 0);
    assert((settings.c_cflag & (CSIZE | PARENB | CSTOPB)) == CS8);
    assert(cfgetispeed(&settings) == B115200 && cfgetospeed(&settings) == B115200);
    ::close(inspection);

    bool locked = false;
    try { artisan::SerialPort::open(path, 115200); }
    catch (const std::runtime_error&) { locked = true; }
    assert(locked);

#if defined(__linux__)
    // Target-kernel behavior. macOS PTYs do not enforce this for ordinary opens.
    errno = 0;
    const int competing = ::open(path.c_str(), O_RDWR | O_NOCTTY | O_NONBLOCK);
    assert(competing < 0 && errno == EBUSY);
    std::cout << "Linux exclusive-open rejection passed\n";
#endif

    uint8_t received[16]{};
    assert(port->read(received, sizeof(received), 0) == 0);
    const uint8_t frame[] = {0xaa, 0x00, 0xff, 0x0a};
    assert(::write(master, frame, sizeof(frame)) == sizeof(frame));
    // A PTY is a byte stream. One write may arrive as several reads.
    for (size_t offset = 0; offset < sizeof(frame);) {
        const auto count = port->read(received + offset, sizeof(frame) - offset, 1000);
        assert(count > 0);
        offset += count;
    }
    assert(std::equal(std::begin(frame), std::end(frame), received));
    port->write(frame, sizeof(frame));
    pollfd readable{master, POLLIN, 0};
    for (size_t offset = 0; offset < sizeof(frame);) {
        assert(poll(&readable, 1, 1000) == 1);
        const auto count = ::read(master, received + offset, sizeof(frame) - offset);
        assert(count > 0);
        offset += count;
    }
    assert(std::equal(std::begin(frame), std::end(frame), received));

    // Simultaneous blocked read and a write that fills the PTY must both cancel.
    std::promise<void> reader_started;
    auto reader = std::async(std::launch::async, [&] {
        reader_started.set_value();
        try { port->read(received, sizeof(received), 60000); }
        catch (const std::runtime_error&) { return true; }
        return false;
    });
    reader_started.get_future().wait();
    std::promise<void> writer_started;
    auto writer = std::async(std::launch::async, [&] {
        const std::vector<uint8_t> large_frame(8 * 1024 * 1024, 0x55);
        writer_started.set_value();
        try { port->write(large_frame.data(), large_frame.size()); }
        catch (const std::runtime_error&) { return true; }
        return false;
    });
    writer_started.get_future().wait();
    // Wait until some outgoing data exists, so cancellation exercises active I/O.
    assert(poll(&readable, 1, 1000) == 1);
    auto closing = std::async(std::launch::async, [&] { port->close(); });
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(3);
    assert(closing.wait_until(deadline) == std::future_status::ready);
    assert(reader.wait_until(deadline) == std::future_status::ready);
    assert(writer.wait_until(deadline) == std::future_status::ready);
    closing.get();
    assert(reader.get() && writer.get());
    port->close();
    const int ordinary = ::open(path.c_str(), O_RDWR | O_NOCTTY | O_NONBLOCK);
    assert(ordinary >= 0);
    ::close(ordinary);
    auto reopened = artisan::SerialPort::open(path, 115200);
    reopened->close();
    ::close(master);
    std::cout << "PTY transport, advisory ownership, cancellation and reopen passed\n";
}
