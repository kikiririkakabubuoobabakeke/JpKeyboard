#include "text_service.h"

#include <algorithm>
#include <new>
#include <string>

#include "../common/names.h"
#include "display_attribute.h"
#include "edit_session.h"
#include "globals.h"

namespace jpkbd {

namespace {

constexpr UINT kResultMessage = WM_APP + 1;
// 待たせている変換結果（打ちかけの「n」を「ん」として変換したもの）を、指が止まったら反映するためのタイマー
constexpr UINT_PTR kHeldTimer = 1;

std::wstring dll_dir() {
    wchar_t path[MAX_PATH];
    const DWORD n = GetModuleFileNameW(g_instance, path, MAX_PATH);
    std::wstring s(path, n);
    return s.substr(0, s.find_last_of(L'\\'));
}

ITfCompartment *open_close_compartment(ITfThreadMgr *thread_mgr) {
    ITfCompartmentMgr *mgr = nullptr;
    if (!thread_mgr || FAILED(thread_mgr->QueryInterface(IID_ITfCompartmentMgr, reinterpret_cast<void **>(&mgr)))) {
        return nullptr;
    }
    ITfCompartment *compartment = nullptr;
    mgr->GetCompartment(GUID_COMPARTMENT_KEYBOARD_OPENCLOSE, &compartment);
    mgr->Release();
    return compartment;
}

}  // namespace

TextService::TextService() { dll_add_ref(); }
TextService::~TextService() { dll_release(); }

STDMETHODIMP TextService::QueryInterface(REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    *ppv = nullptr;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfTextInputProcessor)) {
        *ppv = static_cast<ITfTextInputProcessor *>(this);
    } else if (IsEqualIID(riid, IID_ITfTextInputProcessorEx)) {
        *ppv = static_cast<ITfTextInputProcessorEx *>(this);
    } else if (IsEqualIID(riid, IID_ITfThreadMgrEventSink)) {
        *ppv = static_cast<ITfThreadMgrEventSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfKeyEventSink)) {
        *ppv = static_cast<ITfKeyEventSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfCompositionSink)) {
        *ppv = static_cast<ITfCompositionSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfDisplayAttributeProvider)) {
        *ppv = static_cast<ITfDisplayAttributeProvider *>(this);
    } else if (IsEqualIID(riid, IID_ITfCompartmentEventSink)) {
        *ppv = static_cast<ITfCompartmentEventSink *>(this);
    } else {
        return E_NOINTERFACE;
    }
    AddRef();
    return S_OK;
}

STDMETHODIMP_(ULONG) TextService::AddRef() { return InterlockedIncrement(&refs_); }

STDMETHODIMP_(ULONG) TextService::Release() {
    const LONG n = InterlockedDecrement(&refs_);
    if (n == 0) delete this;
    return n;
}

STDMETHODIMP TextService::Activate(ITfThreadMgr *thread_mgr, TfClientId client) { return ActivateEx(thread_mgr, client, 0); }

