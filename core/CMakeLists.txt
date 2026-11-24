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
    add_executable(jpconv_raw tools/raw_runner.cpp)
    target_link_libraries(jpconv_raw PRIVATE jpconv_core)
    # 文節の候補の並べ直しを測る（tools/conversion-eval）
    add_executable(jpconv_clause_rank tools/clause_rank.cpp)
    target_link_libraries(jpconv_clause_rank PRIVATE jpconv_core)
    # 本文と読みの組を採点する（青空文庫の読みの候補を選ぶ。tools/aozora-corpus）
    add_executable(jpconv_score_server tools/score_server.cpp)
    target_link_libraries(jpconv_score_server PRIVATE jpconv_core)
    if(MSVC)
        target_compile_options(jpconv_testset PRIVATE /utf-8)
        target_compile_options(jpconv_raw PRIVATE /utf-8)
        target_compile_options(jpconv_clause_rank PRIVATE /utf-8)
        target_compile_options(jpconv_score_server PRIVATE /utf-8)
    endif()
endif()
