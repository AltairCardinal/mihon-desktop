// Test-only wrappers around the actual runtime COM objects and registered handler.
#include "../source_browser.cpp"

struct NetworkFaultState {
    int kind;
    std::atomic<int> calls[7]{};
    explicit NetworkFaultState(int value) : kind(value) {}
};
static std::mutex faultMutex;
static std::shared_ptr<NetworkFaultState> activeFault;

template<class Interface> class DelegatingCom : public Interface {
    std::atomic<ULONG> references{1};
protected:
    ComPtr<Interface> real;
    std::shared_ptr<NetworkFaultState> fault;
public:
    DelegatingCom(Interface* value, std::shared_ptr<NetworkFaultState> state) : real(value), fault(std::move(state)) {}
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void** value) override {
        if (!value) return E_POINTER;
        if (iid == __uuidof(IUnknown) || iid == __uuidof(Interface)) {
            *value = static_cast<Interface*>(this); AddRef(); return S_OK;
        }
        return real->QueryInterface(iid, value);
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++references; }
    ULONG STDMETHODCALLTYPE Release() override {
        const auto remaining = --references; if (!remaining) delete this; return remaining;
    }
    virtual ~DelegatingCom() = default;
};
class FaultHeaders final : public DelegatingCom<ICoreWebView2HttpRequestHeaders> {
public:
    using DelegatingCom::DelegatingCom;
    HRESULT STDMETHODCALLTYPE GetHeader(LPCWSTR n, LPWSTR* v) override { return real->GetHeader(n, v); }
    HRESULT STDMETHODCALLTYPE GetHeaders(LPCWSTR n, ICoreWebView2HttpHeadersCollectionIterator** v) override { return real->GetHeaders(n, v); }
    HRESULT STDMETHODCALLTYPE Contains(LPCWSTR n, BOOL* v) override { return real->Contains(n, v); }
    HRESULT STDMETHODCALLTYPE SetHeader(LPCWSTR, LPCWSTR) override { ++fault->calls[1]; return E_FAIL; }
    HRESULT STDMETHODCALLTYPE RemoveHeader(LPCWSTR n) override { return real->RemoveHeader(n); }
    HRESULT STDMETHODCALLTYPE GetIterator(ICoreWebView2HttpHeadersCollectionIterator** v) override { return real->GetIterator(v); }
};
class FaultRequest final : public DelegatingCom<ICoreWebView2WebResourceRequest> {
public:
    using DelegatingCom::DelegatingCom;
    HRESULT STDMETHODCALLTYPE get_Uri(LPWSTR* v) override { return real->get_Uri(v); }
    HRESULT STDMETHODCALLTYPE put_Uri(LPCWSTR v) override { ++fault->calls[6]; return real->put_Uri(v); }
    HRESULT STDMETHODCALLTYPE get_Method(LPWSTR* v) override { return real->get_Method(v); }
    HRESULT STDMETHODCALLTYPE put_Method(LPCWSTR v) override { return real->put_Method(v); }
    HRESULT STDMETHODCALLTYPE get_Content(IStream** v) override { return real->get_Content(v); }
    HRESULT STDMETHODCALLTYPE put_Content(IStream* v) override { return real->put_Content(v); }
    HRESULT STDMETHODCALLTYPE get_Headers(ICoreWebView2HttpRequestHeaders** v) override {
        ComPtr<ICoreWebView2HttpRequestHeaders> headers; const auto hr = real->get_Headers(&headers);
        if (FAILED(hr)) return hr; *v = new FaultHeaders(headers.Get(), fault); return S_OK;
    }
};
class FaultArgs final : public DelegatingCom<ICoreWebView2WebResourceRequestedEventArgs> {
public:
    using DelegatingCom::DelegatingCom;
    HRESULT STDMETHODCALLTYPE get_Request(ICoreWebView2WebResourceRequest** v) override {
        ComPtr<ICoreWebView2WebResourceRequest> request; const auto hr = real->get_Request(&request);
        if (FAILED(hr)) return hr; *v = new FaultRequest(request.Get(), fault); return S_OK;
    }
    HRESULT STDMETHODCALLTYPE get_Response(ICoreWebView2WebResourceResponse** v) override { return real->get_Response(v); }
    HRESULT STDMETHODCALLTYPE put_Response(ICoreWebView2WebResourceResponse* v) override {
        if (fault->kind == 2) { ++fault->calls[3]; return E_FAIL; }
        return real->put_Response(v);
    }
    HRESULT STDMETHODCALLTYPE GetDeferral(ICoreWebView2Deferral** v) override {
        ++fault->calls[4]; return real->GetDeferral(v);
    }
    HRESULT STDMETHODCALLTYPE get_ResourceContext(COREWEBVIEW2_WEB_RESOURCE_CONTEXT* v) override { return real->get_ResourceContext(v); }
};
class FaultEnvironment final : public DelegatingCom<ICoreWebView2Environment> {
public:
    using DelegatingCom::DelegatingCom;
    HRESULT STDMETHODCALLTYPE CreateCoreWebView2Controller(HWND w, ICoreWebView2CreateCoreWebView2ControllerCompletedHandler* h) override {
        return real->CreateCoreWebView2Controller(w, h);
    }
    HRESULT STDMETHODCALLTYPE CreateWebResourceResponse(IStream* s, int c, LPCWSTR r, LPCWSTR h, ICoreWebView2WebResourceResponse** v) override {
        if (fault->kind == 1) { ++fault->calls[2]; return E_FAIL; }
        return real->CreateWebResourceResponse(s, c, r, h, v);
    }
    HRESULT STDMETHODCALLTYPE get_BrowserVersionString(LPWSTR* v) override { return real->get_BrowserVersionString(v); }
    HRESULT STDMETHODCALLTYPE add_NewBrowserVersionAvailable(ICoreWebView2NewBrowserVersionAvailableEventHandler* h, EventRegistrationToken* t) override {
        return real->add_NewBrowserVersionAvailable(h, t);
    }
    HRESULT STDMETHODCALLTYPE remove_NewBrowserVersionAvailable(EventRegistrationToken t) override { return real->remove_NewBrowserVersionAvailable(t); }
};

