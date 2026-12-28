#include "usb_ip.h"
extern "C" {
#include "lwip/init.h"
#include "lwip/netif.h"
#include "lwip/ip4.h"
#include "lwip/ip4_frag.h"
#include "lwip/tcp.h"
#include "lwip/udp.h"
#include "lwip/timeouts.h"
#include "lwip/priv/tcp_priv.h"
}
#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <fcntl.h>
#include <unistd.h>
#include <time.h>

extern "C" uint32_t sys_now(void) {
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    return static_cast<uint32_t>(now.tv_sec * 1000ULL + now.tv_nsec / 1000000);
}
extern "C" uint32_t hicar_random(void) {
    static int randomFd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    uint32_t value;
    if (randomFd < 0 || ::read(randomFd, &value, sizeof(value)) != sizeof(value)) abort();
    return value;
}
namespace hicar {
namespace {
using Clock = std::chrono::steady_clock;
struct Network {
    Handle id;
    uint32_t local, peer;
    netif interface{};
    bool closed = false;
    std::deque<std::vector<uint8_t>> outgoing;
    std::condition_variable changed;
};
enum class Kind { Tcp, Listener, Udp };
struct Socket {
    Handle id;
    std::shared_ptr<Network> network;
    Kind kind = Kind::Tcp;
    tcp_pcb* tcp = nullptr;
    udp_pcb* udp = nullptr;
    bool closed = false, eof = false, connected = false, failed = false;
    uint32_t local = 0, peer = 0;
    uint16_t localPort = 0, peerPort = 0;
    size_t readOffset = 0;
    std::deque<std::vector<uint8_t>> incoming;
    std::deque<Datagram> datagrams;
    size_t datagramBytes = 0;
    std::deque<Handle> accepted;
    std::condition_variable changed;
};
// NO_SYS lwIP is always entered under this mutex: USB input, timers, and every
// socket operation. Blocking application calls release it while waiting.
std::mutex core;
std::shared_ptr<Network> activeNetwork;
std::unordered_map<Handle, std::shared_ptr<Socket>> sockets;
Handle nextId = 1;
bool initialized = false;

ip_addr_t address(uint32_t host) {
    ip_addr_t value{};
    IP_SET_TYPE_VAL(value, IPADDR_TYPE_V4);
    ip4_addr_set_u32(ip_2_ip4(&value), lwip_htonl(host));
    return value;
}
std::shared_ptr<Network> networkFor(Handle id) {
    if (!activeNetwork || activeNetwork->id != id || activeNetwork->closed) throw Error("USB network is closed");
    return activeNetwork;
}
std::shared_ptr<Socket> socketFor(Handle id) {
    auto found = sockets.find(id);
    if (found == sockets.end() || found->second->closed || found->second->network->closed) throw Error("USB socket is closed");
    return found->second;
}
void check(err_t result, const char* message) { if (result != ERR_OK) throw Error(message); }
Clock::time_point deadline(int timeout) {
    return timeout <= 0 ? Clock::time_point::max() : Clock::now() + std::chrono::milliseconds(timeout);
}
template<typename Predicate> void wait(std::unique_lock<std::mutex>& lock, Socket& s,
                                      Clock::time_point until, Predicate ready) {
    while (!ready()) {
        if (s.closed || s.network->closed || s.failed) throw Error("USB connection ended");
        if (until == Clock::time_point::max()) s.changed.wait(lock);
        else if (s.changed.wait_until(lock, until) == std::cv_status::timeout && !ready()) throw Error("USB socket timed out", true);
    }
    if (s.closed || s.network->closed) throw Error("USB socket is closed");
}
void captureEndpoints(Socket& s) {
    s.local = s.network->local;
    if (s.tcp) {
        s.localPort = s.tcp->local_port;
        s.peer = lwip_ntohl(ip4_addr_get_u32(ip_2_ip4(&s.tcp->remote_ip)));
        s.peerPort = s.tcp->remote_port;
    } else if (s.udp) s.localPort = s.udp->local_port;
}
err_t emit(netif* interface, pbuf* packet, const ip4_addr_t*) {
    auto* n = static_cast<Network*>(interface->state);
    if (n->closed || n->outgoing.size() >= 512 || packet->tot_len > 1500) return ERR_MEM;
    std::vector<uint8_t> bytes(packet->tot_len);
    pbuf_copy_partial(packet, bytes.data(), packet->tot_len, 0);
    n->outgoing.push_back(std::move(bytes));
    n->changed.notify_one();
    return ERR_OK;
}
err_t initializeInterface(netif* interface) {
    interface->name[0] = 'u'; interface->name[1] = 's';
    interface->mtu = 1500;
    interface->output = emit;
    return ERR_OK;
}
void failed(void* arg, err_t) {
    auto& s = *static_cast<Socket*>(arg);
    s.tcp = nullptr; s.failed = true;
    s.changed.notify_all();
}
err_t received(void* arg, tcp_pcb*, pbuf* packet, err_t error) {
    auto& s = *static_cast<Socket*>(arg);
    if (!packet) { s.eof = true; s.changed.notify_all(); return ERR_OK; }
    if (error != ERR_OK) return error;
    std::vector<uint8_t> bytes(packet->tot_len);
    pbuf_copy_partial(packet, bytes.data(), packet->tot_len, 0);
    s.incoming.push_back(std::move(bytes));
    pbuf_free(packet);
    // Advertise receive credit only after the application actually reads it.
    s.changed.notify_all();
    return ERR_OK;
}
err_t sent(void* arg, tcp_pcb*, u16_t) { static_cast<Socket*>(arg)->changed.notify_all(); return ERR_OK; }
void attach(Socket& s) {
    tcp_arg(s.tcp, &s); tcp_err(s.tcp, failed); tcp_recv(s.tcp, received); tcp_sent(s.tcp, sent);
}
err_t connected(void* arg, tcp_pcb*, err_t result) {
    auto& s = *static_cast<Socket*>(arg);
    s.connected = result == ERR_OK; s.failed = result != ERR_OK;
    captureEndpoints(s); s.changed.notify_all();
    return ERR_OK;
}
err_t accepted(void* arg, tcp_pcb* pcb, err_t error) {
    auto& listener = *static_cast<Socket*>(arg);
    if (error != ERR_OK || listener.closed || sockets.size() >= 128) return ERR_MEM;
    auto s = std::make_shared<Socket>();
    s->id = nextId++; s->network = listener.network; s->tcp = pcb; s->connected = true;
    attach(*s); captureEndpoints(*s);
    sockets.emplace(s->id, s);
    tcp_backlog_delayed(pcb);
    listener.accepted.push_back(s->id);
    listener.changed.notify_all();
    return ERR_OK;
}
void udpReceived(void* arg, udp_pcb*, pbuf* packet, const ip_addr_t* source, u16_t port) {
    auto& s = *static_cast<Socket*>(arg);
    if (lwip_ntohl(ip4_addr_get_u32(ip_2_ip4(source))) == s.network->peer &&
        s.datagrams.size() < 128 && s.datagramBytes + packet->tot_len <= 1024 * 1024) {
        Datagram datagram{s.network->peer, port, std::vector<uint8_t>(packet->tot_len)};
        pbuf_copy_partial(packet, datagram.bytes.data(), packet->tot_len, 0);
        s.datagramBytes += packet->tot_len;
        s.datagrams.push_back(std::move(datagram));
        s.changed.notify_all();
    }
    pbuf_free(packet);
}
void closeLocked(const std::shared_ptr<Socket>& s, bool abortConnection) {
    if (s->closed) return;
    s->closed = true;
    if (s->tcp) {
        auto pcb = s->tcp;
        tcp_arg(pcb, nullptr);
        if (s->kind == Kind::Listener) tcp_accept(pcb, nullptr);
        else { tcp_recv(pcb, nullptr); tcp_err(pcb, nullptr); tcp_sent(pcb, nullptr); tcp_poll(pcb, nullptr, 0); }
        s->tcp = nullptr;
        if (s->kind != Kind::Listener && abortConnection) tcp_abort(pcb);
        else if (tcp_close(pcb) != ERR_OK) tcp_abort(pcb);
    }
    if (s->udp) { udp_remove(s->udp); s->udp = nullptr; }
    for (auto id : s->accepted) {
        auto it = sockets.find(id);
        if (it != sockets.end()) { auto child = it->second; closeLocked(child, true); sockets.erase(id); }
    }
    s->accepted.clear(); s->changed.notify_all();
}
std::shared_ptr<Socket> makeSocket(Handle network) {
    if (sockets.size() >= 128) throw Error("Too many USB sockets");
    auto s = std::make_shared<Socket>();
    s->id = nextId++; s->network = networkFor(network); s->local = s->network->local;
    sockets.emplace(s->id, s);
    return s;
}
} // namespace

Handle openNetwork(uint32_t local, uint32_t peer, uint32_t mask) {
    std::lock_guard<std::mutex> lock(core);
    if (activeNetwork) throw Error("A USB network is already active");
    if (!initialized) { lwip_init(); initialized = true; }
    auto n = std::make_shared<Network>();
    n->id = nextId++; n->local = local; n->peer = peer;
    auto ip = address(local), gateway = address(peer), netmask = address(mask);
    if (!netif_add(&n->interface, ip_2_ip4(&ip), ip_2_ip4(&netmask), ip_2_ip4(&gateway), n.get(), initializeInterface, ip4_input))
        throw Error("Could not initialize USB IP stack");
    netif_set_default(&n->interface); netif_set_up(&n->interface); netif_set_link_up(&n->interface);
    activeNetwork = n;
    return n->id;
}
void closeNetwork(Handle id) {
    std::lock_guard<std::mutex> lock(core);
    if (!activeNetwork || activeNetwork->id != id) return;
    auto n = activeNetwork; n->closed = true;
    // Queued application calls retain shared references until their waits wake.
    std::vector<Handle> ids;
    for (auto& entry : sockets) if (entry.second->network == n) ids.push_back(entry.first);
    for (auto socketId : ids) {
        auto found = sockets.find(socketId);
        if (found != sockets.end()) { auto s = found->second; closeLocked(s, true); sockets.erase(socketId); }
    }
    // Also reclaim detached graceful-close/TIME_WAIT PCBs before reusing addresses.
    while (tcp_active_pcbs) tcp_abort(tcp_active_pcbs);
    while (tcp_tw_pcbs) tcp_abort(tcp_tw_pcbs);
    // Partial IP datagrams from a disconnected phone must never be completed
    // with fragments arriving in a later session that reuses the same address.
    for (int age = 0; age <= IP_REASS_MAXAGE; ++age) ip_reass_tmr();
    netif_set_down(&n->interface); netif_remove(&n->interface);
    n->outgoing.clear(); n->changed.notify_all(); activeNetwork.reset();
}
void input(Handle id, const uint8_t* bytes, size_t length) {
    std::lock_guard<std::mutex> lock(core);
    auto n = networkFor(id);
    if (length < 20 || length > 1500 || (bytes[0] >> 4) != 4) return;
    auto ipAt = [&](size_t p) { return (uint32_t(bytes[p]) << 24) | (uint32_t(bytes[p+1]) << 16) | (uint32_t(bytes[p+2]) << 8) | bytes[p+3]; };
    if (ipAt(12) != n->peer || ipAt(16) != n->local) return;
    pbuf* p = pbuf_alloc(PBUF_RAW, static_cast<u16_t>(length), PBUF_RAM);
    if (!p) throw Error("USB IP receive allocation failed");
    pbuf_take(p, bytes, static_cast<u16_t>(length));
    if (n->interface.input(p, &n->interface) != ERR_OK) pbuf_free(p);
}
void tick(Handle id) { std::lock_guard<std::mutex> lock(core); networkFor(id); sys_check_timeouts(); }
std::vector<uint8_t> output(Handle id, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core);
    auto n = networkFor(id);
    if (n->outgoing.empty() && !n->closed) n->changed.wait_for(lock, std::chrono::milliseconds(timeoutMs), [&] { return n->closed || !n->outgoing.empty(); });
    if (n->closed) throw Error("USB network is closed");
    if (n->outgoing.empty()) return {};
    auto packet = std::move(n->outgoing.front()); n->outgoing.pop_front(); return packet;
}
Handle openTcp(Handle id) {
    std::lock_guard<std::mutex> lock(core);
    auto s = makeSocket(id); s->tcp = tcp_new_ip_type(IPADDR_TYPE_V4);
    if (!s->tcp) { sockets.erase(s->id); throw Error("USB TCP allocation failed"); }
    attach(*s); return s->id;
}
void bind(Handle id, uint16_t port) {
    std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
    if (!s->tcp || s->connected || s->kind != Kind::Tcp) throw Error("Invalid USB TCP bind");
    auto local = address(s->local); check(tcp_bind(s->tcp, &local, port), "USB TCP bind failed");
    captureEndpoints(*s);
}
Handle listen(Handle network, uint16_t port) {
    auto id = openTcp(network);
    try {
        bind(id, port);
        std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
        err_t error;
        auto* pcb = tcp_listen_with_backlog_and_err(s->tcp, 8, &error);
        check(error, "USB TCP listen failed");
        s->tcp = pcb; s->kind = Kind::Listener;
        tcp_arg(pcb, s.get()); tcp_accept(pcb, accepted);
        return id;
    } catch (...) { closeSocket(id); throw; }
}
Handle accept(Handle id, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core); auto s = socketFor(id);
    if (s->kind != Kind::Listener) throw Error("USB socket is not listening");
    wait(lock, *s, deadline(timeoutMs), [&] { return !s->accepted.empty(); });
    auto child = s->accepted.front(); s->accepted.pop_front();
    auto acceptedSocket = socketFor(child);
    if (acceptedSocket->tcp) tcp_backlog_accepted(acceptedSocket->tcp);
    return child;
}
void connect(Handle id, uint16_t port, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core); auto s = socketFor(id);
    if (s->kind != Kind::Tcp || s->connected || !s->tcp) throw Error("Invalid USB TCP connect");
    auto peer = address(s->network->peer);
    check(tcp_connect(s->tcp, &peer, port, connected), "USB TCP connect failed");
    captureEndpoints(*s);
    wait(lock, *s, deadline(timeoutMs), [&] { return s->connected; });
}
std::array<uint32_t, 4> endpoints(Handle id) {
    std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
    return {s->local, s->localPort, s->peer, s->peerPort};
}
std::vector<uint8_t> read(Handle id, size_t maximum, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core); auto s = socketFor(id);
    wait(lock, *s, deadline(timeoutMs), [&] { return !s->incoming.empty() || s->eof; });
    if (s->incoming.empty()) return {};
    auto& front = s->incoming.front(); auto count = std::min(maximum, front.size() - s->readOffset);
    std::vector<uint8_t> bytes(front.begin() + s->readOffset, front.begin() + s->readOffset + count);
    s->readOffset += count;
    if (s->readOffset == front.size()) { s->incoming.pop_front(); s->readOffset = 0; }
    if (s->tcp) { tcp_recved(s->tcp, static_cast<u16_t>(count)); tcp_output(s->tcp); }
    return bytes;
}
void write(Handle id, const uint8_t* bytes, size_t length, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core); auto s = socketFor(id);
    auto until = deadline(timeoutMs);
    if (!s->connected || s->kind != Kind::Tcp) throw Error("USB TCP is not connected");
    size_t offset = 0;
    while (offset < length) {
        wait(lock, *s, until, [&] { return s->tcp && tcp_sndbuf(s->tcp) > 0; });
        auto count = static_cast<u16_t>(std::min<size_t>({length - offset, tcp_sndbuf(s->tcp), 32768}));
        auto error = tcp_write(s->tcp, bytes + offset, count, TCP_WRITE_FLAG_COPY);
        if (error == ERR_MEM) {
            // Queue limits can be reached before the byte limit. Wait for ACKs
            // or the next timer tick; never spin with the core mutex held.
            if (Clock::now() >= until) throw Error("USB TCP write timed out", true);
            s->changed.wait_for(lock, std::chrono::milliseconds(20));
            continue;
        }
        check(error, "USB TCP write failed"); offset += count; tcp_output(s->tcp);
    }
}
void noDelay(Handle id, bool enabled) {
    std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
    if (s->tcp && s->kind == Kind::Tcp) { if (enabled) tcp_nagle_disable(s->tcp); else tcp_nagle_enable(s->tcp); }
}
void reuseAddress(Handle id, bool enabled) {
    std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
    if (!s->tcp || s->kind != Kind::Tcp) throw Error("Invalid USB TCP option");
    if (enabled) ip_set_option(s->tcp, SOF_REUSEADDR); else ip_reset_option(s->tcp, SOF_REUSEADDR);
}
void closeSocket(Handle id) {
    std::lock_guard<std::mutex> lock(core);
    auto it = sockets.find(id); if (it == sockets.end()) return;
    auto s = it->second; closeLocked(s, false); sockets.erase(id);
}
Handle openUdp(Handle network, uint16_t port) {
    std::lock_guard<std::mutex> lock(core); auto s = makeSocket(network); s->kind = Kind::Udp;
    s->udp = udp_new_ip_type(IPADDR_TYPE_V4);
    if (!s->udp) { sockets.erase(s->id); throw Error("USB UDP allocation failed"); }
    auto local = address(s->local);
    auto error = udp_bind(s->udp, &local, port);
    if (error != ERR_OK) { udp_remove(s->udp); sockets.erase(s->id); throw Error("USB UDP bind failed"); }
    udp_recv(s->udp, udpReceived, s.get()); captureEndpoints(*s); return s->id;
}
void sendUdp(Handle id, uint16_t port, const uint8_t* bytes, size_t length) {
    std::lock_guard<std::mutex> lock(core); auto s = socketFor(id);
    if (s->kind != Kind::Udp || length > 65507) throw Error("Invalid USB UDP datagram");
    auto* p = pbuf_alloc(PBUF_TRANSPORT, static_cast<u16_t>(length), PBUF_RAM);
    if (!p) throw Error("USB UDP allocation failed");
    pbuf_take(p, bytes, static_cast<u16_t>(length)); auto peer = address(s->network->peer);
    auto result = udp_sendto(s->udp, p, &peer, port); pbuf_free(p); check(result, "USB UDP send failed");
}
Datagram receiveUdp(Handle id, size_t maximum, int timeoutMs) {
    std::unique_lock<std::mutex> lock(core); auto s = socketFor(id);
    if (s->kind != Kind::Udp) throw Error("USB socket is not UDP");
    wait(lock, *s, deadline(timeoutMs), [&] { return !s->datagrams.empty(); });
    auto packet = std::move(s->datagrams.front()); s->datagrams.pop_front(); s->datagramBytes -= packet.bytes.size();
    if (packet.bytes.size() > maximum) packet.bytes.resize(maximum);
    return packet;
}
} // namespace hicar
