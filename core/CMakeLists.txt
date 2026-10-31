cmake_minimum_required(VERSION 3.22.1)
project(jpconv LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

option(JPCONV_BUILD_TOOLS "PC 向けのテスト集ランナーを作る" OFF)

# llama.cpp は静的リンク。例やサーバーは作らない
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/llama.cpp EXCLUDE_FROM_ALL)

add_library(jpconv_core STATIC src/jpconv.cpp src/prompt.cpp src/dict.cpp)
target_include_directories(jpconv_core PUBLIC include PRIVATE src)
target_link_libraries(jpconv_core PUBLIC llama)
if(MSVC)
    target_compile_options(jpconv_core PRIVATE /utf-8)
endif()

if(JPCONV_BUILD_TOOLS)
    add_executable(jpconv_testset tools/testset_runner.cpp)
    target_link_libraries(jpconv_testset PRIVATE jpconv_core)
    if(MSVC)
        target_compile_options(jpconv_testset PRIVATE /utf-8)
    endif()
endif()
