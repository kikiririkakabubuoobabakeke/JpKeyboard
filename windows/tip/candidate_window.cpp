#include "candidate_window.h"

#include <algorithm>

#include "globals.h"

namespace jpkbd {

namespace {

constexpr wchar_t kClassName[] = L"JpKeyboard.Candidates";
constexpr int kPageSize = 9;
constexpr COLORREF kBackground = RGB(0xFF, 0xFF, 0xFF);
constexpr COLORREF kText = RGB(0x1B, 0x1C, 0x1E);
constexpr COLORREF kNumber = RGB(0x7A, 0x7F, 0x88);
constexpr COLORREF kSelected = RGB(0xC9, 0xDB, 0xFF);
constexpr COLORREF kBorder = RGB(0xB3, 0xB8, 0xC0);

UINT dpi_for_point(POINT p) {
    // モニターごとの拡大率に合わせる（取れなければ 96）
    using GetDpiForMonitorFn = HRESULT(WINAPI *)(HMONITOR, int, UINT *, UINT *);
    static auto fn = reinterpret_cast<GetDpiForMonitorFn>(
        GetProcAddress(LoadLibraryW(L"shcore.dll"), "GetDpiForMonitor"));
    UINT x = 96, y = 96;
    if (fn) fn(MonitorFromPoint(p, MONITOR_DEFAULTTONEAREST), 0, &x, &y);
    return x ? x : 96;
}

}  // namespace

CandidateWindow::~CandidateWindow() {
    if (hwnd_) DestroyWindow(hwnd_);
    if (font_) DeleteObject(font_);
}

int CandidateWindow::scale(int px) const { return MulDiv(px, static_cast<int>(dpi_), 96); }
int CandidateWindow::row_height() const { return scale(28); }

int CandidateWindow::page_start() const {
    const int sel = std::max(selected_, 0);
    return sel / kPageSize * kPageSize;
}

void CandidateWindow::ensure_window() {
    if (hwnd_) return;
    static bool registered = false;
    if (!registered) {
        WNDCLASSEXW wc{sizeof(wc)};
        wc.style = CS_DROPSHADOW;
        wc.lpfnWndProc = proc;
        wc.hInstance = g_instance;
        wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        wc.lpszClassName = kClassName;
        registered = RegisterClassExW(&wc) != 0 || GetLastError() == ERROR_CLASS_ALREADY_EXISTS;
    }
    hwnd_ = CreateWindowExW(WS_EX_TOOLWINDOW | WS_EX_TOPMOST | WS_EX_NOACTIVATE, kClassName, L"", WS_POPUP, 0, 0, 1, 1,
                            nullptr, nullptr, g_instance, this);
}

namespace {
constexpr wchar_t kTabHint[] = L"Tab で選ぶ";
}  // namespace

void CandidateWindow::show(const RECT &anchor, const std::vector<std::wstring> &candidates, int selected, bool numbered) {
    if (candidates.empty()) {
        hide();
        return;
    }
    ensure_window();
    if (!hwnd_) return;
    candidates_ = candidates;
    selected_ = selected;
    numbered_ = numbered;
    const UINT dpi = dpi_for_point(POINT{anchor.left, anchor.bottom});
    if (dpi != dpi_ || !font_) {
        dpi_ = dpi;
        if (font_) DeleteObject(font_);
        font_ = CreateFontW(-scale(17), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                            CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    }
    // 幅は、このページの候補のうち一番長いものに合わせる
    HDC dc = GetDC(hwnd_);
    HGDIOBJ old = SelectObject(dc, font_);
    const int start = page_start();
    const int end = std::min(start + kPageSize, static_cast<int>(candidates_.size()));
    int width = scale(120);
    for (int i = start; i < end; ++i) {
        SIZE size{};
        GetTextExtentPoint32W(dc, candidates_[i].c_str(), static_cast<int>(candidates_[i].size()), &size);
        width = std::max(width, static_cast<int>(size.cx) + scale(48));
    }
    SelectObject(dc, old);
    ReleaseDC(hwnd_, dc);
    const int pages = (static_cast<int>(candidates_.size()) + kPageSize - 1) / kPageSize;
    // 下の行：何ページ目か、または（番号なしで出していて、まだ選んでいなければ）Tab で選べること
    const bool footer = pages > 1 || (!numbered_ && selected_ < 0);
    const int height = (end - start) * row_height() + (footer ? row_height() : 0) + scale(8);

    // 入力中の文字の下に出す。画面の下にはみ出すなら上に出す
    MONITORINFO mi{sizeof(mi)};
    GetMonitorInfoW(MonitorFromPoint(POINT{anchor.left, anchor.bottom}, MONITOR_DEFAULTTONEAREST), &mi);
    int x = anchor.left;
    int y = anchor.bottom + scale(2);
    if (y + height > mi.rcWork.bottom) y = anchor.top - height - scale(2);
    x = std::clamp(x, static_cast<int>(mi.rcWork.left), static_cast<int>(mi.rcWork.right) - width);
    SetWindowPos(hwnd_, HWND_TOPMOST, x, y, width, height, SWP_NOACTIVATE | SWP_SHOWWINDOW);
    InvalidateRect(hwnd_, nullptr, TRUE);
}

void CandidateWindow::hide() {
    if (hwnd_) ShowWindow(hwnd_, SW_HIDE);
}

void CandidateWindow::paint(HDC dc) {
    RECT rc;
    GetClientRect(hwnd_, &rc);
    HBRUSH bg = CreateSolidBrush(kBackground);
    FillRect(dc, &rc, bg);
    DeleteObject(bg);
    HBRUSH border = CreateSolidBrush(kBorder);
    FrameRect(dc, &rc, border);
    DeleteObject(border);

    HGDIOBJ old = SelectObject(dc, font_);
    SetBkMode(dc, TRANSPARENT);
    const int start = page_start();
    const int end = std::min(start + kPageSize, static_cast<int>(candidates_.size()));
    const int top = scale(4);
    for (int i = start; i < end; ++i) {
        RECT row{rc.left + scale(3), top + (i - start) * row_height(), rc.right - scale(3), top + (i - start + 1) * row_height()};
        if (i == selected_) {
            HBRUSH sel = CreateSolidBrush(kSelected);
            FillRect(dc, &row, sel);
            DeleteObject(sel);
        }
        RECT number = row;
        number.left += scale(6);
        number.right = number.left + scale(18);
        if (numbered_) {
            SetTextColor(dc, kNumber);
            const wchar_t digit[2] = {static_cast<wchar_t>(L'1' + (i - start)), 0};
            DrawTextW(dc, digit, 1, &number, DT_SINGLELINE | DT_VCENTER | DT_LEFT);
        }
        RECT text = row;
        text.left = number.right + scale(6);
        SetTextColor(dc, kText);
        DrawTextW(dc, candidates_[i].c_str(), static_cast<int>(candidates_[i].size()), &text,
                  DT_SINGLELINE | DT_VCENTER | DT_LEFT | DT_NOPREFIX | DT_END_ELLIPSIS);
    }
    const int pages = (static_cast<int>(candidates_.size()) + kPageSize - 1) / kPageSize;
    if (pages > 1 || (!numbered_ && selected_ < 0)) {
        // 何ページ目か。番号なしで出していて、まだ選んでいなければ、Tab で選べること
        RECT footer{rc.left, top + (end - start) * row_height(), rc.right - scale(8), top + (end - start + 1) * row_height()};
        const std::wstring label = pages > 1 ? std::to_wstring(start / kPageSize + 1) + L" / " + std::to_wstring(pages)
                                             : std::wstring(kTabHint);
        SetTextColor(dc, kNumber);
        DrawTextW(dc, label.c_str(), static_cast<int>(label.size()), &footer, DT_SINGLELINE | DT_VCENTER | DT_RIGHT);
    }
    SelectObject(dc, old);
}

LRESULT CALLBACK CandidateWindow::proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_NCCREATE) {
        SetWindowLongPtrW(hwnd, GWLP_USERDATA,
                          reinterpret_cast<LONG_PTR>(reinterpret_cast<CREATESTRUCTW *>(lp)->lpCreateParams));
    }
    auto *self = reinterpret_cast<CandidateWindow *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
        case WM_MOUSEACTIVATE:
            return MA_NOACTIVATE;
        case WM_PAINT: {
            PAINTSTRUCT ps;
            HDC dc = BeginPaint(hwnd, &ps);
            if (self) self->paint(dc);
            EndPaint(hwnd, &ps);
            return 0;
        }
        case WM_LBUTTONUP:
            if (self) {
                const int row = (static_cast<short>(HIWORD(lp)) - self->scale(4)) / self->row_height();
                const int index = self->page_start() + row;
                if (row >= 0 && row < kPageSize && index < static_cast<int>(self->candidates_.size())) {
                    self->on_click_(row + 1);
                }
            }
            return 0;
        case WM_DESTROY:
            if (self) self->hwnd_ = nullptr;
            break;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

}  // namespace jpkbd
