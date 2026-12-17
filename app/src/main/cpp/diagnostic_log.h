#pragma once
#include <android/log.h>

// Keep detailed media traces (including peer addresses) in diagnostic builds.
#ifdef NDEBUG
#define VA_LOG_INFO(...) ((void)0)
#else
#define VA_LOG_INFO(...) __android_log_print(ANDROID_LOG_INFO, __VA_ARGS__)
#endif
