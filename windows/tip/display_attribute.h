// 入力中の文字の見た目（下線など）。アプリはこれを見て入力中の文字を描く。
#pragma once

#include <windows.h>
#include <msctf.h>

namespace jpkbd {

class DisplayAttributeInfo : public ITfDisplayAttributeInfo {
public:
    // focus なら候補を選んでいる文節（太い下線）、そうでなければ入力中の文字（細い下線）
    explicit DisplayAttributeInfo(bool focus);

    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    STDMETHODIMP GetGUID(GUID *guid) override;
    STDMETHODIMP GetDescription(BSTR *description) override;
    STDMETHODIMP GetAttributeInfo(TF_DISPLAYATTRIBUTE *attribute) override;
    STDMETHODIMP SetAttributeInfo(const TF_DISPLAYATTRIBUTE *attribute) override;
    STDMETHODIMP Reset() override;

    static TF_DISPLAYATTRIBUTE attribute(bool focus);

private:
    virtual ~DisplayAttributeInfo();
    LONG refs_ = 1;
    bool focus_;
};

class EnumDisplayAttributeInfo : public IEnumTfDisplayAttributeInfo {
public:
    EnumDisplayAttributeInfo();

    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    STDMETHODIMP Clone(IEnumTfDisplayAttributeInfo **out) override;
    STDMETHODIMP Next(ULONG count, ITfDisplayAttributeInfo **out, ULONG *fetched) override;
    STDMETHODIMP Reset() override;
    STDMETHODIMP Skip(ULONG count) override;

private:
    virtual ~EnumDisplayAttributeInfo();
    LONG refs_ = 1;
    ULONG index_ = 0;
};

}  // namespace jpkbd
