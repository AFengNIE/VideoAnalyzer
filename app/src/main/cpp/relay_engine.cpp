#include "relay_engine.h"

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#endif
#ifdef __ANDROID__
#include <time.h>
#endif
#include "srt.h"
#include "srt_udp.h"
#include "media_capture.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <deque>
#include <mutex>
#include <thread>
#include <string_view>
#include <utility>

namespace videoanalyzer {
namespace {

using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;
constexpr auto kBacklogLimit = 1500ms;
constexpr int kSocketBufferBytes = 256 * 1024;
constexpr int kDefaultPayloadBytes = 1316;
constexpr std::size_t kClientRefs = 512;
constexpr std::size_t kTotalRefs = 2048;
constexpr std::size_t kEventLimit = 512;
constexpr int kSendBurst = 16;
constexpr int kPollMs = 8;

int64_t age(Clock::time_point from) {
    return std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - from).count();
}

int64_t elapsedRealtimeMs() {
#ifdef __ANDROID__
    timespec now{};
    clock_gettime(CLOCK_BOOTTIME, &now);
    return now.tv_sec * 1000LL + now.tv_nsec / 1000000;
#else
    return age(Clock::time_point{});
#endif
}

struct Packet {
    Clock::time_point created;
    std::vector<char> bytes;
};

struct Client {
    SRTSOCKET socket = SRT_INVALID_SOCK;
    int sendPayload = kDefaultPayloadBytes;
    Clock::time_point connected;
    RelayEngine::ClientSnapshot stats;
    std::deque<std::shared_ptr<const Packet>> queue;
    std::size_t offset = 0;
    const char* closeReason = nullptr;
};

template <typename T>
bool setOption(SRTSOCKET socket, SRT_SOCKOPT option, const T& value) {
    return srt_setsockflag(socket, option, &value, sizeof(value)) != SRT_ERROR;
}

std::string socketError(const char* operation) {
    return std::string(operation) + ": " + srt_getlasterror_str();
}

} // namespace

struct RelayEngine::State {
    std::mutex lifecycle;
    mutable std::mutex mutex;
    std::atomic<bool> active{false};
    std::atomic<bool> stopRequested{false};
    std::thread worker;
    Clock::time_point started;
    Snapshot totals;
    std::vector<std::shared_ptr<Client>> clients;
    std::size_t references = 0;
    int64_t nextClient = 0;
    int64_t nextEvent = 0;
    std::deque<Event> history;
    std::deque<std::string> recentPeers;
    std::string capturePath, capturePeer;
    int64_t captureId = 0;
    MediaCapture capture;