STDMETHODIMP TextService::ActivateEx(ITfThreadMgr *thread_mgr, TfClientId client, DWORD) {
    thread_mgr_ = thread_mgr;
    thread_mgr_->AddRef();
    client_ = client;

    ITfSource *source = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&source)))) {
        source->AdviseSink(IID_ITfThreadMgrEventSink, static_cast<ITfThreadMgrEventSink *>(this), &thread_mgr_sink_cookie_);
        source->Release();
    }
    ITfKeystrokeMgr *keystroke = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfKeystrokeMgr, reinterpret_cast<void **>(&keystroke)))) {
        keystroke->AdviseKeyEventSink(client_, static_cast<ITfKeyEventSink *>(this), TRUE);
        keystroke->Release();
    }
    ITfCategoryMgr *category = nullptr;
    if (SUCCEEDED(CoCreateInstance(CLSID_TF_CategoryMgr, nullptr, CLSCTX_INPROC_SERVER, IID_ITfCategoryMgr,
                                   reinterpret_cast<void **>(&category)))) {
        category->RegisterGUID(kGuidAttrInput, &atom_input_);
        category->RegisterGUID(kGuidAttrFocus, &atom_focus_);
        category->Release();
    }

    // 隠しウィンドウ。サーバーのキーボードのフックが探せるよう、メッセージ専用ではなく見えない通常のウィンドウにする
    static bool registered = false;
    if (!registered) {
        WNDCLASSEXW wc{sizeof(wc)};
        wc.lpfnWndProc = window_proc;
        wc.hInstance = g_instance;
        wc.lpszClassName = kTipWindowClass;
        registered = RegisterClassExW(&wc) != 0 || GetLastError() == ERROR_CLASS_ALREADY_EXISTS;
    }
    window_ = CreateWindowExW(WS_EX_TOOLWINDOW, kTipWindowClass, L"", WS_POPUP, 0, 0, 0, 0, nullptr, nullptr, g_instance, this);
    toggle_message_ = RegisterWindowMessageW(kToggleMessage);

    session_ = std::make_unique<LiveSession>([this](const ConvertRequest &r) {
        if (converter_) converter_->send(r);
    });
    converter_ = std::make_unique<ConverterClient>(window_, kResultMessage, dll_dir());
    candidates_ = std::make_unique<CandidateWindow>([this](int number) { on_candidate_click(number); });

    ITfLangBarItemMgr *langbar = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfLangBarItemMgr, reinterpret_cast<void **>(&langbar)))) {
        language_bar_ = new LanguageBarButton([this] { toggle_open(); });
        langbar->AddItem(language_bar_);
        langbar->Release();
    }

    // 全角・半角は区画に持つ。まだ決まっていなければ全角（ひらがな）から始める
    if (ITfCompartment *compartment = open_close_compartment(thread_mgr_)) {
        VARIANT v;
        VariantInit(&v);
        const bool has_value = SUCCEEDED(compartment->GetValue(&v)) && v.vt == VT_I4;
        open_ = has_value ? v.lVal != 0 : true;
        ITfSource *cs = nullptr;
        if (SUCCEEDED(compartment->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&cs)))) {
            cs->AdviseSink(IID_ITfCompartmentEventSink, static_cast<ITfCompartmentEventSink *>(this), &compartment_sink_cookie_);
            cs->Release();
        }
        compartment->Release();
    }
    set_open(open_);
    if (language_bar_) language_bar_->set_open(open_);
    return S_OK;
}

STDMETHODIMP TextService::Deactivate() {
    if (composition_context_) commit_all(composition_context_);
    end_composition();
    candidates_.reset();
    converter_.reset();
    session_.reset();

    if (language_bar_) {
        ITfLangBarItemMgr *langbar = nullptr;
        if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfLangBarItemMgr, reinterpret_cast<void **>(&langbar)))) {
            langbar->RemoveItem(language_bar_);
            langbar->Release();
        }
        language_bar_->detach();
        language_bar_->Release();
        language_bar_ = nullptr;
    }
    if (compartment_sink_cookie_ != TF_INVALID_COOKIE) {
        if (ITfCompartment *compartment = open_close_compartment(thread_mgr_)) {
            ITfSource *cs = nullptr;
            if (SUCCEEDED(compartment->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&cs)))) {
                cs->UnadviseSink(compartment_sink_cookie_);
                cs->Release();
            }
            compartment->Release();
        }
        compartment_sink_cookie_ = TF_INVALID_COOKIE;
    }
    ITfKeystrokeMgr *keystroke = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfKeystrokeMgr, reinterpret_cast<void **>(&keystroke)))) {
        keystroke->UnadviseKeyEventSink(client_);
        keystroke->Release();
    }
    if (thread_mgr_sink_cookie_ != TF_INVALID_COOKIE) {
        ITfSource *source = nullptr;
        if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&source)))) {
            source->UnadviseSink(thread_mgr_sink_cookie_);
            source->Release();
        }
        thread_mgr_sink_cookie_ = TF_INVALID_COOKIE;
    }
    if (window_) DestroyWindow(window_);
    window_ = nullptr;
    thread_mgr_->Release();
    thread_mgr_ = nullptr;
    client_ = TF_CLIENTID_NULL;
    return S_OK;
}

