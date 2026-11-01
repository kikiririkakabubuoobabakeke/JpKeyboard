#include "display_attribute.h"

#include <new>

#include "globals.h"

namespace jpkbd {

namespace {

constexpr ULONG kCount = 2;

}  // namespace

DisplayAttributeInfo::DisplayAttributeInfo(bool focus) : focus_(focus) { dll_add_ref(); }
DisplayAttributeInfo::~DisplayAttributeInfo() { dll_release(); }

STDMETHODIMP DisplayAttributeInfo::QueryInterface(REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfDisplayAttributeInfo)) {
        *ppv = static_cast<ITfDisplayAttributeInfo *>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) DisplayAttributeInfo::AddRef() { return InterlockedIncrement(&refs_); }

STDMETHODIMP_(ULONG) DisplayAttributeInfo::Release() {
    const LONG n = InterlockedDecrement(&refs_);
    if (n == 0) delete this;
    return n;
}

STDMETHODIMP DisplayAttributeInfo::GetGUID(GUID *guid) {
    if (!guid) return E_INVALIDARG;
    *guid = focus_ ? kGuidAttrFocus : kGuidAttrInput;
    return S_OK;
}

STDMETHODIMP DisplayAttributeInfo::GetDescription(BSTR *description) {
    if (!description) return E_INVALIDARG;
    *description = SysAllocString(focus_ ? L"JpKeyboard 変換中の文節" : L"JpKeyboard 入力中");
    return *description ? S_OK : E_OUTOFMEMORY;
}

TF_DISPLAYATTRIBUTE DisplayAttributeInfo::attribute(bool focus) {
    TF_DISPLAYATTRIBUTE a{};
    a.crText.type = TF_CT_NONE;
    a.crBk.type = TF_CT_NONE;
    a.crLine.type = TF_CT_NONE;
    a.lsStyle = TF_LS_SOLID;
    a.fBoldLine = focus ? TRUE : FALSE;
    a.bAttr = focus ? TF_ATTR_TARGET_CONVERTED : TF_ATTR_INPUT;
    return a;
}

STDMETHODIMP DisplayAttributeInfo::GetAttributeInfo(TF_DISPLAYATTRIBUTE *attribute) {
    if (!attribute) return E_INVALIDARG;
    *attribute = DisplayAttributeInfo::attribute(focus_);
    return S_OK;
}

STDMETHODIMP DisplayAttributeInfo::SetAttributeInfo(const TF_DISPLAYATTRIBUTE *) { return E_NOTIMPL; }
STDMETHODIMP DisplayAttributeInfo::Reset() { return S_OK; }

EnumDisplayAttributeInfo::EnumDisplayAttributeInfo() { dll_add_ref(); }
EnumDisplayAttributeInfo::~EnumDisplayAttributeInfo() { dll_release(); }

STDMETHODIMP EnumDisplayAttributeInfo::QueryInterface(REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IEnumTfDisplayAttributeInfo)) {
        *ppv = static_cast<IEnumTfDisplayAttributeInfo *>(this);
        AddRef();
        return S_OK;
    }
    *ppv = nullptr;
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) EnumDisplayAttributeInfo::AddRef() { return InterlockedIncrement(&refs_); }

STDMETHODIMP_(ULONG) EnumDisplayAttributeInfo::Release() {
    const LONG n = InterlockedDecrement(&refs_);
    if (n == 0) delete this;
    return n;
}

STDMETHODIMP EnumDisplayAttributeInfo::Clone(IEnumTfDisplayAttributeInfo **out) {
    if (!out) return E_INVALIDARG;
    auto *e = new (std::nothrow) EnumDisplayAttributeInfo();
    if (!e) return E_OUTOFMEMORY;
    e->index_ = index_;
    *out = e;
    return S_OK;
}

STDMETHODIMP EnumDisplayAttributeInfo::Next(ULONG count, ITfDisplayAttributeInfo **out, ULONG *fetched) {
    if (!out) return E_INVALIDARG;
    ULONG n = 0;
    while (n < count && index_ < kCount) {
        out[n++] = new DisplayAttributeInfo(index_ == 1);
        ++index_;
    }
    if (fetched) *fetched = n;
    return n == count ? S_OK : S_FALSE;
}

STDMETHODIMP EnumDisplayAttributeInfo::Reset() {
    index_ = 0;
    return S_OK;
}

STDMETHODIMP EnumDisplayAttributeInfo::Skip(ULONG count) {
    index_ += count;
    return index_ <= kCount ? S_OK : S_FALSE;
}

}  // namespace jpkbd