    void event(const char* kind, std::string detail) {
        const auto wall = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::system_clock::now().time_since_epoch()).count();
        history.push_back({++nextEvent, elapsedRealtimeMs(), wall, kind, std::move(detail)});
        if (history.size() > kEventLimit) history.pop_front();
    }

    void retire(Client& client, const char* reason) {
        if (client.closeReason) return;
        totals.queuedBytes -= client.stats.queuedBytes;
        references -= client.queue.size();
        client.queue.clear();
        client.offset = 0;
        client.stats.queuedBytes = 0;
        client.closeReason = reason;
        if (std::string_view(reason) != "relay_stopped") ++totals.droppedClients;
        event("downstream_disconnected", std::to_string(client.stats.id) + " " +
              client.stats.ip + " " + reason);
    }

    void accept(SRTSOCKET listener) {
        for (std::size_t i = 0; i < kMaxClients; ++i) {
            sockaddr_in peer{};
            int size = sizeof(peer);
            const auto socket = srt_accept(listener, reinterpret_cast<sockaddr*>(&peer), &size);
            if (socket == SRT_INVALID_SOCK) return;

            const bool disabled = false;
            const linger discard{};
            if (!setOption(socket, SRTO_SNDSYN, disabled) || !setOption(socket, SRTO_LINGER, discard)) {
                {
                    std::lock_guard guard(mutex);
                    ++totals.droppedClients;
                    event("downstream_rejected", "socket_setup");
                }
                srt_close(socket);
                continue;
            }
            char address[INET_ADDRSTRLEN]{};
            inet_ntop(AF_INET, &peer.sin_addr, address, sizeof(address));
            auto client = std::make_shared<Client>();
            client->socket = socket;
            client->connected = Clock::now();
            client->stats.ip = address;
            int payload = 0;
            int length = sizeof(payload);
            if (srt_getsockflag(socket, SRTO_PAYLOADSIZE, &payload, &length) == 0 &&
                payload > 0) client->sendPayload = payload;
            {
                std::lock_guard guard(mutex);
                if (clients.size() < kMaxClients && !stopRequested.load()) {
                    client->stats.id = ++nextClient;
                    if (!capturePath.empty() && captureId == 0 &&
                        (capturePeer.empty() || capturePeer == address)) {
                        captureId = client->stats.id;
                        capture.open(capturePath);
                        event("downstream_capture_started", std::to_string(captureId) + " " + address);
                    }
                    ++totals.acceptedClients;
                    const bool seen = std::find(recentPeers.begin(), recentPeers.end(), address) != recentPeers.end();
                    const auto detail = std::to_string(client->stats.id) + " " + address;
                    event("downstream_connected", detail);
                    if (seen) event("downstream_peer_returned", detail);
                    else {
                        recentPeers.emplace_back(address);
                        if (recentPeers.size() > 64) recentPeers.pop_front();
                    }
                    clients.push_back(std::move(client));
                } else {
                    ++totals.droppedClients;
                    event("downstream_rejected", std::string(address) + " client_limit");
                }
            }
            if (client) srt_close(socket);
        }
    }

    void send(Client& client) {
        if (srt_getsockstate(client.socket) != SRTS_CONNECTED) {
            std::lock_guard guard(mutex);
            retire(client, "peer_closed");
            return;
        }
        for (int i = 0; i < kSendBurst && !stopRequested.load(); ++i) {
            std::shared_ptr<const Packet> packet;
            std::size_t offset;
            {
                std::lock_guard guard(mutex);
                if (client.queue.empty()) return;
                if (Clock::now() - client.queue.front()->created > kBacklogLimit) {
                    retire(client, "queue_timeout");
                    return;
                }
                packet = client.queue.front();
                offset = client.offset;
            }
            const auto amount = static_cast<int>(std::min(packet->bytes.size() - offset,
                static_cast<std::size_t>(client.sendPayload)));
            const int sent = srt_sendmsg(client.socket, packet->bytes.data() + offset, amount, -1, true);
            if (sent > 0 && client.stats.id == captureId) capture.append(packet->bytes.data() + offset, sent);
            if (sent == SRT_ERROR && srt_getlasterror(nullptr) == SRT_EASYNCSND) return;
            std::lock_guard guard(mutex);
            if (sent != amount) {
                retire(client, "send_error");
                return;
            }
            client.stats.sentBytes += static_cast<uint64_t>(sent);
            totals.sentBytes += static_cast<uint64_t>(sent);
            if (client.closeReason) return;
            client.offset += static_cast<std::size_t>(sent);
            // Charge the full referenced buffer until its final byte has been handed to SRT.
            if (client.offset == packet->bytes.size()) {
                client.stats.queuedBytes -= packet->bytes.size();
                totals.queuedBytes -= packet->bytes.size();
                --references;
                client.queue.pop_front();
                client.offset = 0;
            }
        }
    }

    void sample(Client& client) {
        SRT_TRACEBSTATS perf{};
        const bool ok = srt_bstats(client.socket, &perf, 0) == 0;
        std::lock_guard guard(mutex);
        if (client.closeReason) return;
        client.stats.rttMs.reset();
        client.stats.sendLoss.reset();
        client.stats.sendRetrans.reset();
        client.stats.sendDrop.reset();
        if (ok) {
            client.stats.rttMs = perf.msRTT;
            if (perf.pktSndLossTotal >= 0) client.stats.sendLoss = perf.pktSndLossTotal;
            if (perf.pktRetransTotal >= 0) client.stats.sendRetrans = perf.pktRetransTotal;
            if (perf.pktSndDropTotal >= 0) client.stats.sendDrop = perf.pktSndDropTotal;
            if (perf.pktSndDropTotal > 0) retire(client, "srt_send_drop");
        }
    }

    void reap(bool shutdown) {
        std::vector<SRTSOCKET> sockets;
        {
            std::lock_guard guard(mutex);
            clients.erase(std::remove_if(clients.begin(), clients.end(), [&](const auto& client) {
                if (shutdown) retire(*client, "relay_stopped");
                if (!client->closeReason) return false;
                sockets.push_back(client->socket);
                return true;
            }), clients.end());
        }
        for (const auto socket : sockets) srt_close(socket);
    }

    void run(SRTSOCKET listener, int poll) {
        auto nextStats = Clock::now() + 1s;
        while (!stopRequested.load()) {
            SRT_EPOLL_EVENT result{};
            const int count = srt_epoll_uwait(poll, &result, 1, kPollMs);
            if (count < 0 || (count > 0 && (result.events & SRT_EPOLL_ERR))) {
                std::lock_guard guard(mutex);
                event("output_listener_error", socketError("srt_epoll_uwait"));
                break;
            }
            reap(false);
            if (count > 0) accept(listener);
            std::vector<std::shared_ptr<Client>> current;
            {
                std::lock_guard guard(mutex);
                current = clients;
            }
            const bool collectStats = Clock::now() >= nextStats;
            for (const auto& client : current) {
                send(*client);
                if (collectStats) sample(*client);
            }
            if (collectStats) nextStats = Clock::now() + 1s;
        }
        active.store(false);
        reap(true);
        capture.close();
        srt_epoll_release(poll);
        srt_close(listener);
        srt_cleanup();
        std::lock_guard guard(mutex);
        totals.elapsedMs = age(started);
        event("output_listener_stopped", "");
    }
};

