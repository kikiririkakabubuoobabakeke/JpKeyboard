cmake_minimum_required(VERSION 3.22)
project(jpkbd_windows LANGUAGES C CXX)

# Windows 版：変換サーバー（モデルを持つ exe）と、TSF のテキストサービス（各アプリに読み込まれる DLL）。
# 32ビットのアプリ向けの DLL を作るときは JPKBD_TIP_ONLY=ON にする（変換の中核は要らない）。
option(JPKBD_TIP_ONLY "テキストサービスの DLL だけを作る（32ビット用）" OFF)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(WIN32)
    add_compile_definitions(UNICODE _UNICODE NOMINMAX)
endif()
if(MSVC)
    add_compile_options(/utf-8)
    # DLL と exe は、Visual C++ のランタイムを別に入れなくても動くよう静的につなぐ
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
endif()

add_library(jpkbd_common STATIC
    common/text.cpp
    common/composer.cpp
    common/symbols.cpp
    common/protocol.cpp
    common/live_text.cpp
    common/live.cpp
    common/key_typo.cpp
    common/pinned_words.cpp)
target_include_directories(jpkbd_common PUBLIC common)

if(NOT JPKBD_TIP_ONLY)
    add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../core ${CMAKE_BINARY_DIR}/core)
    add_library(jpkbd_engine STATIC server/engine.cpp server/config.cpp server/english_words.cpp)
    target_link_libraries(jpkbd_engine PUBLIC jpconv_core jpkbd_common)

    # ライブ変換を本物の変換につないで、キーの並びで試す（PC でも動く）
    add_executable(jpkbd_live_test tools/live_test.cpp)
    target_link_libraries(jpkbd_live_test PRIVATE jpkbd_engine)

    # 共通部分と設定の読み込みの単体テスト（モデルは要らない。PC でも動く）
    add_executable(jpkbd_common_test tools/common_test.cpp)
    target_link_libraries(jpkbd_common_test PRIVATE jpkbd_engine)
    enable_testing()
    add_test(NAME jpkbd_common_test COMMAND jpkbd_common_test)
endif()

if(WIN32)
    if(NOT JPKBD_TIP_ONLY)
        add_executable(JpKeyboardServer WIN32 server/main.cpp server/pipe_server.cpp server/caps_hook.cpp)
        target_link_libraries(JpKeyboardServer PRIVATE jpkbd_engine advapi32 user32)

        # サーバーに変換を頼んで結果を出す（動作確認用）
        add_executable(jpkbd_convert tools/convert_cli.cpp tip/converter_client.cpp)
        target_link_libraries(jpkbd_convert PRIVATE jpkbd_common)
    endif()

    add_library(JpKeyboardTip SHARED
        tip/dllmain.cpp
        tip/register.cpp
        tip/text_service.cpp
        tip/key_handler.cpp
        tip/edit_session.cpp
        tip/display_attribute.cpp
        tip/candidate_window.cpp
        tip/converter_client.cpp
        tip/language_bar.cpp
        tip/tip.def)
    target_link_libraries(JpKeyboardTip PRIVATE jpkbd_common user32 gdi32 ole32 oleaut32 advapi32 uuid)
endif()
