#include "pipe_server.h"

#include <windows.h>
#include <sddl.h>

#include <condition_variable>
#include <mutex>
#include <optional>
#include <thread>

#include "../common/pipe_io.h"
#include "log.h"

namespace jpkbd {

namespace {

// パイプに入れる相手：ログオン中のユーザー、システム、ストアアプリ（AppContainer）。
// 整合性レベルを「低」にして、ブラウザの中などで動く低い権限のアプリからも書けるようにする
constexpr wchar_t kPipeSddl[] = L"D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GA;;;IU)(A;;GA;;;AC)(A;;GA;;;S-1-15-2-2)S:(ML;;NW;;;LW)";

}  // namespace

void PipeServer::start() {
    std::thread([this] { accept_loop(); }).detach();
}

void PipeServer::accept_loop() {
    PSECURITY_DESCRIPTOR sd = nullptr;
    ConvertStringSecurityDescriptorToSecurityDescriptorW(kPipeSddl, SDDL_REVISION_1, &sd, nullptr);
    SECURITY_ATTRIBUTES sa{sizeof(sa), sd, FALSE};
    while (true) {
        HANDLE pipe = CreateNamedPipeW(name_.c_str(), PIPE_ACCESS_DUPLEX | FILE_FLAG_OVERLAPPED,
                                       PIPE_TYPE_MESSAGE | PIPE_READMODE_MESSAGE | PIPE_WAIT,
                                       PIPE_UNLIMITED_INSTANCES, 64 * 1024, 64 * 1024, 0, sd ? &sa : nullptr);
        if (pipe == INVALID_HANDLE_VALUE) {
            log_line(L"CreateNamedPipe failed " + std::to_wstring(GetLastError()));
            Sleep(1000);
            continue;
        }
        OVERLAPPED ov{};
        ov.hEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        BOOL connected = ConnectNamedPipe(pipe, &ov);
        if (!connected) {
            const DWORD err = GetLastError();
            if (err == ERROR_IO_PENDING) {
                DWORD n;
                connected = GetOverlappedResult(pipe, &ov, &n, TRUE);
            } else {
                connected = err == ERROR_PIPE_CONNECTED;
            }
        }
        CloseHandle(ov.hEvent);
        if (!connected) {
            CloseHandle(pipe);
            continue;
        }
        std::thread([this, pipe] { serve(pipe); }).detach();
    }
}

void PipeServer::serve(void *handle) {
    HANDLE pipe = static_cast<HANDLE>(handle);
    std::mutex mutex;
    std::condition_variable wake;
    std::optional<ConvertRequest> latest;
    bool closed = false;
    bool busy = false;

    // 変換する役。最新の要求だけを変換し、変換中に新しい要求が来たら結果は返さない
    std::thread worker([&] {
        while (true) {
            ConvertRequest request;
            {
                std::unique_lock<std::mutex> lock(mutex);
                wake.wait(lock, [&] { return closed || latest.has_value(); });
                if (closed) return;
                request = *latest;
                latest.reset();
                busy = true;
            }
            const ConvertResult result = engine_.convert(request, [&] {
                std::lock_guard<std::mutex> lock(mutex);
                return closed || latest.has_value();
            });
            bool stale;
            {
                std::lock_guard<std::mutex> lock(mutex);
                busy = false;
                stale = closed || latest.has_value();
            }
            if (!stale) write_message(pipe, encode(result));
        }
    });

    // 読む役（このスレッド）
    std::string data;
    while (read_message(pipe, data)) {
        ConvertRequest request;
        if (!decode(data, request)) continue;
        std::lock_guard<std::mutex> lock(mutex);
        latest = request;
        // 走っている推論は、結果がもう使われないので打ち切る
        if (busy) engine_.cancel();
        wake.notify_one();
    }
    {
        std::lock_guard<std::mutex> lock(mutex);
        closed = true;
        if (busy) engine_.cancel();
        wake.notify_one();
    }
    worker.join();
    DisconnectNamedPipe(pipe);
    CloseHandle(pipe);
}

}  // namespace jpkbd
