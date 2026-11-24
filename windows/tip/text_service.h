// テキストサービス本体。TSF から呼ばれ、キーを LiveSession に渡し、その表示を入力欄と候補ウィンドウに反映する。
//
// - 変換はサーバーに頼む（ConverterClient）。結果は隠しウィンドウへの知らせで受け、編集セッションで反映する
// - 全角（ひらがな）・半角英数の切り替えは、キーボードの開閉の区画（GUID_COMPARTMENT_KEYBOARD_OPENCLOSE）に持つ。
//   CapsLock はサーバーのフックが隠しウィンドウに知らせてくる
#pragma once

#include <windows.h>
#include <msctf.h>

#include <memory>

#include "../common/live.h"
#include "candidate_window.h"
#include "converter_client.h"
#include "language_bar.h"

namespace jpkbd {

class TextService : public ITfTextInputProcessorEx,
                    public ITfThreadMgrEventSink,
                    public ITfKeyEventSink,
                    public ITfCompositionSink,
                    public ITfDisplayAttributeProvider,
                    public ITfCompartmentEventSink {
public:
    TextService();

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // ITfTextInputProcessor(Ex)
    STDMETHODIMP Activate(ITfThreadMgr *thread_mgr, TfClientId client) override;
    STDMETHODIMP ActivateEx(ITfThreadMgr *thread_mgr, TfClientId client, DWORD flags) override;
    STDMETHODIMP Deactivate() override;

    // ITfThreadMgrEventSink
    STDMETHODIMP OnInitDocumentMgr(ITfDocumentMgr *) override { return S_OK; }
    STDMETHODIMP OnUninitDocumentMgr(ITfDocumentMgr *) override { return S_OK; }
    STDMETHODIMP OnSetFocus(ITfDocumentMgr *focus, ITfDocumentMgr *previous) override;
    STDMETHODIMP OnPushContext(ITfContext *) override { return S_OK; }
    STDMETHODIMP OnPopContext(ITfContext *) override { return S_OK; }

    // ITfKeyEventSink
    STDMETHODIMP OnSetFocus(BOOL) override { return S_OK; }
    STDMETHODIMP OnTestKeyDown(ITfContext *context, WPARAM wp, LPARAM lp, BOOL *eaten) override;
    STDMETHODIMP OnTestKeyUp(ITfContext *, WPARAM, LPARAM, BOOL *eaten) override;
    STDMETHODIMP OnKeyDown(ITfContext *context, WPARAM wp, LPARAM lp, BOOL *eaten) override;
    STDMETHODIMP OnKeyUp(ITfContext *, WPARAM, LPARAM, BOOL *eaten) override;
    STDMETHODIMP OnPreservedKey(ITfContext *, REFGUID, BOOL *eaten) override;

    // ITfCompositionSink
    STDMETHODIMP OnCompositionTerminated(TfEditCookie ec, ITfComposition *composition) override;

    // ITfDisplayAttributeProvider
    STDMETHODIMP EnumDisplayAttributeInfo(IEnumTfDisplayAttributeInfo **out) override;
    STDMETHODIMP GetDisplayAttributeInfo(REFGUID guid, ITfDisplayAttributeInfo **out) override;

    // ITfCompartmentEventSink
    STDMETHODIMP OnChange(REFGUID guid) override;

private:
    ~TextService();

    // キー
    enum class Key { None, Char, Space, Enter, Backspace, Escape, Up, Down, Left, Right, Tab, Number, Function, Swallow };
    struct KeyAction {
        Key key = Key::None;
        wchar_t ch = 0;
        int number = 0;
        bool shift = false;
    };
    KeyAction classify(WPARAM vk, LPARAM lp) const;
    void handle(ITfContext *context, const KeyAction &action);

    // 入力を始める前に、入力欄のカーソルの前後の文字を読んで、変換の文脈にする
    void read_surrounding(ITfContext *context);

    // 表示を入力欄に反映する（編集セッションの中）
    void apply_view(TfEditCookie ec, ITfContext *context);
    bool start_composition(TfEditCookie ec, ITfContext *context);
    void end_composition();
    void update_candidates(TfEditCookie ec, ITfContext *context, const LiveView &view);
    void set_attribute(TfEditCookie ec, ITfContext *context, ITfRange *range, TfGuidAtom atom);

    // 入力中の文字をすべて確定する（入力欄を離れるとき、英数に切り替えるときなど）
    void commit_all(ITfContext *context);

    // 全角・半角
    bool is_open() const;
    void set_open(bool open);
    void toggle_open();

    // 隠しウィンドウ（変換の結果と、CapsLock の切り替えの知らせを受ける）
    static LRESULT CALLBACK window_proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp);
    void on_result(ConvertResult *result);
    void on_candidate_click(int number);
    // 打ちかけの「n」を「ん」として変換した結果を、指が止まったら表示に反映する
    void schedule_held();
    void on_held_timer();

    LONG refs_ = 1;
    ITfThreadMgr *thread_mgr_ = nullptr;
    TfClientId client_ = TF_CLIENTID_NULL;
    DWORD thread_mgr_sink_cookie_ = TF_INVALID_COOKIE;
    DWORD compartment_sink_cookie_ = TF_INVALID_COOKIE;
    TfGuidAtom atom_input_ = TF_INVALID_GUIDATOM;
    TfGuidAtom atom_focus_ = TF_INVALID_GUIDATOM;

    ITfComposition *composition_ = nullptr;
    ITfContext *composition_context_ = nullptr;  // 入力中の文字がある入力欄

    HWND window_ = nullptr;
    UINT toggle_message_ = 0;
    std::unique_ptr<LiveSession> session_;
    std::unique_ptr<ConverterClient> converter_;
    std::unique_ptr<CandidateWindow> candidates_;
    LanguageBarButton *language_bar_ = nullptr;
    bool open_ = true;
    // 候補ウィンドウに、打っている間の候補（登録した語・英単語の予測）を出しているか
    bool showing_suggestions_ = false;
};

}  // namespace jpkbd
