// DLL の入口と、COM のクラスファクトリ。
#include <windows.h>

#include <new>

#include "globals.h"
#include "register.h"
#include "text_service.h"

namespace jpkbd {

HINSTANCE g_instance = nullptr;
std::atomic<long> g_object_count{0};

namespace {

class ClassFactory : public IClassFactory {
public:
    STDMETHODIMP QueryInterface(REFIID riid, void **ppv) override {
        if (!ppv) return E_INVALIDARG;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IClassFactory)) {
            *ppv = static_cast<IClassFactory *>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }
    // 静的なオブジェクトなので、数えるのは DLL のロックだけ
    STDMETHODIMP_(ULONG) AddRef() override { dll_add_ref(); return 2; }
    STDMETHODIMP_(ULONG) Release() override { dll_release(); return 1; }

    STDMETHODIMP CreateInstance(IUnknown *outer, REFIID riid, void **ppv) override {
        if (!ppv) return E_INVALIDARG;
        *ppv = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        auto *service = new (std::nothrow) TextService();
        if (!service) return E_OUTOFMEMORY;
        const HRESULT hr = service->QueryInterface(riid, ppv);
        service->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL lock) override {
        if (lock) dll_add_ref(); else dll_release();
        return S_OK;
    }
};

ClassFactory g_factory;

}  // namespace

}  // namespace jpkbd

using namespace jpkbd;

STDAPI DllUnregisterServer();

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        g_instance = instance;
        DisableThreadLibraryCalls(instance);
    }
    return TRUE;
}

STDAPI DllGetClassObject(REFCLSID clsid, REFIID riid, void **ppv) {
    if (!ppv) return E_INVALIDARG;
    *ppv = nullptr;
    if (!IsEqualCLSID(clsid, kClsidTextService)) return CLASS_E_CLASSNOTAVAILABLE;
    return g_factory.QueryInterface(riid, ppv);
}

STDAPI DllCanUnloadNow() { return g_object_count.load() == 0 ? S_OK : S_FALSE; }

STDAPI DllRegisterServer() {
    if (!register_server() || !register_profile() || !register_categories()) {
        DllUnregisterServer();
        return E_FAIL;
    }
    return S_OK;
}

STDAPI DllUnregisterServer() {
    unregister_categories();
    unregister_profile();
    unregister_server();
    return S_OK;
}
