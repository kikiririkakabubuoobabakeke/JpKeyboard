// 入力欄の文字を書き換えるための編集セッション。TSF は、文字の読み書きをこの中でしか許さない。
#pragma once

#include <windows.h>
#include <msctf.h>

#include <functional>

namespace jpkbd {

class EditSession : public ITfEditSession {
public:
    explicit EditSession(std::function<void(TfEditCookie)> body) : body_(std::move(body)) {}

    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;
    STDMETHODIMP DoEditSession(TfEditCookie ec) override;

    // body を編集セッションの中で動かす。sync なら、すぐに（キーの処理の中など）
    static HRESULT run(ITfContext *context, TfClientId client, bool sync, std::function<void(TfEditCookie)> body);
    // body を読むだけの編集セッションの中で、すぐに動かす。すぐに動かせなければ動かさずに false
    // （後で動かすことはしないので、body は呼び出し元の変数を参照してよい）
    static bool read(ITfContext *context, TfClientId client, std::function<void(TfEditCookie)> body);

private:
    virtual ~EditSession() = default;
    LONG refs_ = 1;
    std::function<void(TfEditCookie)> body_;
};

}  // namespace jpkbd
