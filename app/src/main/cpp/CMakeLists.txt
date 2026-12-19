cmake_minimum_required(VERSION 3.22.1)
project(jpconv_jni LANGUAGES C CXX)

# Vulkan で GPU 推論できるようにする（-PwithVulkan=true）。
# NDK には Vulkan の C++ ヘッダ（vulkan.hpp）と SPIR-V のヘッダがないので、core/third_party に取ってきたものを使う：
#   git clone --depth 1 --branch vulkan-sdk-1.4.321.0 https://github.com/KhronosGroup/Vulkan-Headers core/third_party/Vulkan-Headers
#   git clone --depth 1 --branch vulkan-sdk-1.4.321.0 https://github.com/KhronosGroup/SPIRV-Headers core/third_party/SPIRV-Headers
# シェーダーのコンパイラ（glslc）は NDK に入っているものを使う
option(JPCONV_VULKAN "Vulkan で GPU 推論できるようにする" OFF)
if(JPCONV_VULKAN)
    set(JPCONV_DEPS ${CMAKE_CURRENT_SOURCE_DIR}/../../../../core/third_party)
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
    set(Vulkan_INCLUDE_DIR ${JPCONV_DEPS}/Vulkan-Headers/include CACHE PATH "" FORCE)
    find_library(Vulkan_LIBRARY vulkan REQUIRED)
    # NDK の glslc は古い（2022年版）。新しいものを使うときは -DJPCONV_GLSLC=... で渡す（build.gradle.kts の -Pglslc=...）
    if(JPCONV_GLSLC)
        set(Vulkan_GLSLC_EXECUTABLE ${JPCONV_GLSLC} CACHE FILEPATH "" FORCE)
    else()
        set(Vulkan_GLSLC_EXECUTABLE ${ANDROID_NDK}/shader-tools/${ANDROID_HOST_TAG}/glslc CACHE FILEPATH "" FORCE)
    endif()
    # llama.cpp は SPIRV-Headers を CMake のパッケージとして探す。ヘッダだけなので、その場で用意する
    file(WRITE ${CMAKE_BINARY_DIR}/spirv-headers/SPIRV-HeadersConfig.cmake
         "add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)\n")
    set(SPIRV-Headers_DIR ${CMAKE_BINARY_DIR}/spirv-headers CACHE PATH "" FORCE)
    include_directories(SYSTEM ${JPCONV_DEPS}/SPIRV-Headers/include)
    # シェーダーを埋め込む道具（vulkan-shaders-gen）は、ビルドする PC で動くものを別に作る。
    # そのための設定を渡す（Android 用の設定には Ninja の場所が入っているが、こちらには自分で渡す必要がある）
    if(CMAKE_HOST_WIN32)
        find_program(JPCONV_HOST_CC NAMES cl clang gcc NO_CMAKE_FIND_ROOT_PATH)
        find_program(JPCONV_HOST_CXX NAMES cl clang++ g++ NO_CMAKE_FIND_ROOT_PATH)
    else()
        find_program(JPCONV_HOST_CC NAMES cc clang gcc NO_CMAKE_FIND_ROOT_PATH)
        find_program(JPCONV_HOST_CXX NAMES c++ clang++ g++ NO_CMAKE_FIND_ROOT_PATH)
    endif()
    if(NOT JPCONV_HOST_CC OR NOT JPCONV_HOST_CXX)
        message(FATAL_ERROR "ビルドする PC 用の C/C++ コンパイラが見つかりません（Vulkan のシェーダーの準備に必要）")
    endif()
    file(WRITE ${CMAKE_BINARY_DIR}/jpconv-host-toolchain.cmake
         "set(CMAKE_BUILD_TYPE Release)\n"
         "set(CMAKE_MAKE_PROGRAM \"${CMAKE_MAKE_PROGRAM}\" CACHE FILEPATH \"\" FORCE)\n"
         "set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)\n"
         "set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY NEVER)\n"
         "set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE NEVER)\n"
         "set(CMAKE_C_COMPILER \"${JPCONV_HOST_CC}\")\n"
         "set(CMAKE_CXX_COMPILER \"${JPCONV_HOST_CXX}\")\n")
    set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN ${CMAKE_BINARY_DIR}/jpconv-host-toolchain.cmake CACHE FILEPATH "" FORCE)
endif()

# 変換の中核（PC のテスト集と同じソース）
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../core ${CMAKE_BINARY_DIR}/core)

add_library(jpconv_jni SHARED jpconv_jni.cpp)
target_link_libraries(jpconv_jni PRIVATE jpconv_core llama log)
target_compile_options(jpconv_jni PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
# 16 KB ページの端末向けに、LOAD セグメントを 16 KB 境界にそろえる。未使用セクションも除去する
target_link_options(jpconv_jni PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--gc-sections")
