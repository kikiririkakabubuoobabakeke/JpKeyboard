#include "caps_hook.h"

#include <windows.h>

namespace jpkbd {

namespace {

HHOOK g_hook = nullptr;
UINT g_toggle_message = 0;
// CapsLock を押してから離すまで（押しっぱなしで繰り返し届く押下は、切り替えに使わない）
bool g_held = false;

struct Find {
    HWND found = nullptr;
};

BOOL CALLBACK find_tip_window(HWND hwnd, LPARAM lp) {
    wchar_t name[64];
    if (GetClassNameW(hwnd, name, 64) && lstrcmpW(name, kTipWindowClass) == 0) {
        reinterpret_cast<Find *>(lp)->found = hwnd;
        return FALSE;
    }
    return TRUE;
}

// 入力を受けているスレッドに、このキーボードのテキストサービスがいれば切り替えを知らせる
bool toggle_in_focus_thread() {
    HWND fg = GetForegroundWindow();
    if (!fg) return false;
    DWORD thread = GetWindowThreadProcessId(fg, nullptr);
    GUITHREADINFO info{sizeof(info)};
    if (GetGUIThreadInfo(thread, &info) && info.hwndFocus) thread = GetWindowThreadProcessId(info.hwndFocus, nullptr);
    Find find;
    EnumThreadWindows(thread, find_tip_window, reinterpret_cast<LPARAM>(&find));
    // 管理者として動くアプリなどには届かない（そのときは CapsLock をそのまま通す）
    return find.found && PostMessageW(find.found, g_toggle_message, 0, 0);
}

LRESULT CALLBACK hook_proc(int code, WPARAM wp, LPARAM lp) {
    if (code == HC_ACTION) {
        const auto *k = reinterpret_cast<const KBDLLHOOKSTRUCT *>(lp);
        if (k->vkCode == VK_CAPITAL && !(k->flags & LLKHF_INJECTED)) {
            const bool down = wp == WM_KEYDOWN || wp == WM_SYSKEYDOWN;
            if (down) {
                if (g_held) return 1;
                const bool shift = (GetAsyncKeyState(VK_SHIFT) & 0x8000) != 0;
                if (!shift && toggle_in_focus_thread()) {
                    g_held = true;
                    return 1;
                }
            } else if (g_held) {
                g_held = false;
                return 1;
            }
        }
    }
    return CallNextHookEx(nullptr, code, wp, lp);
}

}  // namespace

bool CapsHook::install() {
    g_toggle_message = RegisterWindowMessageW(kToggleMessage);
    g_hook = SetWindowsHookExW(WH_KEYBOARD_LL, hook_proc, GetModuleHandleW(nullptr), 0);
    return g_hook != nullptr;
}

void CapsHook::uninstall() {
    if (g_hook) UnhookWindowsHookEx(g_hook);
    g_hook = nullptr;
}

}  // namespace jpkbd
