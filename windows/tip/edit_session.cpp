#include "edit_session.h"

#include "globals.h"

namespace jpkbd {

STDMETHODIMP EditSession::QueryInterface(REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfEditSession)) {
        *ppv = static_cast<ITfEditSession *>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) EditSession::AddRef() { return InterlockedIncrement(&refs_); }

STDMETHODIMP_(ULONG) EditSession::Release() {
    const LONG n = InterlockedDecrement(&refs_);
    if (n == 0) delete this;
    return n;
}

STDMETHODIMP EditSession::DoEditSession(TfEditCookie ec) {
    body_(ec);
    return S_OK;
}

HRESULT EditSession::run(ITfContext *context, TfClientId client, bool sync, std::function<void(TfEditCookie)> body) {
    if (!context) return E_INVALIDARG;
    auto *session = new EditSession(std::move(body));
    HRESULT session_hr = S_OK;
    const DWORD flags = TF_ES_READWRITE | (sync ? TF_ES_SYNC : TF_ES_ASYNCDONTCARE);
    HRESULT hr = context->RequestEditSession(client, session, flags, &session_hr);
    // すぐには編集させてもらえないとき（キーの処理の外など）は、できるときにしてもらう
    if (sync && (hr == TF_E_SYNCHRONOUS || session_hr == TF_E_SYNCHRONOUS)) {
        hr = context->RequestEditSession(client, session, TF_ES_READWRITE | TF_ES_ASYNCDONTCARE, &session_hr);
    }
    session->Release();
    return FAILED(hr) ? hr : session_hr;
}

bool EditSession::read(ITfContext *context, TfClientId client, std::function<void(TfEditCookie)> body) {
    if (!context) return false;
    bool ran = false;
    auto *session = new EditSession([&ran, &body](TfEditCookie ec) {
        ran = true;
        body(ec);
    });
    HRESULT session_hr = S_OK;
    // TF_ES_SYNC だけなので、すぐに動かせなければ TF_E_SYNCHRONOUS で断られ、後回しにはならない
    const HRESULT hr = context->RequestEditSession(client, session, TF_ES_READ | TF_ES_SYNC, &session_hr);
    session->Release();
    return SUCCEEDED(hr) && SUCCEEDED(session_hr) && ran;
}

}  // namespace jpkbd
