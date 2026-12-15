// キーの処理。どのキーを使うか（OnTestKeyDown）と、使うキーの処理（OnKeyDown）を同じ判定で決める。
#include "edit_session.h"
#include "text_service.h"

namespace jpkbd {

namespace {

// いまのキーボード配列で、このキーが入れる文字（Shift・CapsLock を含めて）。文字でなければ 0
wchar_t char_for(WPARAM vk, LPARAM lp) {
    BYTE state[256];
    if (!GetKeyboardState(state)) return 0;
    wchar_t buf[4] = {};
    // 4 = キーボードの状態（デッドキーなど）を変えない
    const int n = ToUnicodeEx(static_cast<UINT>(vk), (static_cast<UINT>(lp) >> 16) & 0xFF, state, buf, 4, 4, GetKeyboardLayout(0));
    return n == 1 ? buf[0] : 0;
}

}  // namespace

TextService::KeyAction TextService::classify(WPARAM vk, LPARAM lp) const {
    KeyAction a;
    if (!session_ || !open_) return a;
    // Ctrl・Alt との組み合わせはアプリに任せる
    if (GetKeyState(VK_CONTROL) < 0 || GetKeyState(VK_MENU) < 0) return a;
    const bool composing = session_->composing();
    a.shift = GetKeyState(VK_SHIFT) < 0;
    switch (vk) {
        // 入力中でないときの空白は、全角の空白にする設定のときだけ使う（Shift+空白は半角のまま）
        case VK_SPACE: a.key = composing || (session_->takes_idle_space() && !a.shift) ? Key::Space : Key::None; return a;
        case VK_RETURN: a.key = composing ? Key::Enter : Key::None; return a;
        case VK_BACK: a.key = composing ? Key::Backspace : Key::None; return a;
        case VK_ESCAPE: a.key = composing ? Key::Escape : Key::None; return a;
        case VK_UP: a.key = composing ? Key::Up : Key::None; return a;
        case VK_DOWN: a.key = composing ? Key::Down : Key::None; return a;
        // ← → は入力中の文字の途中に入れる位置を動かす。Tab は打っている間の候補（登録した語・英単語の予測）を選ぶ
        case VK_LEFT: a.key = composing ? Key::Left : Key::None; return a;
        case VK_RIGHT: a.key = composing ? Key::Right : Key::None; return a;
        case VK_TAB: a.key = composing ? Key::Tab : Key::None; return a;
        // 入力中にカーソルが入力中の文字から出ないよう、入力中は使って何もしない
        case VK_HOME: case VK_END: case VK_DELETE: case VK_PRIOR: case VK_NEXT:
            a.key = composing ? Key::Swallow : Key::None;
            return a;
        case VK_F6: case VK_F7: case VK_F8: case VK_F9: case VK_F10:
            a.key = composing ? Key::Function : Key::None;
            a.number = static_cast<int>(vk - VK_F1) + 1;
            return a;
        default: break;
    }
    const wchar_t c = char_for(vk, lp);
    if (c < 0x21 || c == 0x7F) return a;
    if (session_->candidates_visible() && c >= L'1' && c <= L'9') {
        a.key = Key::Number;
        a.number = c - L'0';
        return a;
    }
    a.key = Key::Char;
    a.ch = c;
    return a;
}

void TextService::handle(ITfContext *context, const KeyAction &a) {
    // 入力を始めるときは、入力欄のカーソルの前後の文字を変換の文脈にする
    if (a.key == Key::Char && !session_->composing()) read_surrounding(context);
    switch (a.key) {
        case Key::Char: session_->type_char(a.ch); break;
        case Key::Space: session_->space(); break;
        case Key::Enter: session_->enter(); break;
        case Key::Backspace: session_->backspace(); break;
        case Key::Escape: session_->escape(); break;
        case Key::Up: session_->up(); break;
        case Key::Down: session_->down(); break;
        case Key::Left: session_->left(); break;
        case Key::Right: session_->right(); break;
        case Key::Tab: session_->tab(a.shift); break;
        case Key::Number: session_->select_number(a.number); break;
        case Key::Function: session_->function_key(a.number); break;
        case Key::Swallow: case Key::None: return;
    }
    context->AddRef();
    EditSession::run(context, client_, true, [this, context](TfEditCookie ec) {
        apply_view(ec, context);
        context->Release();
    });
}

STDMETHODIMP TextService::OnTestKeyDown(ITfContext *, WPARAM wp, LPARAM lp, BOOL *eaten) {
    if (!eaten) return E_INVALIDARG;
    *eaten = classify(wp, lp).key != Key::None;
    return S_OK;
}

STDMETHODIMP TextService::OnKeyDown(ITfContext *context, WPARAM wp, LPARAM lp, BOOL *eaten) {
    if (!eaten) return E_INVALIDARG;
    const KeyAction a = classify(wp, lp);
    *eaten = a.key != Key::None;
    if (*eaten && context) handle(context, a);
    return S_OK;
}

STDMETHODIMP TextService::OnTestKeyUp(ITfContext *, WPARAM, LPARAM, BOOL *eaten) {
    if (!eaten) return E_INVALIDARG;
    *eaten = FALSE;
    return S_OK;
}

STDMETHODIMP TextService::OnKeyUp(ITfContext *, WPARAM, LPARAM, BOOL *eaten) {
    if (!eaten) return E_INVALIDARG;
    *eaten = FALSE;
    return S_OK;
}

STDMETHODIMP TextService::OnPreservedKey(ITfContext *, REFGUID, BOOL *eaten) {
    if (!eaten) return E_INVALIDARG;
    *eaten = FALSE;
    return S_OK;
}

}  // namespace jpkbd
