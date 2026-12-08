cmake_minimum_required(VERSION 3.22.1)
project(gres3_capacity_native)

add_library(pnsrd_dliterate_probe SHARED pnsrd_dliterate_probe.cpp)
add_library(gres3_sendmmsg_probe SHARED gres3_sendmmsg_probe.cpp)

find_library(log-lib log)

target_link_libraries(
    pnsrd_dliterate_probe
    ${log-lib}
    dl
)

target_link_libraries(
    gres3_sendmmsg_probe
    ${log-lib}
)

target_compile_features(pnsrd_dliterate_probe PRIVATE cxx_std_17)
target_compile_features(gres3_sendmmsg_probe PRIVATE cxx_std_17)

# Gradle wires this file, not src/main/cpp/CMakeLists.txt. Opus is ARM-only.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "armeabi-v7a")
    set(TALKBACK_OPUS_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/opus")
    set(TALKBACK_OPUS_JNI "${CMAKE_CURRENT_LIST_DIR}/../../main/cpp/opus/talkback_opus_jni.cpp")
    if(NOT EXISTS "${TALKBACK_OPUS_ROOT}/CMakeLists.txt" OR NOT EXISTS "${TALKBACK_OPUS_ROOT}/src/opus_decoder.c")
        message(FATAL_ERROR
            "talkback_opus_jni: vendored libopus missing at ${TALKBACK_OPUS_ROOT}. "
            "Required: CMakeLists.txt, src/opus_decoder.c, and COPYING from a pinned libopus release. "
            "Do not download during this build. field-logs libopus.a is not a dependency.")
    endif()
    set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
    set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
    set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
    set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
    set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
    # CMake libopus does not ship celt_pitch_xcorr_arm.s; FIXED_POINT + RTCD on v7
    # links against missing celt_pitch_xcorr_neon. M01 (v7) uses float + NEON intrinsics.
    set(OPUS_FIXED_POINT OFF CACHE BOOL "" FORCE)
    if(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(OPUS_PRESUME_NEON ON CACHE BOOL "" FORCE)
    endif()
    set(CMAKE_POSITION_INDEPENDENT_CODE ON)
    add_subdirectory("${TALKBACK_OPUS_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/opus_build" EXCLUDE_FROM_ALL)
    if(NOT TARGET opus)
        message(FATAL_ERROR "talkback_opus_jni: vendored libopus did not define CMake target 'opus'")
    endif()
    # Debug variants pass -O0. Last -O wins on Clang, so the codec itself stays optimized.
    target_compile_options(opus PRIVATE -O3 -DNDEBUG)
    add_library(talkback_opus_jni SHARED "${TALKBACK_OPUS_JNI}")
    target_compile_features(talkback_opus_jni PRIVATE cxx_std_17)
    target_compile_options(talkback_opus_jni PRIVATE -O2 -DNDEBUG)
    target_link_libraries(talkback_opus_jni opus ${log-lib})
endif()
