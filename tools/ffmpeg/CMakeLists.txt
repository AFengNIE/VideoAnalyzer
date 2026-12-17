cmake_minimum_required(VERSION 3.22.1)
project(VideoAnalyzerFfmpegProbe LANGUAGES C)

add_executable(videoanalyzer-decode-probe decode_probe.c)
target_include_directories(videoanalyzer-decode-probe PRIVATE "${FFMPEG_BUILD}")
target_link_libraries(videoanalyzer-decode-probe PRIVATE
    "${FFMPEG_BUILD}/libavformat/libavformat.a"
    "${FFMPEG_BUILD}/libavcodec/libavcodec.a"
    "${FFMPEG_BUILD}/libswscale/libswscale.a"
    "${FFMPEG_BUILD}/libavutil/libavutil.a"
    m
)
