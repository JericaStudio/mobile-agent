cmake_minimum_required(VERSION 3.22.1)
project("jerica_llama" C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Opt-in GPU backend. Vulkan uses the host SDK for shader tools and Android NDK for target Vulkan.
set(JERICA_GPU_BACKEND "CPU" CACHE STRING "GPU backend: CPU, OPENCL, or VULKAN")
set_property(CACHE JERICA_GPU_BACKEND PROPERTY STRINGS CPU OPENCL VULKAN)
if(JERICA_GPU_BACKEND STREQUAL "OPENCL")
    set(GGML_OPENCL ON CACHE BOOL "" FORCE)
    set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
elseif(JERICA_GPU_BACKEND STREQUAL "VULKAN")
    set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)

    if(NOT ANDROID)
        message(FATAL_ERROR "Jerica VULKAN backend is intended for Android NDK builds.")
    endif()

    if(DEFINED CMAKE_ANDROID_NDK)
        set(_jerica_android_ndk "${CMAKE_ANDROID_NDK}")
    elseif(DEFINED ANDROID_NDK)
        set(_jerica_android_ndk "${ANDROID_NDK}")
    else()
        message(FATAL_ERROR "Android NDK path is unavailable; cannot locate Android Vulkan headers/library.")
    endif()

    # Use Vulkan SDK headers (including Vulkan-Hpp); link only the Android NDK loader stub.
    if(NOT DEFINED ENV{VULKAN_SDK} OR "$ENV{VULKAN_SDK}" STREQUAL "")
        message(FATAL_ERROR "VULKAN_SDK environment variable is required for Vulkan headers and shader tools.")
    endif()
    file(TO_CMAKE_PATH "$ENV{VULKAN_SDK}" _jerica_vulkan_sdk)
    set(_jerica_vulkan_sdk_include "${_jerica_vulkan_sdk}/Include")
    set(_jerica_android_sysroot_include "${_jerica_android_ndk}/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/include")
    # Match the Vulkan loader stub to the app's Android API level. Older stubs may
    # omit core entry points used by the Vulkan backend (for example vkGetPhysicalDeviceFeatures2).
    # Android Gradle passes ANDROID_PLATFORM as "android-N"; CMAKE_SYSTEM_VERSION can
    # be rewritten by the Android toolchain, so prefer the explicit platform value.
    if(DEFINED ANDROID_PLATFORM AND "${ANDROID_PLATFORM}" MATCHES "^android-([0-9]+)$")
        set(_jerica_vulkan_api_level "${CMAKE_MATCH_1}")
    elseif(DEFINED CMAKE_SYSTEM_VERSION AND "${CMAKE_SYSTEM_VERSION}" MATCHES "^[0-9]+$" AND NOT "${CMAKE_SYSTEM_VERSION}" STREQUAL "1")
        set(_jerica_vulkan_api_level "${CMAKE_SYSTEM_VERSION}")
    else()
        message(FATAL_ERROR "Cannot determine Android API level for Vulkan loader stub (ANDROID_PLATFORM='${ANDROID_PLATFORM}', CMAKE_SYSTEM_VERSION='${CMAKE_SYSTEM_VERSION}').")
    endif()
    set(_jerica_vulkan_library "${_jerica_android_ndk}/toolchains/llvm/prebuilt/windows-x86_64/sysroot/usr/lib/aarch64-linux-android/${_jerica_vulkan_api_level}/libvulkan.so")
    message(STATUS "Jerica Android Vulkan API level: ${_jerica_vulkan_api_level}")

    if(NOT EXISTS "${_jerica_android_sysroot_include}/vulkan/vulkan.h")
        message(FATAL_ERROR "Android NDK Vulkan C headers not found: ${_jerica_android_sysroot_include}/vulkan/vulkan.h")
    endif()
    if(NOT EXISTS "${_jerica_vulkan_sdk_include}/vulkan/vulkan.hpp")
        message(FATAL_ERROR "Vulkan SDK Vulkan-Hpp header not found: ${_jerica_vulkan_sdk_include}/vulkan/vulkan.hpp")
    endif()
    if(NOT EXISTS "${_jerica_vulkan_library}")
        message(FATAL_ERROR "Android NDK Vulkan loader stub not found: ${_jerica_vulkan_library}")
    endif()

    # FindVulkan must use SDK headers but the Android NDK loader, never the Windows loader.
    set(Vulkan_INCLUDE_DIR "${_jerica_vulkan_sdk_include}" CACHE PATH "" FORCE)
    set(Vulkan_LIBRARY "${_jerica_vulkan_library}" CACHE FILEPATH "" FORCE)
    message(STATUS "Jerica Vulkan headers: ${Vulkan_INCLUDE_DIR}")
    message(STATUS "Jerica Android Vulkan loader: ${Vulkan_LIBRARY}")
elseif(JERICA_GPU_BACKEND STREQUAL "CPU")
    set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
    set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
else()
    message(FATAL_ERROR "Unsupported JERICA_GPU_BACKEND: ${JERICA_GPU_BACKEND}")
endif()

# Build the llama.cpp core and the multimodal library used by Qwen3-VL.
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp)

add_library(jerica_llama SHARED llama_jni.cpp)
target_compile_options(jerica_llama PRIVATE -O3 -fexceptions -frtti)
target_link_libraries(jerica_llama PRIVATE llama mtmd android log ${CMAKE_DL_LIBS})
