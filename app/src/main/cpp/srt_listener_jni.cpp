#include <jni.h>

#include <arpa/inet.h>
#include <syslog.h>

#include <utility>
#include <limits>
#include <cstdint>
#include <chrono>

#include "srt.h"
#include "srt_udp.h"
#include "quality_monitor.h"
#include "relay_bridge.h"
#include "media_capture.h"

#ifdef VIDEOANALYZER_LIVE_DECODE
#include <android/log.h>
#include <memory>
#include "live_decode.h"
#include "video_preview.h"
#endif
#ifdef VIDEOANALYZER_AUDIO
#include "audio_playback.h"
#endif

namespace {

// SrtListener serializes every call on its background worker.
SRTSOCKET listenerSocket = SRT_INVALID_SOCK;
SRTSOCKET callerSocket = SRT_INVALID_SOCK;
int pollId = -1;
bool outgoing = false;
bool outgoingConnecting = false;
sockaddr_in outgoingTarget{};
std::chrono::steady_clock::time_point connectDeadline{};

constexpr int kPollTimeoutMs = 100;
constexpr int kReceiveBatch = 64;
const int kSocketEvents = SRT_EPOLL_IN | SRT_EPOLL_ERR;
constexpr int kConnectTimeoutMs = 4000;

struct ReceiveStats {
    jlong messages = 0;
    jlong bytes = 0;
    char callerAddress[INET_ADDRSTRLEN]{};
    int callerPort = 0;
    int streamIdLength = -1;
};

ReceiveStats stats;
unsigned int sessionId = 0;
bool reconnected = false;
bool firstMessage = true;
int64_t receivedRetransmissions = 0;
std::string captureDirectory;
videoanalyzer::MediaCapture receiveCapture;

#ifdef VIDEOANALYZER_LIVE_DECODE
std::unique_ptr<LiveDecodeSession> decoder;
std::unique_ptr<LiveDecodeSession> retiringDecoder;

void startPreviewDecoder() {
    if (decoder || retiringDecoder || !videoanalyzer::relayPreviewAllowed()) return;
    try {
        decoder = std::make_unique<LiveDecodeSession>(sessionId, stats.callerAddress,
            outgoing ? videoanalyzer::capturePath(captureDirectory, "caller-avio.ts") : "");
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_ERROR, "VideoAnalyzerDecode",
                            "cannot start decode worker: %s", error.what());
    }
}

void retirePreviewDecoder() {
    if (!decoder) return;
    decoder->requestStop();
    retiringDecoder = std::move(decoder);
}

void reconcilePreview() {
    if (retiringDecoder && retiringDecoder->finished()) retiringDecoder.reset();
    if (!videoanalyzer::relayPreviewAllowed()) retirePreviewDecoder();
    else if (videoanalyzer::relayActive() && stats.callerAddress[0] != '\0') startPreviewDecoder();
}
#endif

void throwSrtError(JNIEnv* env, int code, const char* operation, const char* message) {
    jclass type = env->FindClass("com/example/videoanalyzer/SrtException");
    if (!type) return;

    jmethodID constructor = env->GetMethodID(
        type, "<init>", "(ILjava/lang/String;Ljava/lang/String;)V");
    if (!constructor) return;

    jstring javaOperation = env->NewStringUTF(operation);
    if (!javaOperation) return;
    jstring javaMessage = env->NewStringUTF(message);
    if (!javaMessage) return;
    jobject error = env->NewObject(type, constructor, code, javaOperation, javaMessage);
    if (error) env->Throw(static_cast<jthrowable>(error));
}

void throwLastSrtError(JNIEnv* env, const char* operation) {
    const int code = srt_getlasterror(nullptr);
    throwSrtError(env, code, operation, srt_getlasterror_str());
}

void failStart(JNIEnv* env, const char* operation, SRTSOCKET socket, const char* reason = nullptr) {
    if (reason) throwSrtError(env, SRT_ECONNSETUP, operation, reason);
    else throwLastSrtError(env, operation);
    if (pollId >= 0) srt_epoll_release(std::exchange(pollId, -1));
    if (socket != SRT_INVALID_SOCK) srt_close(socket);
    srt_cleanup();
}