STDMETHODIMP TextService::OnSetFocus(ITfDocumentMgr *, ITfDocumentMgr *) {
    // 入力欄が変わったら、入力中の文字は確定し、文脈は捨てる
    if (session_ && session_->composing() && composition_context_) commit_all(composition_context_);
    if (session_) session_->reset_context();
    if (candidates_) candidates_->hide();
    return S_OK;
}

STDMETHODIMP TextService::OnCompositionTerminated(TfEditCookie, ITfComposition *composition) {
    // アプリが入力中の状態を終わらせた（クリックで別の場所に移ったなど）。入力中の文字はアプリに残っている
    if (composition == composition_) {
        end_composition();
        if (session_) session_->reset();
        if (candidates_) candidates_->hide();
    }
    return S_OK;
}

STDMETHODIMP TextService::EnumDisplayAttributeInfo(IEnumTfDisplayAttributeInfo **out) {
    if (!out) return E_INVALIDARG;
    *out = new (std::nothrow) jpkbd::EnumDisplayAttributeInfo();
    return *out ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP TextService::GetDisplayAttributeInfo(REFGUID guid, ITfDisplayAttributeInfo **out) {
    if (!out) return E_INVALIDARG;
    *out = nullptr;
    if (IsEqualGUID(guid, kGuidAttrInput)) *out = new (std::nothrow) DisplayAttributeInfo(false);
    else if (IsEqualGUID(guid, kGuidAttrFocus)) *out = new (std::nothrow) DisplayAttributeInfo(true);
    else return E_INVALIDARG;
    return *out ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP TextService::OnChange(REFGUID guid) {
    // タスクバーなど、ほかから全角・半角が切り替えられた
    if (!IsEqualGUID(guid, GUID_COMPARTMENT_KEYBOARD_OPENCLOSE)) return S_OK;
    const bool open = is_open();
    if (open == open_) return S_OK;
    if (!open && session_ && session_->composing() && composition_context_) commit_all(composition_context_);
    open_ = open;
    if (language_bar_) language_bar_->set_open(open_);
    if (candidates_) candidates_->hide();
    return S_OK;
}

bool TextService::is_open() const {
    bool open = open_;
    if (ITfCompartment *compartment = open_close_compartment(thread_mgr_)) {
        VARIANT v;
        VariantInit(&v);
        if (SUCCEEDED(compartment->GetValue(&v)) && v.vt == VT_I4) open = v.lVal != 0;
        compartment->Release();
    }
    return open;
}

void TextService::set_open(bool open) {
    if (!open && session_ && session_->composing() && composition_context_) commit_all(composition_context_);
    open_ = open;
    if (ITfCompartment *compartment = open_close_compartment(thread_mgr_)) {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_I4;
        v.lVal = open ? 1 : 0;
        compartment->SetValue(client_, &v);
        compartment->Release();
    }
    if (language_bar_) language_bar_->set_open(open_);
    if (candidates_) candidates_->hide();
}

void TextService::toggle_open() { set_open(!open_); }

void TextService::commit_all(ITfContext *context) {
    if (!session_ || !context) return;
    session_->commit_all();
    // すぐに編集させてもらえないときは後で動くので、それまで入力欄を手放さない
    context->AddRef();
    EditSession::run(context, client_, true, [this, context](TfEditCookie ec) {
        apply_view(ec, context);
        context->Release();
    });
}

void TextService::end_composition() {
    if (composition_) composition_->Release();
    composition_ = nullptr;
    if (composition_context_) composition_context_->Release();
    composition_context_ = nullptr;
}

bool TextService::start_composition(TfEditCookie ec, ITfContext *context) {
    ITfInsertAtSelection *insert = nullptr;
    if (FAILED(context->QueryInterface(IID_ITfInsertAtSelection, reinterpret_cast<void **>(&insert)))) return false;
    ITfRange *range = nullptr;
    const HRESULT hr = insert->InsertTextAtSelection(ec, TF_IAS_QUERYONLY, nullptr, 0, &range);
    insert->Release();
    if (FAILED(hr) || !range) return false;
    ITfContextComposition *cc = nullptr;
    bool ok = false;
    if (SUCCEEDED(context->QueryInterface(IID_ITfContextComposition, reinterpret_cast<void **>(&cc)))) {
        ITfComposition *composition = nullptr;
        if (SUCCEEDED(cc->StartComposition(ec, range, static_cast<ITfCompositionSink *>(this), &composition)) && composition) {
            composition_ = composition;
            composition_context_ = context;
            composition_context_->AddRef();
            ok = true;
        }
        cc->Release();
    }
    range->Release();
    return ok;
}

void TextService::set_attribute(TfEditCookie ec, ITfContext *context, ITfRange *range, TfGuidAtom atom) {
    ITfProperty *property = nullptr;
    if (FAILED(context->GetProperty(GUID_PROP_ATTRIBUTE, &property))) return;
    if (atom == TF_INVALID_GUIDATOM) {
        property->Clear(ec, range);
    } else {
        VARIANT v;
        VariantInit(&v);
        v.vt = VT_I4;
        v.lVal = static_cast<LONG>(atom);
        property->SetValue(ec, range, &v);
    }
    property->Release();
}

namespace {

// カーソルを range の終わりに置く
void select_end(TfEditCookie ec, ITfContext *context, ITfRange *range) {
    ITfRange *end = nullptr;
    if (FAILED(range->Clone(&end))) return;
    end->Collapse(ec, TF_ANCHOR_END);
    TF_SELECTION sel{};
    sel.range = end;
    sel.style.ase = TF_AE_NONE;
    sel.style.fInterimChar = FALSE;
    context->SetSelection(ec, 1, &sel);
    end->Release();
}

// カーソルを range の先頭から offset 文字のところに置く（挿入の位置）
void select_at(TfEditCookie ec, ITfContext *context, ITfRange *range, size_t offset) {
    ITfRange *at = nullptr;
    if (FAILED(range->Clone(&at))) return;
    at->Collapse(ec, TF_ANCHOR_START);
    LONG shifted = 0;
    at->ShiftStart(ec, static_cast<LONG>(offset), &shifted, nullptr);
    at->Collapse(ec, TF_ANCHOR_START);
    TF_SELECTION sel{};
    sel.range = at;
    sel.style.ase = TF_AE_NONE;
    sel.style.fInterimChar = FALSE;
    context->SetSelection(ec, 1, &sel);
    at->Release();
}

// 入力欄の文字を最大 max 文字読む。埋め込みの印（画像など）は除く
std::wstring range_text(TfEditCookie ec, ITfRange *range, ULONG max) {
    std::wstring buf(max, L'\0');
    ULONG got = 0;
    if (FAILED(range->GetText(ec, 0, &buf[0], max, &got))) return {};
    buf.resize(got);
    buf.erase(std::remove(buf.begin(), buf.end(), static_cast<wchar_t>(TS_CHAR_EMBEDDED)), buf.end());
    return buf;
}

// 変換の文脈にする、カーソルの前と後ろの文字数（余分に読んでおき、LiveSession が切る）
constexpr LONG kSurroundingLeft = 64;
constexpr LONG kSurroundingRight = 64;

}  // namespace

void TextService::read_surrounding(ITfContext *context) {
    if (!session_ || !context) return;
    std::wstring left, right;
    bool ok = false;
    EditSession::read(context, client_, [&](TfEditCookie ec) {
        TF_SELECTION sel{};
        ULONG fetched = 0;
        if (FAILED(context->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &sel, &fetched)) || fetched == 0 || !sel.range) return;
        ITfRange *before = nullptr;
        if (SUCCEEDED(sel.range->Clone(&before))) {
            before->Collapse(ec, TF_ANCHOR_START);
            LONG shifted = 0;
            if (SUCCEEDED(before->ShiftStart(ec, -kSurroundingLeft, &shifted, nullptr))) {
                left = range_text(ec, before, static_cast<ULONG>(kSurroundingLeft));
                ok = true;
            }
            before->Release();
        }
        ITfRange *after = nullptr;
        if (SUCCEEDED(sel.range->Clone(&after))) {
            after->Collapse(ec, TF_ANCHOR_END);
            LONG shifted = 0;
            if (SUCCEEDED(after->ShiftEnd(ec, kSurroundingRight, &shifted, nullptr))) {
                right = range_text(ec, after, static_cast<ULONG>(kSurroundingRight));
            }
            after->Release();
        }
        sel.range->Release();
    });
    // 読めなかったアプリでは、いままでどおり、このキーボードで確定した文字だけを文脈にする
    if (ok) session_->set_surrounding(left, right);
}

void TextService::apply_view(TfEditCookie ec, ITfContext *context) {
    if (!session_) return;
    const LiveView view = session_->take_view();
    if (!view.commit.empty()) {
        if (!composition_ && !start_composition(ec, context)) return;
        ITfRange *range = nullptr;
        if (SUCCEEDED(composition_->GetRange(&range))) {
            range->SetText(ec, 0, view.commit.c_str(), static_cast<LONG>(view.commit.size()));
            set_attribute(ec, context, range, TF_INVALID_GUIDATOM);
            select_end(ec, context, range);
            range->Release();
        }
        composition_->EndComposition(ec);
        end_composition();
    }
    if (!view.composition.empty()) {
        if (!composition_ && !start_composition(ec, context)) return;
        ITfRange *range = nullptr;
        if (SUCCEEDED(composition_->GetRange(&range))) {
            range->SetText(ec, 0, view.composition.c_str(), static_cast<LONG>(view.composition.size()));
            set_attribute(ec, context, range, atom_input_);
            if (view.focus_length > 0) {
                ITfRange *focus = nullptr;
                if (SUCCEEDED(range->Clone(&focus))) {
                    focus->Collapse(ec, TF_ANCHOR_START);
                    LONG shifted = 0;
                    focus->ShiftEnd(ec, static_cast<LONG>(view.focus_length), &shifted, nullptr);
                    set_attribute(ec, context, focus, atom_focus_);
                    focus->Release();
                }
            }
            if (view.caret != LiveView::kNoCaret && view.caret < view.composition.size()) {
                select_at(ec, context, range, view.caret);
            } else {
                select_end(ec, context, range);
            }
            range->Release();
        }
    } else if (composition_) {
        ITfRange *range = nullptr;
        if (SUCCEEDED(composition_->GetRange(&range))) {
            range->SetText(ec, 0, L"", 0);
            range->Release();
        }
        composition_->EndComposition(ec);
        end_composition();
    }
    update_candidates(ec, context, view);
}

void TextService::update_candidates(TfEditCookie ec, ITfContext *context, const LiveView &view) {
    if (!candidates_) return;
    // 候補を選んでいないときは、打っている間の候補（登録した語・英単語の予測）があれば、番号なしで出す
    const bool suggestions = !view.candidates_visible && !view.suggestions.empty();
    showing_suggestions_ = false;
    if ((!view.candidates_visible && !suggestions) || !composition_) {
        candidates_->hide();
        return;
    }
    RECT rc{};
    bool have_rect = false;
    ITfRange *range = nullptr;
    ITfContextView *context_view = nullptr;
    if (SUCCEEDED(composition_->GetRange(&range)) && SUCCEEDED(context->GetActiveView(&context_view))) {
        BOOL clipped = FALSE;
        have_rect = SUCCEEDED(context_view->GetTextExt(ec, range, &rc, &clipped));
    }
    if (context_view) context_view->Release();
    if (range) range->Release();
    if (!have_rect) {
        // 位置を教えてくれないアプリでは、カーソルの位置を使う
        GUITHREADINFO info{sizeof(info)};
        if (GetGUIThreadInfo(GetCurrentThreadId(), &info) && info.hwndCaret) {
            rc = info.rcCaret;
            MapWindowPoints(info.hwndCaret, nullptr, reinterpret_cast<POINT *>(&rc), 2);
        }
    }
    if (suggestions) {
        showing_suggestions_ = true;
        candidates_->show(rc, view.suggestions, view.suggestion_selected, false);
    } else {
        candidates_->show(rc, view.candidates, view.selected, true);
    }
}

LRESULT CALLBACK TextService::window_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_NCCREATE) {
        SetWindowLongPtrW(hwnd, GWLP_USERDATA,
                          reinterpret_cast<LONG_PTR>(reinterpret_cast<CREATESTRUCTW *>(lp)->lpCreateParams));
    }
    auto *self = reinterpret_cast<TextService *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    if (msg == kResultMessage) {
        auto *result = reinterpret_cast<ConvertResult *>(lp);
        if (self) self->on_result(result); else delete result;
        return 0;
    }
    if (msg == WM_TIMER && wp == kHeldTimer) {
        KillTimer(hwnd, kHeldTimer);
        if (self) self->on_held_timer();
        return 0;
    }
    if (self && msg == self->toggle_message_ && msg != 0) {
        self->toggle_open();
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wp, lp);
}

