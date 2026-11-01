#include "language_bar.h"

#include <olectl.h>

#include "globals.h"

namespace jpkbd {

namespace {

constexpr DWORD kSinkCookie = 1;

// 「あ」「A」の字を描いたアイコンを作る（アイコンのリソースを持たずに済むよう、その場で描く）
HICON make_icon(const wchar_t *label) {
    const int size = GetSystemMetrics(SM_CXSMICON);
    BITMAPINFO bi{};
    bi.bmiHeader.biSize = sizeof(bi.bmiHeader);
    bi.bmiHeader.biWidth = size;
    bi.bmiHeader.biHeight = -size;
    bi.bmiHeader.biPlanes = 1;
    bi.bmiHeader.biBitCount = 32;
    bi.bmiHeader.biCompression = BI_RGB;
    void *bits = nullptr;
    HDC screen = GetDC(nullptr);
    HBITMAP color = CreateDIBSection(screen, &bi, DIB_RGB_COLORS, &bits, nullptr, 0);
    HDC dc = CreateCompatibleDC(screen);
    HGDIOBJ old = SelectObject(dc, color);
    RECT rc{0, 0, size, size};
    // 白い字を描き、字の濃さをそのまま不透明度にする（タスクバーの色に関係なく見えるよう、字だけを残す）
    FillRect(dc, &rc, static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH)));
    HFONT font = CreateFontW(-size * 7 / 8, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                             CLIP_DEFAULT_PRECIS, ANTIALIASED_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    HGDIOBJ old_font = SelectObject(dc, font);
    SetTextColor(dc, RGB(255, 255, 255));
    SetBkMode(dc, TRANSPARENT);
    DrawTextW(dc, label, -1, &rc, DT_CENTER | DT_VCENTER | DT_SINGLELINE);
    SelectObject(dc, old_font);
    DeleteObject(font);
    GdiFlush();
    auto *px = static_cast<DWORD *>(bits);
    for (int i = 0; i < size * size; ++i) {
        const BYTE a = static_cast<BYTE>(px[i] & 0xFF);
        px[i] = (static_cast<DWORD>(a) << 24) | (a << 16) | (a << 8) | a;
    }
    SelectObject(dc, old);
    DeleteDC(dc);
    ReleaseDC(nullptr, screen);
    HBITMAP mask = CreateBitmap(size, size, 1, 1, nullptr);
    ICONINFO ii{TRUE, 0, 0, mask, color};
    HICON icon = CreateIconIndirect(&ii);
    DeleteObject(mask);
    DeleteObject(color);
    return icon;
}

}  // namespace

LanguageBarButton::LanguageBarButton(std::function<void()> on_click) : on_click_(std::move(on_click)) { dll_add_ref(); }

LanguageBarButton::~LanguageBarButton() {
    if (sink_) sink_->Release();
    dll_release();
}

void LanguageBarButton::set_open(bool open) {
    if (open_ == open) return;
    open_ = open;
    if (sink_) sink_->OnUpdate(TF_LBI_ICON | TF_LBI_TEXT | TF_LBI_TOOLTIP);
}

STDMETHODIMP LanguageBarButton::QueryInterface(REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfLangBarItem) || IsEqualIID(riid, IID_ITfLangBarItemButton)) {
        *ppv = static_cast<ITfLangBarItemButton *>(this);
    } else if (IsEqualIID(riid, IID_ITfSource)) {
        *ppv = static_cast<ITfSource *>(this);
    } else {
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    AddRef();
    return S_OK;
}

STDMETHODIMP_(ULONG) LanguageBarButton::AddRef() { return InterlockedIncrement(&refs_); }

STDMETHODIMP_(ULONG) LanguageBarButton::Release() {
    const LONG n = InterlockedDecrement(&refs_);
    if (n == 0) delete this;
    return n;
}

STDMETHODIMP LanguageBarButton::GetInfo(TF_LANGBARITEMINFO *info) {
    if (!info) return E_INVALIDARG;
    info->clsidService = kClsidTextService;
    info->guidItem = kGuidLbiInputMode;
    info->dwStyle = TF_LBI_STYLE_BTN_BUTTON | TF_LBI_STYLE_SHOWNINTRAY;
    info->ulSort = 0;
    lstrcpynW(info->szDescription, L"入力モード", TF_LBI_DESC_MAXLEN);
    return S_OK;
}

STDMETHODIMP LanguageBarButton::GetStatus(DWORD *status) {
    if (!status) return E_INVALIDARG;
    *status = 0;
    return S_OK;
}

STDMETHODIMP LanguageBarButton::Show(BOOL) { return E_NOTIMPL; }

STDMETHODIMP LanguageBarButton::GetTooltipString(BSTR *tooltip) {
    if (!tooltip) return E_INVALIDARG;
    *tooltip = SysAllocString(open_ ? L"ひらがな（CapsLock で半角英数）" : L"半角英数（CapsLock でひらがな）");
    return *tooltip ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP LanguageBarButton::OnClick(TfLBIClick click, POINT, const RECT *) {
    if (click == TF_LBI_CLK_LEFT && on_click_) on_click_();
    return S_OK;
}

STDMETHODIMP LanguageBarButton::InitMenu(ITfMenu *) { return S_OK; }
STDMETHODIMP LanguageBarButton::OnMenuSelect(UINT) { return S_OK; }

STDMETHODIMP LanguageBarButton::GetIcon(HICON *icon) {
    if (!icon) return E_INVALIDARG;
    *icon = make_icon(open_ ? L"あ" : L"A");
    return *icon ? S_OK : E_FAIL;
}

STDMETHODIMP LanguageBarButton::GetText(BSTR *text) {
    if (!text) return E_INVALIDARG;
    *text = SysAllocString(open_ ? L"あ" : L"A");
    return *text ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP LanguageBarButton::AdviseSink(REFIID riid, IUnknown *unk, DWORD *cookie) {
    if (!IsEqualIID(riid, IID_ITfLangBarItemSink)) return CONNECT_E_CANNOTCONNECT;
    if (sink_) return CONNECT_E_ADVISELIMIT;
    if (FAILED(unk->QueryInterface(IID_ITfLangBarItemSink, reinterpret_cast<void **>(&sink_)))) {
        sink_ = nullptr;
        return E_NOINTERFACE;
    }
    *cookie = kSinkCookie;
    return S_OK;
}

STDMETHODIMP LanguageBarButton::UnadviseSink(DWORD cookie) {
    if (cookie != kSinkCookie || !sink_) return CONNECT_E_NOCONNECTION;
    sink_->Release();
    sink_ = nullptr;
    return S_OK;
}

}  // namespace jpkbd
