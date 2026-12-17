#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <vector>

namespace videoanalyzer {

class RelayEngine {
public:
    static constexpr std::size_t kMaxClients = 12;
    static constexpr std::size_t kClientQueueBytes = 512 * 1024;
    static constexpr std::size_t kTotalQueueBytes = 4 * 1024 * 1024;

    struct ClientSnapshot {
        int64_t id = 0;
        int64_t connectedMs = 0;
        std::string ip;
        uint64_t sentBytes = 0;
        std::size_t queuedBytes = 0;
        std::optional<double> rttMs;
        std::optional<int64_t> sendLoss, sendRetrans, sendDrop;
    };
    struct Snapshot {
        bool running = false;
        int64_t elapsedMs = 0;
        uint64_t sentBytes = 0;
        std::size_t queuedBytes = 0;
        uint64_t acceptedClients = 0;
        uint64_t droppedClients = 0;
        std::vector<ClientSnapshot> clients;
    };
    struct Event {
        int64_t sequence, elapsedMs, wallMs;
        std::string kind, detail;
    };

    RelayEngine();
    ~RelayEngine();
    std::string start(const char* ipv4, int port, uint64_t network = 0,
                      std::string capturePath = {}, std::string capturePeer = {});
    void stop();
    bool running() const;
    void publish(const char* data, std::size_t size);
    void disconnect(int64_t id);
    Snapshot snapshot() const;
    std::vector<Event> events(int64_t after) const;

private:
    struct State;
    std::unique_ptr<State> state_;
};

}
