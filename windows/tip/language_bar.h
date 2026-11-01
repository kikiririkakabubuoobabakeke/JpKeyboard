// タスクバーの入力モードの表示（「あ」「A」）。押すと切り替える。
#pragma once

#include <windows.h>
#include <msctf.h>

#include <functional>

namespace jpkbd {

class LanguageBarButton : public ITfLangBarItemButton, public ITfSource {
public:
    explicit LanguageBarButton(std::function<void()> on_click);

    // 表示を切り替える（open なら「あ」）
    void set_open(bool open);
    // TSF から外す前に呼ぶ（押したときの処理がもう動かないようにする）
    void detach() { on_click_ = nullptr; }

    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    STDMETHODIMP GetInfo(TF_LANGBARITEMINFO *info) override;
    STDMETHODIMP GetStatus(DWORD *status) override;
    STDMETHODIMP Show(BOOL show) override;
    STDMETHODIMP GetTooltipString(BSTR *tooltip) override;

    STDMETHODIMP OnClick(TfLBIClick click, POINT pt, const RECT *area) override;
    STDMETHODIMP InitMenu(ITfMenu *menu) override;
    STDMETHODIMP OnMenuSelect(UINT id) override;
    STDMETHODIMP GetIcon(HICON *icon) override;
    STDMETHODIMP GetText(BSTR *text) override;

    STDMETHODIMP AdviseSink(REFIID riid, IUnknown *unk, DWORD *cookie) override;
    STDMETHODIMP UnadviseSink(DWORD cookie) override;

private:
    virtual ~LanguageBarButton();
    LONG refs_ = 1;
    bool open_ = true;
    std::function<void()> on_click_;
    ITfLangBarItemSink *sink_ = nullptr;
};

}  // namespace jpkbd