void acceptCaller(JNIEnv* env) {
    sockaddr_in peer{};
    int peerLength = sizeof(peer);
    const SRTSOCKET socket = srt_accept(
        listenerSocket, reinterpret_cast<sockaddr*>(&peer), &peerLength);
    if (socket == SRT_INVALID_SOCK) {
        if (srt_getlasterror(nullptr) != SRT_EASYNCRCV) throwLastSrtError(env, "srt_accept");
        return;
    }
    callerSocket = socket;

    // Watch one caller at a time. A pending caller in the listener backlog
    // should not wake the receive loop while the current caller is active.
    if (srt_epoll_remove_usock(pollId, listenerSocket) == SRT_ERROR ||
        srt_epoll_add_usock(pollId, callerSocket, &kSocketEvents) == SRT_ERROR) {
        throwLastSrtError(env, "srt_epoll (caller)");
        return;
    }

    inet_ntop(AF_INET, &peer.sin_addr, stats.callerAddress, sizeof(stats.callerAddress));
    stats.callerPort = ntohs(peer.sin_port);
    quality::begin(++sessionId);
    firstMessage = true;
    quality::event("caller_connected", sessionId);
    if (videoanalyzer::relayActive()) {
        receiveCapture.open(videoanalyzer::capturePath(captureDirectory, "relay-input.ts"));
    }
    if (reconnected) quality::event("caller_reconnected", sessionId);
    reconnected = true;
    receivedRetransmissions = 0;

    // A Stream ID is caller-supplied and may contain credentials. Only its length
    // is retained. It does not select a stream or authorize the caller.
    char streamId[513]{};
    int streamIdLength = sizeof(streamId);
    if (srt_getsockflag(callerSocket, SRTO_STREAMID, streamId, &streamIdLength) == 0) {
        stats.streamIdLength = streamIdLength;
    }
#ifdef VIDEOANALYZER_LIVE_DECODE
    startPreviewDecoder();
#endif
}

void disconnectCaller(JNIEnv* env) {
    receiveCapture.close();
    const SRTSOCKET socket = std::exchange(callerSocket, SRT_INVALID_SOCK);
    quality::event("caller_disconnected", sessionId);
    srt_epoll_remove_usock(pollId, socket);
    srt_close(socket);
#ifdef VIDEOANALYZER_LIVE_DECODE
    if (videoanalyzer::relayActive()) retirePreviewDecoder();
    else if (decoder) {
        decoder->finish();
        decoder.reset();
    }
#endif
    stats.callerAddress[0] = '\0';
    stats.callerPort = 0;
    stats.streamIdLength = -1;
    if (outgoing) {
        throwSrtError(env, SRT_ECONNLOST, "srt_recvmsg", "远端 SRT 已断开，可以重新连接");
        return;
    }
    if (srt_epoll_add_usock(pollId, listenerSocket, &kSocketEvents) == SRT_ERROR) {
        throwLastSrtError(env, "srt_epoll_add_usock (listener)");
    }
}

