cmake_minimum_required(VERSION 3.10)
project(cattsjni C)

set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_FLAGS_RELEASE "${CMAKE_C_FLAGS_RELEASE} -O3")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

set(GO_SO_PATH "${CATTS_GO_JNILIBS}/${CMAKE_ANDROID_ARCH_ABI}/libcatts.so")
set(GO_HDR_DIR "${CATTS_GO_HEADERS}/${CMAKE_ANDROID_ARCH_ABI}")

if(NOT EXISTS "${GO_SO_PATH}")
    message(FATAL_ERROR "Missing prebuilt Tailscale Go library: ${GO_SO_PATH}. Run tailscale/build-native.sh before Gradle.")
endif()

add_library(catts SHARED IMPORTED)
set_target_properties(catts PROPERTIES IMPORTED_LOCATION "${GO_SO_PATH}")

include_directories("${GO_HDR_DIR}")
include_directories("${CMAKE_CURRENT_SOURCE_DIR}/../golang")

add_library(cattsjni SHARED jni_bridge.c)
target_link_libraries(cattsjni log catts)