RelayEngine::RelayEngine() : state_(std::make_unique<State>()) {}
RelayEngine::~RelayEngine() { stop(); }

std::string RelayEngine::start(const char* ipv4, int port, uint64_t network,
                              std::string capturePath, std::string capturePeer) {
    auto& state = *state_;
    std::lock_guard lifecycle(state.lifecycle);
    if (state.active.load()) return "Output listener already active";
    if (state.worker.joinable()) state.worker.join();
    sockaddr_in endpoint{};
    endpoint.sin_family = AF_INET;
    if (!ipv4 || inet_pton(AF_INET, ipv4, &endpoint.sin_addr) != 1 || port < 1 || port > 65535) {
        return "Output listener requires a numeric IPv4 address and UDP port 1 to 65535";
    }
    endpoint.sin_port = htons(static_cast<uint16_t>(port));
    // Each listener owns a LibSRT startup reference, so closing one cannot release the other.
    if (srt_startup() == SRT_ERROR) return socketError("srt_startup");
    const auto listener = srt_create_socket();
    int poll = -1;
    auto fail = [&](std::string message) {
        if (poll >= 0) srt_epoll_release(poll);
        if (listener != SRT_INVALID_SOCK) srt_close(listener);
        srt_cleanup();
        return message;
    };
    if (listener == SRT_INVALID_SOCK) return fail(socketError("srt_create_socket"));
    const bool disabled = false;
    // LibSRT can keep the closed viewers' UDP multiplexer until its next cleanup pass.
    const bool reuseAddress = true;
    if (!setOption(listener, SRTO_REUSEADDR, reuseAddress) ||
        !setOption(listener, SRTO_RCVSYN, disabled) ||
        !setOption(listener, SRTO_SNDSYN, disabled) ||
        !setOption(listener, SRTO_TLPKTDROP, disabled) ||
        !setOption(listener, SRTO_SNDBUF, kSocketBufferBytes) ||
        !setOption(listener, SRTO_RCVBUF, kSocketBufferBytes)) {
        return fail(socketError("srt_setsockflag"));
    }
    const auto bindError = bindSrtUdp(listener, endpoint, network);
    if (!bindError.empty()) return fail("srt_bind output: " + bindError);
    if (srt_listen(listener, kMaxClients) == SRT_ERROR) return fail(socketError("srt_listen output"));
    poll = srt_epoll_create();
    const int mask = SRT_EPOLL_IN | SRT_EPOLL_ERR;
    if (poll < 0 || srt_epoll_add_usock(poll, listener, &mask) == SRT_ERROR) {
        return fail(socketError("srt_epoll output"));
    }
    {
        std::lock_guard guard(state.mutex);
        state.started = Clock::now();
        state.totals = {};
        state.references = 0;
        state.recentPeers.clear();
        state.capturePath = std::move(capturePath);
        state.capturePeer = std::move(capturePeer);
        state.captureId = 0;
        state.event("output_listener_started", std::to_string(port));
        state.stopRequested.store(false);
        state.active.store(true);
    }
    try {
        state.worker = std::thread(&State::run, &state, listener, poll);
    } catch (const std::exception& error) {
        state.active.store(false);
        return fail(error.what());
    }
    return {};
}