extern "C" __declspec(dllexport) int sb_test_network_fault(int kind) noexcept {
    try {
        if (kind != 1 && kind != 2) return -1;
        std::shared_ptr<Host> host;
        { std::lock_guard<std::mutex> lock(registryMutex); if (registry.size() == 1) host = registry.begin()->second; }
        if (!host) return -2;
        auto state = std::make_shared<NetworkFaultState>(kind);
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, state, reply] {
            try {
                if (host->stopping || !host->web || !host->networkHandler || !host->environment) { reply->set_value(-3); return; }
                auto original = host->networkHandler;
                auto wrapped = Callback<ICoreWebView2WebResourceRequestedEventHandler>(
                    [original, state](ICoreWebView2* sender, ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
                        ++state->calls[5];
                        ComPtr<ICoreWebView2WebResourceRequestedEventArgs> wrappedArgs;
                        wrappedArgs.Attach(new FaultArgs(args, state));
                        return original->Invoke(sender, wrappedArgs.Get());
                    });
                checked(host->web->remove_WebResourceRequested(host->networkToken));
                host->networkHandler = wrapped;
                checked(host->web->add_WebResourceRequested(wrapped.Get(), &host->networkToken));
                ComPtr<ICoreWebView2Environment> environment;
                environment.Attach(new FaultEnvironment(host->environment.Get(), state));
                host->environment = environment;
                { std::lock_guard<std::mutex> lock(faultMutex); activeFault = state; }
                reply->set_value(0);
            } catch (...) { reply->set_value(-4); }
        })) return -5;
        if (result.wait_for(5s) != std::future_status::ready) return -6;
        return result.get();
    } catch (...) { return -7; }
}
extern "C" __declspec(dllexport) int sb_test_network_fault_calls(int kind) noexcept {
    std::lock_guard<std::mutex> lock(faultMutex);
    return activeFault && kind >= 1 && kind <= 6 ? activeFault->calls[kind].load() : -1;
}
