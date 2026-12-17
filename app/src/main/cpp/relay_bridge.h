#pragma once
#include <cstddef>

namespace videoanalyzer {
bool relayActive();
bool relayPreviewAllowed();
bool relayAudioAllowed();
void relayPublish(const char* data, std::size_t size);
}