void RelayEngine::stop() {
    auto& state = *state_;
    std::lock_guard lifecycle(state.lifecycle);
    state.active.store(false);
    state.stopRequested.store(true);
    if (state.worker.joinable()) state.worker.join();
}

bool RelayEngine::running() const { return state_->active.load(); }

void RelayEngine::publish(const char* data, std::size_t size) {
    auto& state = *state_;
    if (!state.active.load() || !data || size == 0) return;
    std::lock_guard guard(state.mutex);
    if (!state.active.load()) return;
    std::size_t targets = 0;
    for (const auto& client : state.clients) {
        if (client->closeReason) continue;
        if (size > kClientQueueBytes - client->stats.queuedBytes || client->queue.size() >= kClientRefs) {
            state.retire(*client, "client_queue_limit");
        } else {
            ++targets;
        }
    }
    while (targets && (size * targets > kTotalQueueBytes - state.totals.queuedBytes ||
                      targets > kTotalRefs - state.references)) {
        Client* worst = nullptr;
        for (const auto& candidate : state.clients) {
            if (!candidate->closeReason && (!worst ||
                std::pair(candidate->stats.queuedBytes, candidate->queue.size()) >
                std::pair(worst->stats.queuedBytes, worst->queue.size()))) worst = candidate.get();
        }
        state.retire(*worst, "global_queue_limit");
        --targets;
    }
    if (!targets) return;
    // One media buffer per incoming message, shared across all current viewers.
    const auto packet = std::make_shared<const Packet>(Packet{Clock::now(), {data, data + size}});
    for (const auto& client : state.clients) {
        if (client->closeReason) continue;
        client->queue.push_back(packet);
        client->stats.queuedBytes += size;
        state.totals.queuedBytes += size;
        ++state.references;
    }
}

void RelayEngine::disconnect(int64_t id) {
    auto& state = *state_;
    std::lock_guard guard(state.mutex);
    for (const auto& client : state.clients) {
        if (client->stats.id == id) {
            state.retire(*client, "operator_disconnect");
            return;
        }
    }
}

RelayEngine::Snapshot RelayEngine::snapshot() const {
    auto& state = *state_;
    std::lock_guard guard(state.mutex);
    auto result = state.totals;
    result.running = state.active.load();
    if (result.running) result.elapsedMs = age(state.started);
    for (const auto& client : state.clients) {
        if (client->closeReason) continue;
        auto copy = client->stats;
        copy.connectedMs = age(client->connected);
        result.clients.push_back(std::move(copy));
    }
    return result;
}

std::vector<RelayEngine::Event> RelayEngine::events(int64_t after) const {
    auto& state = *state_;
    std::lock_guard guard(state.mutex);
    std::vector<Event> result;
    if (!state.history.empty() && after + 1 < state.history.front().sequence) {
        auto oldest = state.history.front();
        oldest.kind = "relay_event_overflow";
        oldest.detail = std::to_string(oldest.sequence - after - 1);
        --oldest.sequence;
        result.push_back(std::move(oldest));
    }
    for (const auto& item : state.history) {
        if (item.sequence > after) result.push_back(item);
    }
    return result;
}
}
