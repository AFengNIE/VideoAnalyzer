#pragma once
namespace quality {
void event(const char* name, int detail = 0);
void begin(unsigned connection);
void format(unsigned connection, const char* name);
void video(unsigned connection, const char* codec, int width, int height, double sourceFps);
void audio(unsigned connection, const char* codec, int rate, int channels);
void audioState(unsigned connection, const char* state, int underruns = -1);
void decoded(unsigned connection, int width, int height);
void decodeError(unsigned connection, int code);
void posted(unsigned connection, double gapMs);
}