void TextService::on_result(ConvertResult *result) {
    std::unique_ptr<ConvertResult> owned(result);
    if (!session_ || !composition_context_) return;
    session_->on_result(*owned);
    schedule_held();
    ITfContext *context = composition_context_;
    context->AddRef();
    EditSession::run(context, client_, false, [this, context](TfEditCookie ec) {
        apply_view(ec, context);
        context->Release();
    });
}

// 変換結果を待たせていれば、反映してよくなる時刻にタイマーをかける。待たせていなければタイマーを止める
void TextService::schedule_held() {
    if (!window_ || !session_) return;
    const int wait = session_->held_wait_ms();
    if (wait < 0) {
        KillTimer(window_, kHeldTimer);
        return;
    }
    SetTimer(window_, kHeldTimer, static_cast<UINT>(wait > 0 ? wait : 1), nullptr);
}

void TextService::on_held_timer() {
    if (!session_ || !composition_context_) return;
    const int wait = session_->held_wait_ms();
    if (wait < 0) return;  // 続きを打ったなどで、もう待たせていない
    if (wait > 0) {
        // 待っている間にキーが押された。そこから数え直す
        SetTimer(window_, kHeldTimer, static_cast<UINT>(wait), nullptr);
        return;
    }
    if (!session_->apply_held()) return;
    ITfContext *context = composition_context_;
    context->AddRef();
    EditSession::run(context, client_, false, [this, context](TfEditCookie ec) {
        apply_view(ec, context);
        context->Release();
    });
}

void TextService::on_candidate_click(int number) {
    if (!session_ || !composition_context_) return;
    // 打っている間の候補は1ページに収まる（多くて6個）ので、番号がそのまま先頭からの位置
    const bool picked = showing_suggestions_ ? session_->pick_suggestion(number - 1) : session_->select_number(number);
    if (!picked) return;
    ITfContext *context = composition_context_;
    context->AddRef();
    EditSession::run(context, client_, false, [this, context](TfEditCookie ec) {
        apply_view(ec, context);
        context->Release();
    });
}

}  // namespace jpkbd
