#include "register.h"

#include <windows.h>
#include <msctf.h>

#include <string>

#include "globals.h"

namespace jpkbd {

namespace {

// テキストサービスの分類。キーボード、表示の属性、ストアアプリでも使う、タスクバーの入力モード表示など
const GUID kCategories[] = {
    GUID_TFCAT_TIP_KEYBOARD,
    GUID_TFCAT_DISPLAYATTRIBUTEPROVIDER,
    GUID_TFCAT_TIPCAP_IMMERSIVESUPPORT,
    GUID_TFCAT_TIPCAP_SYSTRAYSUPPORT,
    GUID_TFCAT_TIPCAP_INPUTMODECOMPARTMENT,
    GUID_TFCAT_TIPCAP_UIELEMENTENABLED,
};

std::wstring clsid_key() {
    wchar_t guid[64];
    StringFromGUID2(kClsidTextService, guid, 64);
    return std::wstring(L"CLSID\\") + guid;
}

std::wstring module_path() {
    wchar_t path[MAX_PATH];
    const DWORD n = GetModuleFileNameW(g_instance, path, MAX_PATH);
    return std::wstring(path, n);
}

bool set_string(HKEY key, const wchar_t *name, const std::wstring &value) {
    return RegSetValueExW(key, name, 0, REG_SZ, reinterpret_cast<const BYTE *>(value.c_str()),
                          static_cast<DWORD>((value.size() + 1) * sizeof(wchar_t))) == ERROR_SUCCESS;
}

}  // namespace

bool register_server() {
    HKEY key = nullptr;
    if (RegCreateKeyExW(HKEY_CLASSES_ROOT, clsid_key().c_str(), 0, nullptr, 0, KEY_WRITE, nullptr, &key, nullptr) != ERROR_SUCCESS) {
        return false;
    }
    bool ok = set_string(key, nullptr, kDescription);
    HKEY inproc = nullptr;
    if (ok && RegCreateKeyExW(key, L"InprocServer32", 0, nullptr, 0, KEY_WRITE, nullptr, &inproc, nullptr) == ERROR_SUCCESS) {
        ok = set_string(inproc, nullptr, module_path()) && set_string(inproc, L"ThreadingModel", L"Apartment");
        RegCloseKey(inproc);
    } else {
        ok = false;
    }
    RegCloseKey(key);
    return ok;
}

void unregister_server() { RegDeleteTreeW(HKEY_CLASSES_ROOT, clsid_key().c_str()); }

bool register_profile() {
    ITfInputProcessorProfileMgr *mgr = nullptr;
    if (FAILED(CoCreateInstance(CLSID_TF_InputProcessorProfiles, nullptr, CLSCTX_INPROC_SERVER,
                                IID_ITfInputProcessorProfileMgr, reinterpret_cast<void **>(&mgr)))) {
        return false;
    }
    const std::wstring icon = module_path();
    const HRESULT hr = mgr->RegisterProfile(kClsidTextService, kLangId, kGuidProfile, kDescription,
                                            static_cast<ULONG>(wcslen(kDescription)), icon.c_str(),
                                            static_cast<ULONG>(icon.size()), 0, nullptr, 0, TRUE, 0);
    mgr->Release();
    return SUCCEEDED(hr);
}

void unregister_profile() {
    ITfInputProcessorProfileMgr *mgr = nullptr;
    if (FAILED(CoCreateInstance(CLSID_TF_InputProcessorProfiles, nullptr, CLSCTX_INPROC_SERVER,
                                IID_ITfInputProcessorProfileMgr, reinterpret_cast<void **>(&mgr)))) {
        return;
    }
    mgr->UnregisterProfile(kClsidTextService, kLangId, kGuidProfile, 0);
    mgr->Release();
}

bool register_categories() {
    ITfCategoryMgr *mgr = nullptr;
    if (FAILED(CoCreateInstance(CLSID_TF_CategoryMgr, nullptr, CLSCTX_INPROC_SERVER, IID_ITfCategoryMgr,
                                reinterpret_cast<void **>(&mgr)))) {
        return false;
    }
    bool ok = true;
    for (const GUID &cat : kCategories) ok = SUCCEEDED(mgr->RegisterCategory(kClsidTextService, cat, kClsidTextService)) && ok;
    mgr->Release();
    return ok;
}

void unregister_categories() {
    ITfCategoryMgr *mgr = nullptr;
    if (FAILED(CoCreateInstance(CLSID_TF_CategoryMgr, nullptr, CLSCTX_INPROC_SERVER, IID_ITfCategoryMgr,
                                reinterpret_cast<void **>(&mgr)))) {
        return;
    }
    for (const GUID &cat : kCategories) mgr->UnregisterCategory(kClsidTextService, cat, kClsidTextService);
    mgr->Release();
}

}  // namespace jpkbd
