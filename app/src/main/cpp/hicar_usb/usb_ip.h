#pragma once
#include <cstdint>
#include <cstddef>
#include <stdexcept>
#include <vector>
#include <array>
namespace hicar {
using Handle = uint64_t;
struct Error : std::runtime_error {
    bool timeout;
    explicit Error(const char* message, bool timed = false) : std::runtime_error(message), timeout(timed) {}
};
struct Datagram { uint32_t address; uint16_t port; std::vector<uint8_t> bytes; };
Handle openNetwork(uint32_t local, uint32_t peer, uint32_t mask);
void closeNetwork(Handle network);
void input(Handle network, const uint8_t* bytes, size_t length);
void tick(Handle network);
std::vector<uint8_t> output(Handle network, int timeoutMs);
Handle openTcp(Handle network);
Handle listen(Handle network, uint16_t port);
Handle accept(Handle socket, int timeoutMs);
void bind(Handle socket, uint16_t port);
void connect(Handle socket, uint16_t port, int timeoutMs);
std::array<uint32_t, 4> endpoints(Handle socket);
std::vector<uint8_t> read(Handle socket, size_t maximum, int timeoutMs);
void write(Handle socket, const uint8_t* bytes, size_t length, int timeoutMs);
void noDelay(Handle socket, bool enabled);
void reuseAddress(Handle socket, bool enabled);
void closeSocket(Handle socket);
Handle openUdp(Handle network, uint16_t port);
void sendUdp(Handle socket, uint16_t port, const uint8_t* bytes, size_t length);
Datagram receiveUdp(Handle socket, size_t maximum, int timeoutMs);
}
