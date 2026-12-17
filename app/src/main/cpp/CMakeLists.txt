cmake_minimum_required(VERSION 3.22.1)
project(VideoAnalyzer LANGUAGES CXX)

include(ExternalProject)

set(srt_vendor_dir "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/libsrt")
set(srt_source_manifest "${srt_vendor_dir}/source.json")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${srt_source_manifest}")
file(READ "${srt_source_manifest}" srt_source)
string(JSON srt_archive GET "${srt_source}" archive)
string(JSON srt_sha256 GET "${srt_source}" sha256)

# The upstream Android wrapper uses a POSIX shell and make. Use the NDK
# CMake toolchain and Ninja on Windows, with a Release sub-build for every APK variant.
set(srt_build_dir "${CMAKE_CURRENT_BINARY_DIR}/libsrt/build")
set(srt_archive_output "${srt_build_dir}/libsrt.a")
ExternalProject_Add(libsrt
    PREFIX "${CMAKE_CURRENT_BINARY_DIR}/libsrt"
    URL "${srt_vendor_dir}/${srt_archive}"
    URL_HASH "SHA256=${srt_sha256}"
    BINARY_DIR "${srt_build_dir}"
    CMAKE_ARGS
        "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
        "-DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}"
        "-DANDROID_ABI=${ANDROID_ABI}"
        "-DANDROID_PLATFORM=${ANDROID_PLATFORM}"
        "-DANDROID_STL=c++_static"
        "-DCMAKE_BUILD_TYPE=Release"
        "-DCMAKE_CXX_FLAGS:STRING=-ffile-prefix-map=<SOURCE_DIR>=srt"
        "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
        "-DENABLE_SHARED=OFF"
        "-DENABLE_STATIC=ON"
        "-DENABLE_APPS=OFF"
        "-DENABLE_TESTING=OFF"
        "-DENABLE_UNITTESTS=OFF"
        "-DENABLE_ENCRYPTION=OFF"
        "-DENABLE_LOGGING=ON"
        "-DENABLE_HEAVY_LOGGING=OFF"
    BUILD_COMMAND "${CMAKE_COMMAND}" --build <BINARY_DIR> --target srt_static --parallel 4
    BUILD_BYPRODUCTS "${srt_archive_output}" "${srt_build_dir}/version.h"
    INSTALL_COMMAND ""
)
ExternalProject_Get_Property(libsrt SOURCE_DIR)

add_library(videoanalyzer_srt SHARED srt_listener_jni.cpp quality_monitor.cpp relay_engine.cpp relay_bridge.cpp)
add_dependencies(videoanalyzer_srt libsrt)
target_compile_features(videoanalyzer_srt PRIVATE cxx_std_17)
target_compile_options(videoanalyzer_srt PRIVATE "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=jni")
target_include_directories(videoanalyzer_srt PRIVATE "${SOURCE_DIR}/srtcore" "${srt_build_dir}")
target_link_options(videoanalyzer_srt PRIVATE "-Wl,--exclude-libs,ALL")
target_link_libraries(videoanalyzer_srt PRIVATE "${srt_archive_output}" android log)

option(VIDEOANALYZER_LIVE_DECODE "Enable live SRT software decoding" OFF)
option(VIDEOANALYZER_AUDIO "Enable software audio decoding and AudioTrack" OFF)
if(VIDEOANALYZER_LIVE_DECODE)
    set(ffmpeg_dir "${CMAKE_CURRENT_SOURCE_DIR}/../../../../build/ffmpeg-android-arm64-live/ffmpeg-8.1.3")
    set(ffmpeg_components avformat avcodec avutil swscale)
    if(VIDEOANALYZER_AUDIO)
        set(ffmpeg_dir "${CMAKE_CURRENT_SOURCE_DIR}/../../../../build/ffmpeg-android-arm64-av/ffmpeg-8.1.3")
        set(ffmpeg_components avformat avcodec swresample swscale avutil)
        target_sources(videoanalyzer_srt PRIVATE audio_playback.cpp)
        target_compile_definitions(videoanalyzer_srt PRIVATE VIDEOANALYZER_AUDIO)
    endif()
    target_sources(videoanalyzer_srt PRIVATE live_decode.cpp video_preview.cpp)
    target_compile_definitions(videoanalyzer_srt PRIVATE VIDEOANALYZER_LIVE_DECODE)
    # FFmpeg ships a file called version beside its public header directories.
    # Keep the NDK's C++ <version> ahead of the FFmpeg source tree.
    target_compile_options(videoanalyzer_srt PRIVATE -idirafter "${ffmpeg_dir}")
    foreach(component IN LISTS ffmpeg_components)
        set(library "${ffmpeg_dir}/lib${component}/lib${component}.a")
        if(NOT EXISTS "${library}")
            message(FATAL_ERROR "Build FFmpeg using tools/ffmpeg/build-android.ps1 (-Live for stageB, -Audio for audioLab)")
        endif()
        target_link_libraries(videoanalyzer_srt PRIVATE "${library}")
    endforeach()
    target_link_libraries(videoanalyzer_srt PRIVATE android log m)
endif()
