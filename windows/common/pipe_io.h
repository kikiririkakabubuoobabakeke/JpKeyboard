// 名前付きパイプ（メッセージ型・重ねた入出力）でメッセージを1つ読む・書く。Windows だけで使う。
// 重ねた入出力にしているのは、同じパイプで読む役と書く役を別のスレッドで同時に動かすため
// （重ねない入出力だと、片方が待っている間もう片方も止まる）。
#pragma once

#ifdef _WIN32
#include <windows.h>

#include <string>

namespace jpkbd {

// メッセージを1つ読む。cancel が合図されたら（null なら合図なし）false を返す
inline bool read_message(HANDLE pipe, std::string &out, HANDLE cancel = nullptr) {
    out.clear();
    char buf[16 * 1024];
    HANDLE event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    bool ok = false;
    while (true) {
        OVERLAPPED ov{};
        ov.hEvent = event;
        DWORD n = 0;
        BOOL r = ReadFile(pipe, buf, sizeof(buf), &n, &ov);
        DWORD err = r ? ERROR_SUCCESS : GetLastError();
        if (!r && err == ERROR_IO_PENDING) {
            HANDLE waits[2] = {event, cancel};
            const DWORD w = WaitForMultipleObjects(cancel ? 2 : 1, waits, FALSE, INFINITE);
            if (w != WAIT_OBJECT_0) {
                CancelIoEx(pipe, &ov);
                GetOverlappedResult(pipe, &ov, &n, TRUE);
                break;
            }
            r = GetOverlappedResult(pipe, &ov, &n, FALSE);
            err = r ? ERROR_SUCCESS : GetLastError();
        }
        if (r || err == ERROR_MORE_DATA) out.append(buf, n);
        if (r) {
            ok = true;
            break;
        }
        if (err != ERROR_MORE_DATA) break;
    }
    CloseHandle(event);
    return ok;
}

inline bool write_message(HANDLE pipe, const std::string &data) {
    HANDLE event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    OVERLAPPED ov{};
    ov.hEvent = event;
    DWORD n = 0;
    BOOL r = WriteFile(pipe, data.data(), static_cast<DWORD>(data.size()), &n, &ov);
    if (!r && GetLastError() == ERROR_IO_PENDING) r = GetOverlappedResult(pipe, &ov, &n, TRUE);
    CloseHandle(event);
    return r && n == data.size();
}

}  // namespace jpkbd

#endif
