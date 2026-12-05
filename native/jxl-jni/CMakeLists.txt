cmake_minimum_required(VERSION 3.16)
project(bigsend_jxl C CXX)
set(CMAKE_CXX_STANDARD 17)

# libjxl (BSD-3-Clause), built statically with only what lossless-JPEG recompression needs.
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(opt FUZZERS DEVTOOLS TOOLS JPEGLI JPEGLI_LIBJPEG DOXYGEN MANPAGES BENCHMARK EXAMPLES JNI SJPEG OPENEXR VIEWERS TCMALLOC PLUGINS)
  set(JPEGXL_ENABLE_${opt} OFF CACHE BOOL "" FORCE)
endforeach()
set(JPEGXL_STATIC OFF CACHE BOOL "" FORCE)
set(JPEGXL_BUNDLE_LIBPNG OFF CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_TRANSCODE_JPEG ON CACHE BOOL "" FORCE)
set(JPEGXL_ENABLE_BOXES ON CACHE BOOL "" FORCE)

add_subdirectory(${LIBJXL_DIR} libjxl EXCLUDE_FROM_ALL)

add_library(bigsend_jxl SHARED jxl_jni.cpp)
target_link_libraries(bigsend_jxl PRIVATE jxl log)
target_link_options(bigsend_jxl PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
