#include "converter_client.h"

#include "../common/pipe_io.h"

namespace jpkbd {

namespace {

std::wstring my_pipe_name() {
    DWORD session = 0;
    ProcessIdToSessionId(GetCurrentProcessId(), &session);
    return pipe_name(session);
}

HANDLE open_pipe() {
    const std::wstring name = my_pipe_name();
    HANDLE pipe = CreateFileW(name.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, nullptr);
    if (pipe == INVALID_HANDLE_VALUE && GetLastError() == ERROR_PIPE_BUSY) {
        // サーバーが次の接続を待つまで少し待つ
        if (WaitNamedPipeW(name.c_str(), 200)) {
            pipe = CreateFileW(name.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, FILE_FLAG_OVERLAPPED, nullptr);
        }
    }
    if (pipe == INVALID_HANDLE_VALUE) return pipe;
    DWORD mode = PIPE_READMODE_MESSAGE;
    SetNamedPipeHandleState(pipe, &mode, nullptr, nullptr);
    return pipe;
}

}  // namespace

ConverterClient::ConverterClient(HWND notify_window, UINT message, std::wstring server_dir)
    : notify_window_(notify_window), message_(message), server_dir_(std::move(server_dir)) {
    stop_event_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    request_event_ = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    thread_ = std::thread([this] { run(); });
}

ConverterClient::~ConverterClient() {
    SetEvent(stop_event_);
    if (thread_.joinable()) thread_.join();
    CloseHandle(stop_event_);
    CloseHandle(request_event_);
}

void ConverterClient::send(const ConvertRequest &request) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        latest_ = request;
    }
    SetEvent(request_event_);
}

bool ConverterClient::connect() {
    if (pipe_ != INVALID_HANDLE_VALUE) return true;
    pipe_ = open_pipe();
    if (pipe_ != INVALID_HANDLE_VALUE) return true;
    start_server();
    return false;
}

void ConverterClient::start_server() {
    // 起動しすぎないよう、10秒に1回まで（モデルの読み込みに数秒かかる）
    const DWORD now = GetTickCount();
    if (last_launch_ != 0 && now - last_launch_ < 10000) return;
    last_launch_ = now;
    std::wstring exe = server_dir_ + L"\\JpKeyboardServer.exe";
    STARTUPINFOW si{sizeof(si)};
    PROCESS_INFORMATION pi{};
    if (CreateProcessW(exe.c_str(), nullptr, nullptr, nullptr, FALSE, DETACHED_PROCESS, nullptr, server_dir_.c_str(), &si, &pi)) {
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
    }
}

void ConverterClient::run() {
    char buf[64 * 1024];
    std::string message;
    HANDLE read_event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    OVERLAPPED read_ov{};
    bool reading = false;

    auto close = [&] {
        if (pipe_ != INVALID_HANDLE_VALUE) {
            CancelIoEx(pipe_, nullptr);
            CloseHandle(pipe_);
        }
        pipe_ = INVALID_HANDLE_VALUE;
        reading = false;
        message.clear();
    };
    // 結果を受ける読み込みを、つねに1つ出しておく
    auto start_read = [&]() -> bool {
        while (true) {
            read_ov = OVERLAPPED{};
            read_ov.hEvent = read_event;
            ResetEvent(read_event);
            DWORD n = 0;
            if (ReadFile(pipe_, buf, sizeof(buf), &n, &read_ov)) {
                // すぐに読めた。イベントは立っているので、待ちの側で受け取る
                reading = true;
                return true;
            }
            const DWORD err = GetLastError();
            if (err == ERROR_IO_PENDING || err == ERROR_MORE_DATA) {
                reading = true;
                return true;
            }
            return false;
        }
    };

    while (true) {
        HANDLE waits[3] = {stop_event_, request_event_, read_event};
        const DWORD w = WaitForMultipleObjects(reading ? 3 : 2, waits, FALSE, INFINITE);
        if (w == WAIT_OBJECT_0) break;
        if (w == WAIT_OBJECT_0 + 1) {
            std::optional<ConvertRequest> request;
            {
                std::lock_guard<std::mutex> lock(mutex_);
                request.swap(latest_);
            }
            if (!request) continue;
            if (!connect()) continue;  // サーバーを起動中。次の打鍵で送り直す
            if (!reading && !start_read()) {
                close();
                continue;
            }
            if (!write_message(pipe_, encode(*request))) close();
            continue;
        }
        // 結果が届いた
        DWORD n = 0;
        const BOOL ok = GetOverlappedResult(pipe_, &read_ov, &n, FALSE);
        const DWORD err = ok ? ERROR_SUCCESS : GetLastError();
        reading = false;
        if (ok || err == ERROR_MORE_DATA) message.append(buf, n);
        if (ok) {
            auto *result = new ConvertResult();
            if (decode(message, *result) && PostMessageW(notify_window_, message_, 0, reinterpret_cast<LPARAM>(result))) {
                result = nullptr;
            }
            delete result;
            message.clear();
        } else if (err != ERROR_MORE_DATA) {
            close();
            continue;
        }
        if (!start_read()) close();
    }
    close();
    CloseHandle(read_event);
}

std::optional<ConvertResult> ConverterClient::convert_once(const ConvertRequest &request, DWORD timeout_ms) {
    HANDLE pipe = open_pipe();
    if (pipe == INVALID_HANDLE_VALUE) return std::nullopt;
    std::optional<ConvertResult> out;
    if (write_message(pipe, encode(request))) {
        HANDLE timeout = CreateWaitableTimerW(nullptr, TRUE, nullptr);
        LARGE_INTEGER due;
        due.QuadPart = -static_cast<LONGLONG>(timeout_ms) * 10000;
        SetWaitableTimer(timeout, &due, 0, nullptr, nullptr, FALSE);
        std::string data;
        ConvertResult result;
        if (read_message(pipe, data, timeout) && decode(data, result)) out = result;
        CloseHandle(timeout);
    }
    CloseHandle(pipe);
    return out;
}

}  // namespace jpkbd
