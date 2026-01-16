cmake_minimum_required(VERSION 3.22.1)
project(vp9alpha)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Find Android log library
find_library(log-lib log)
find_library(android-lib android)

# Prebuilt FFmpeg libraries path
set(FFMPEG_DIR ${CMAKE_SOURCE_DIR}/../../../prebuilt/android/${ANDROID_ABI})

# Add FFmpeg libraries as imported targets
add_library(avformat STATIC IMPORTED)
set_target_properties(avformat PROPERTIES IMPORTED_LOCATION ${FFMPEG_DIR}/lib/libavformat.a)

add_library(avcodec STATIC IMPORTED)
set_target_properties(avcodec PROPERTIES IMPORTED_LOCATION ${FFMPEG_DIR}/lib/libavcodec.a)

add_library(avutil STATIC IMPORTED)
set_target_properties(avutil PROPERTIES IMPORTED_LOCATION ${FFMPEG_DIR}/lib/libavutil.a)

add_library(swscale STATIC IMPORTED)
set_target_properties(swscale PROPERTIES IMPORTED_LOCATION ${FFMPEG_DIR}/lib/libswscale.a)

add_library(vpx STATIC IMPORTED)
set_target_properties(vpx PROPERTIES IMPORTED_LOCATION ${FFMPEG_DIR}/lib/libvpx.a)

# Include directories
set(FFMPEG_INCLUDE_DIR ${CMAKE_SOURCE_DIR}/../../../prebuilt/include)

# Main JNI library
add_library(
    vp9alphaJNI
    SHARED
    vp9_alpha_jni.cc
)

target_include_directories(
    vp9alphaJNI
    PRIVATE
    ${FFMPEG_INCLUDE_DIR}
)

# Link libraries - order matters for static linking!
# FFmpeg libs must be linked in dependency order
target_link_libraries(
    vp9alphaJNI
    ${android-lib}
    ${log-lib}
    avformat
    avcodec
    swscale
    avutil
    vpx
    z
    m
)
