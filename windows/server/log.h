// 変換サーバーのログ。%LOCALAPPDATA%\JpKeyboard\server.log に追記する。入力の中身は書かない。
#pragma once

#include <windows.h>

#include <cstdio>
#include <mutex>
#include <string>

namespace jpkbd {

inline void log_line(const std::wstring &line) {
    static std::mutex mutex;
    std::lock_guard<std::mutex> lock(mutex);
    wchar_t dir[MAX_PATH];
    const DWORD n = GetEnvironmentVariableW(L"LOCALAPPDATA", dir, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) return;
    std::wstring path = std::wstring(dir) + L"\\JpKeyboard";
    CreateDirectoryW(path.c_str(), nullptr);
    path += L"\\server.log";
    FILE *f = _wfopen(path.c_str(), L"a, ccs=UTF-8");
    if (!f) return;
    SYSTEMTIME t;
    GetLocalTime(&t);
    fwprintf(f, L"%04d-%02d-%02d %02d:%02d:%02d.%03d %ls\n", t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond,
             t.wMilliseconds, line.c_str());
    fclose(f);
}

}  // namespace jpkbd
