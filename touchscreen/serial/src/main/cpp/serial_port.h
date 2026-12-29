#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>

namespace artisan {
class SerialPort {
public:
    static std::shared_ptr<SerialPort> open(const std::string& path, int baud);
    ~SerialPort();
    int read(uint8_t* buffer, size_t size, int timeout_ms);
    void write(const uint8_t* buffer, size_t size);
    void close();
private:
    SerialPort(int fd, int cancel_read, int cancel_write);
    int wait(short events, int timeout_ms);
    void ensure_open();
    int fd_;
    int cancel_read_;
    int cancel_write_;
    std::atomic<bool> closed_{false};
    std::mutex read_mutex_;
    std::mutex write_mutex_;
};
}
