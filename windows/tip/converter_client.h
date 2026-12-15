// 変換サーバーへの接続。テキストサービスのスレッドを止めないよう、専用のスレッドで送受信する。
//
// send は最新の要求だけを送る（打つたびに前の要求は意味がなくなるので、まだ送っていない古い要求は捨てる）。
// 結果は notify_window に message で知らせる（lParam が new した ConvertResult。受け取った側が delete する）。
// サーバーが動いていなければ、この DLL と同じフォルダの JpKeyboardServer.exe を起動する。
#pragma once

#include <windows.h>

#include <mutex>
#include <optional>
#include <string>
#include <thread>

#include "../common/protocol.h"

namespace jpkbd {

class ConverterClient {
public:
    ConverterClient(HWND notify_window, UINT message, std::wstring server_dir);
    ~ConverterClient();

    void send(const ConvertRequest &request);

    // 同期で1回だけ変換する（動作確認の道具用）。timeout_ms を過ぎたら空
    static std::optional<ConvertResult> convert_once(const ConvertRequest &request, DWORD timeout_ms);

private:
    void run();
    bool connect();
    void start_server();

    HWND notify_window_;
    UINT message_;
    std::wstring server_dir_;
    HANDLE stop_event_;
    HANDLE request_event_;
    std::mutex mutex_;
    std::optional<ConvertRequest> latest_;
    HANDLE pipe_ = INVALID_HANDLE_VALUE;
    DWORD last_launch_ = 0;
    std::thread thread_;
};

}  // namespace jpkbd