void receiveMessages(JNIEnv* env, int events) {
    char buffer[64 * 1024];
    // Limit each batch so a busy caller cannot starve a queued stop.
    for (int i = 0; i < kReceiveBatch; ++i) {
        const int received = srt_recvmsg(callerSocket, buffer, sizeof(buffer));
        if (received > 0) {
            receiveCapture.append(buffer, received);
            if (firstMessage) {
                firstMessage = false;
                quality::event("srt_first_media_message", sessionId);
            }
            ++stats.messages;
            stats.bytes += received;
            if (!outgoing) videoanalyzer::relayPublish(buffer, static_cast<std::size_t>(received));
#ifdef VIDEOANALYZER_LIVE_DECODE
            if (decoder) decoder->append(buffer, received);
#endif
            continue;
        }
        if (received == 0 || (events & SRT_EPOLL_ERR) != 0 ||
            srt_getlasterror(nullptr) != SRT_EASYNCRCV) {
            disconnectCaller(env);
        }
        return;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_example_videoanalyzer_NativeSrt_version(JNIEnv*, jobject) {
    return static_cast<jint>(srt_getversion());
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeSrt_configureCapture(JNIEnv* env, jobject, jstring path) {
    captureDirectory.clear();
    if (!path) return;
    if (const char* text = env->GetStringUTFChars(path, nullptr)) {
        captureDirectory = text;
        env->ReleaseStringUTFChars(path, text);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeSrt_start(
    JNIEnv* env, jobject, jstring address, jint port, jlong network) {
    if (listenerSocket != SRT_INVALID_SOCK || outgoing) {
        throwSrtError(env, SRT_EINVOP, "start", "An SRT receive session is already active");
        return;
    }
    if (port < 1 || port > 65535) {
        throwSrtError(env, SRT_EINVPARAM, "bind", "UDP port must be between 1 and 65535");
        return;
    }

    sockaddr_in endpoint{};
    endpoint.sin_family = AF_INET;
    endpoint.sin_port = htons(static_cast<uint16_t>(port));
    const char* host = env->GetStringUTFChars(address, nullptr);
    if (!host) return;
    const int parsed = inet_pton(AF_INET, host, &endpoint.sin_addr);
    env->ReleaseStringUTFChars(address, host);
    if (parsed != 1) {
        throwSrtError(env, SRT_EINVPARAM, "bind", "Enter a numeric IPv4 address");
        return;
    }

    if (srt_startup() == SRT_ERROR) {
        throwLastSrtError(env, "srt_startup");
        return;
    }
    srt_setloglevel(LOG_ERR);
    const SRTSOCKET socket = srt_create_socket();
    if (socket == SRT_INVALID_SOCK) {
        failStart(env, "srt_create_socket", socket);
        return;
    }

    const bool disabled = false;
    if (srt_setsockflag(socket, SRTO_REUSEADDR, &disabled, sizeof(disabled)) == SRT_ERROR ||
        srt_setsockflag(socket, SRTO_RCVSYN, &disabled, sizeof(disabled)) == SRT_ERROR) {
        failStart(env, "srt_setsockflag", socket);
        return;
    }
    const auto bindError = videoanalyzer::bindSrtUdp(socket, endpoint, static_cast<uint64_t>(network));
    if (!bindError.empty()) {
        failStart(env, "srt_bind", socket, bindError.c_str());
        return;
    }
    if (srt_listen(socket, 1) == SRT_ERROR) {
        failStart(env, "srt_listen", socket);
        return;
    }
    pollId = srt_epoll_create();
    if (pollId == SRT_ERROR ||
        srt_epoll_add_usock(pollId, socket, &kSocketEvents) == SRT_ERROR) {
        failStart(env, "srt_epoll (listener)", socket);
        return;
    }
    stats = {};
    reconnected = false;
    quality::begin(0);
#ifdef VIDEOANALYZER_LIVE_DECODE
    resetVideoPreview();
#endif
#ifdef VIDEOANALYZER_AUDIO
    resetAudioStatus();
#endif
    listenerSocket = socket;
    quality::event("listener_started", port);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeSrt_startCaller(
    JNIEnv* env, jobject, jstring address, jint port, jint latencyMs, jlong network) {
    if (listenerSocket != SRT_INVALID_SOCK || outgoing) {
        throwSrtError(env, SRT_EINVOP, "srt_connect", "An SRT receive session is already active");
        return;
    }
    if (port < 1 || port > 65535 || latencyMs < -1) {
        throwSrtError(env, SRT_EINVPARAM, "srt_connect", "Invalid port or latency");
        return;
    }

    sockaddr_in endpoint{};
    endpoint.sin_family = AF_INET;
    endpoint.sin_port = htons(static_cast<uint16_t>(port));
    const char* host = env->GetStringUTFChars(address, nullptr);
    if (!host) return;
    const int parsed = inet_pton(AF_INET, host, &endpoint.sin_addr);
    env->ReleaseStringUTFChars(address, host);
    const uint32_t firstOctet = ntohl(endpoint.sin_addr.s_addr) >> 24;
    if (parsed != 1 || firstOctet == 0 || firstOctet >= 224) {
        throwSrtError(env, SRT_EINVPARAM, "srt_connect", "请输入远端 SRT Listener 的单播 IPv4 地址");
        return;
    }

    if (srt_startup() == SRT_ERROR) {
        throwLastSrtError(env, "srt_startup");
        return;
    }
    srt_setloglevel(LOG_ERR);
    const SRTSOCKET socket = srt_create_socket();
    if (socket == SRT_INVALID_SOCK) {
        failStart(env, "srt_create_socket", socket);
        return;
    }

    // In LibSRT 1.5.7 RCVSYN controls both receive calls and the connect handshake.
    const bool disabled = false;
    if (srt_setsockflag(socket, SRTO_RCVSYN, &disabled, sizeof(disabled)) == SRT_ERROR ||
        srt_setsockflag(socket, SRTO_SNDSYN, &disabled, sizeof(disabled)) == SRT_ERROR ||
        srt_setsockflag(socket, SRTO_CONNTIMEO, &kConnectTimeoutMs, sizeof(kConnectTimeoutMs)) == SRT_ERROR ||
        (latencyMs >= 0 &&
         srt_setsockflag(socket, SRTO_LATENCY, &latencyMs, sizeof(latencyMs)) == SRT_ERROR)) {
        failStart(env, "srt_setsockflag (Caller)", socket);
        return;
    }

    const int connectEvents = kSocketEvents | SRT_EPOLL_CONNECT;
    if (network != 0) {
        sockaddr_in local{};
        local.sin_family = AF_INET;
        const auto bindError = videoanalyzer::bindSrtUdp(socket, local, static_cast<uint64_t>(network));
        if (!bindError.empty()) {
            failStart(env, "srt_bind (Caller Wi-Fi)", socket, bindError.c_str());
            return;
        }
    }
    pollId = srt_epoll_create();
    if (pollId == SRT_ERROR ||
        srt_epoll_add_usock(pollId, socket, &connectEvents) == SRT_ERROR) {
        failStart(env, "srt_epoll (Caller)", socket);
        return;
    }
    if (srt_connect(socket, reinterpret_cast<const sockaddr*>(&endpoint), sizeof(endpoint)) == SRT_ERROR) {
        failStart(env, "srt_connect", socket);
        return;
    }

    stats = {};
    quality::begin(0);
#ifdef VIDEOANALYZER_LIVE_DECODE
    resetVideoPreview();
#endif
#ifdef VIDEOANALYZER_AUDIO
    resetAudioStatus();
#endif
    callerSocket = socket;
    outgoing = true;
    outgoingConnecting = true;
    outgoingTarget = endpoint;
    connectDeadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(kConnectTimeoutMs + 1000);
    quality::event("outgoing_connecting", port);
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_example_videoanalyzer_NativeSrt_quality(JNIEnv* env, jobject) {
    const double unavailable = std::numeric_limits<double>::quiet_NaN();
    const bool connected = callerSocket != SRT_INVALID_SOCK && !outgoingConnecting;
    const bool active = listenerSocket != SRT_INVALID_SOCK || outgoing;
    const double connectionState = outgoingConnecting ? 3.0 : connected ? 2.0 : active ? 1.0 : 0.0;
    jdouble values[] = {connectionState,
        connected ? double(sessionId) : 0.0, unavailable, unavailable, unavailable, unavailable,
        unavailable, unavailable, unavailable};
    SRT_TRACEBSTATS perf{};
    // Sole trace reader. LibSRT 1.5.7 exposes receive retransmissions as an interval count.
    // Loss counts sequence gaps, drop counts final SRT discards, NAK counts control packets.
    if (connected && srt_bstats(callerSocket, &perf, 1) == 0) {
        if (perf.pktRcvRetrans >= 0) {
            receivedRetransmissions += perf.pktRcvRetrans;
            values[3] = receivedRetransmissions;
        }
        values[2] = perf.pktRcvLossTotal;
        values[4] = perf.pktRcvDropTotal;
        values[5] = perf.pktSentNAKTotal;
        values[6] = perf.msRTT;
        values[7] = perf.mbpsRecvRate;
        values[8] = perf.msRcvBuf;
    }
    jdoubleArray result = env->NewDoubleArray(9);
    if (result) env->SetDoubleArrayRegion(result, 0, 9, values);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_videoanalyzer_NativeSrt_poll(JNIEnv* env, jobject) {
#ifdef VIDEOANALYZER_LIVE_DECODE
    reconcilePreview();
#endif
    SRT_EPOLL_EVENT event{};
    const int ready = srt_epoll_uwait(pollId, &event, 1, kPollTimeoutMs);
    if (ready == SRT_ERROR) {
        throwLastSrtError(env, "srt_epoll_uwait");
        return;
    }
    if (outgoingConnecting) {
        const auto state = srt_getsockstate(callerSocket);
        const bool failed = ready > 0 && event.fd == callerSocket && (event.events & SRT_EPOLL_ERR);
        if (failed || state == SRTS_BROKEN || state == SRTS_CLOSED || state == SRTS_NONEXIST ||
            (state != SRTS_CONNECTED && std::chrono::steady_clock::now() >= connectDeadline)) {
            const int reason = srt_getrejectreason(callerSocket);
            quality::event("outgoing_connect_failed", reason);
            throwSrtError(env, SRT_ECONNFAIL, "srt_connect",
                reason == SRT_REJ_UNKNOWN ? "连接超时或远端不可达" : srt_rejectreason_str(reason));
            return;
        }
        if (state != SRTS_CONNECTED) return;
        if (srt_epoll_update_usock(pollId, callerSocket, &kSocketEvents) == SRT_ERROR) {
            throwLastSrtError(env, "srt_epoll_update_usock (Caller)");
            return;
        }
        outgoingConnecting = false;
        inet_ntop(AF_INET, &outgoingTarget.sin_addr, stats.callerAddress, sizeof(stats.callerAddress));
        stats.callerPort = ntohs(outgoingTarget.sin_port);
        receivedRetransmissions = 0;
        quality::begin(++sessionId);
        firstMessage = true;
        quality::event("outgoing_connected", sessionId);
        receiveCapture.open(videoanalyzer::capturePath(captureDirectory, "caller-input.ts"));
#ifdef VIDEOANALYZER_LIVE_DECODE
        startPreviewDecoder();
#endif
        return;
    }
    if (ready > 0 && event.fd == callerSocket) {
        receiveMessages(env, event.events);
    } else if (ready > 0 && event.fd == listenerSocket) {
        if ((event.events & SRT_EPOLL_ERR) != 0) {
            throwSrtError(env, SRT_ESCLOSED, "listen", "The listener socket closed unexpectedly");
        } else {
            acceptCaller(env);
        }
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_example_videoanalyzer_NativeSrt_snapshot(JNIEnv* env, jobject) {
    jclass type = env->FindClass("com/example/videoanalyzer/SrtStats");
    if (!type) return nullptr;
    jmethodID constructor = env->GetMethodID(type, "<init>", "(Ljava/lang/String;IIJJ)V");
    if (!constructor) return nullptr;
    const jstring callerAddress = env->NewStringUTF(stats.callerAddress);
    if (!callerAddress) return nullptr;
    return env->NewObject(type, constructor, callerAddress, stats.callerPort,
                          stats.streamIdLength, stats.messages, stats.bytes);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_videoanalyzer_NativeSrt_stop(JNIEnv* env, jobject) {
    if (listenerSocket == SRT_INVALID_SOCK && !outgoing) return JNI_FALSE;
    if (callerSocket != SRT_INVALID_SOCK && !outgoingConnecting) {
        quality::event("caller_disconnected", sessionId);
    }
    quality::event(outgoing ? "outgoing_stopped" : "listener_stopped");
    outgoing = false;
    outgoingConnecting = false;
    receiveCapture.close();

#ifdef VIDEOANALYZER_LIVE_DECODE
    decoder.reset();
    retiringDecoder.reset();
#endif
    if (srt_epoll_release(std::exchange(pollId, -1)) == SRT_ERROR) {
        throwLastSrtError(env, "srt_epoll_release");
    }
    if (callerSocket != SRT_INVALID_SOCK &&
        srt_close(std::exchange(callerSocket, SRT_INVALID_SOCK)) == SRT_ERROR &&
        !env->ExceptionCheck()) {
        throwLastSrtError(env, "srt_close (caller)");
    }
    const SRTSOCKET socket = std::exchange(listenerSocket, SRT_INVALID_SOCK);
    if (socket != SRT_INVALID_SOCK && srt_close(socket) == SRT_ERROR && !env->ExceptionCheck()) {
        throwLastSrtError(env, "srt_close (listener)");
    }
    if (srt_cleanup() == SRT_ERROR && !env->ExceptionCheck()) {
        throwLastSrtError(env, "srt_cleanup");
    }
    return JNI_TRUE;
}
