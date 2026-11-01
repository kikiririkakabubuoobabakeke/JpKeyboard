// 変換サーバー。zenz と辞書を1回だけ読み込み、各アプリのテキストサービスから名前付きパイプで変換を受ける。
// CapsLock を全角・半角の切り替えに使うためのキーボードのフックもここに置く（アプリごとの DLL では全体を見られない）。
//
// ログオン時に起動する（install.ps1 が登録する）。同じセッションで2つ目は起動しない。
#include <windows.h>

#include <algorithm>
#include <cstdio>
#include <string>
#include <thread>

#include "../common/protocol.h"
#include "../common/text.h"
#include "caps_hook.h"
#include "engine.h"
#include "log.h"
#include "pipe_server.h"

using namespace jpkbd;

namespace {

std::wstring exe_dir() {
    wchar_t path[MAX_PATH];
    const DWORD n = GetModuleFileNameW(nullptr, path, MAX_PATH);
    std::wstring s(path, n);
    return s.substr(0, s.find_last_of(L'\\'));
}

}  // namespace

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    HANDLE single = CreateMutexW(nullptr, TRUE, L"Local\\JpKeyboard.Server");
    if (GetLastError() == ERROR_ALREADY_EXISTS) return 0;

    log_line(L"server starting");
    // 推論のスレッド数。全部のコアを使うと遅くなる（Android で測った傾向と同じ）ので、半分ほどに抑える
    const int threads = static_cast<int>(std::clamp(std::thread::hardware_concurrency() / 2, 4u, 8u));
    Engine engine;
    std::string error;
    const DWORD t0 = GetTickCount();
    if (!engine.load(to_utf8(exe_dir() + L"\\models"), threads, error)) {
        log_line(L"model load failed: " + from_utf8(error));
        return 1;
    }
    log_line(L"models loaded in " + std::to_wstring(GetTickCount() - t0) + L"ms threads=" + std::to_wstring(threads));

    DWORD session = 0;
    ProcessIdToSessionId(GetCurrentProcessId(), &session);
    PipeServer server(engine, pipe_name(session));
    server.start();

    CapsHook hook;
    if (!hook.install()) log_line(L"keyboard hook failed");

    MSG msg;
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    hook.uninstall();
    CloseHandle(single);
    return 0;
}
