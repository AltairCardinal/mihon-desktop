// Test-only fixed commands for synthetic storage on loopback origins.
static std::wstring siteStorageOrigin(unsigned port) {
    return L"http://127.0.0.1:" + std::to_wstring(port);
}

// This export is compiled only into the synthetic native-test DLL, never the production DLL.
extern "C" __declspec(dllexport) int sb_test_site_storage_clear_origin(unsigned port) noexcept {
    try {
        const auto host = onlyTestHost();
        if (!host || port == 0 || port > 65535) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, port, reply] {
            if (!host->storageDenyProxy || host->storageClearConfigured || host->navigations != 0) {
                reply->set_value(-1); return;
            }
            host->storageClearOrigin = siteStorageOrigin(port); reply->set_value(0);
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -4; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_clear_failure(int before) noexcept {
    try {
        const auto host = onlyTestHost();
        if (!host || before < -1 || before > 3) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, before, reply] {
            if (!host->storageDenyProxy) { reply->set_value(-1); return; }
            host->storageClearFailBefore = before; reply->set_value(0);
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -4; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_capture(unsigned port, int operation,
    const wchar_t* frame, unsigned long long generation, char* output, unsigned capacity) noexcept {
    try {
        unsigned long long id = 0;
        {
            std::lock_guard<std::mutex> lock(registryMutex);
            if (registry.size() != 1) return -1;
            id = registry.begin()->first;
        }
        if (port == 0 || port > 65535) return -1;
        const auto input = operation == 9 ? std::wstring() :
            siteStorageOrigin(port) + L"\n" + (frame ? std::wstring(frame) : L"") + L"\n" + std::to_wstring(generation);
        return sb_call(id, operation, input.c_str(), output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_unique(const wchar_t* frame,
    char* output, unsigned capacity) noexcept {
    try {
        const auto host = onlyTestHost();
        if (!host || !frame || !output) return -1;
        const auto id = boundedWide(frame, 32);
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, id, reply] {
            for (const auto& entry : host->storageContexts) {
                if (entry.second.frameId == id && entry.second.generation == host->storageGeneration) {
                    reply->set_value(utf8(entry.second.uniqueId.c_str())); return;
                }
            }
            reply->set_value("");
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        const auto value = result.get();
        if (value.empty() || value.size() + 1 > capacity) return -4;
        memcpy(output, value.c_str(), value.size() + 1); return static_cast<int>(value.size());
    } catch (...) { return -6; }
}

static int siteStorageCall(const wchar_t* method, const std::wstring& parameters,
    wchar_t* output, unsigned capacity) {
    auto host = onlyTestHost();
    if (!host || !output || capacity == 0) return -1;
    auto reply = std::make_shared<std::promise<std::wstring>>();
    auto result = reply->get_future();
    if (!post(host, [host, method, parameters, reply] {
        if (!host->web || host->stopping) { reply->set_value(L""); return; }
        ++host->pending;
        const auto hr = host->web->CallDevToolsProtocolMethod(
            method, parameters.c_str(),
            Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                [host, reply](HRESULT status, LPCWSTR value) -> HRESULT {
                    reply->set_value(SUCCEEDED(status) && value ? value : L"");
                    host->finishPending();
                    return S_OK;
                }).Get());
        if (FAILED(hr)) { host->finishPending(); reply->set_value(L""); }
    })) return -2;
    if (result.wait_for(5s) != std::future_status::ready) return -3;
    const auto value = result.get();
    if (value.empty()) return -4;
    if (value.size() >= capacity) return -5;
    std::copy_n(value.c_str(), value.size() + 1, output);
    return 0;
}

static int siteStorageDocument(unsigned port, bool inert) noexcept {
    try {
        auto host = onlyTestHost();
        if (!host || port == 0 || port > 65535) return -1;
        const auto url = siteStorageOrigin(port) + L"/__mihon_storage_document";
        auto reply = std::make_shared<std::promise<HRESULT>>();
        auto result = reply->get_future();
        if (!post(host, [host, url, inert, reply] {
            try {
                if (!host->web || host->stopping) { reply->set_value(E_ABORT); return; }
                if (inert) {
                    ComPtr<ICoreWebView2Settings> settings;
                    ComPtr<ICoreWebView2_22> filtered;
                    checked(host->web->get_Settings(&settings));
                    checked(settings->put_IsScriptEnabled(FALSE));
                    checked(host->web.As(&filtered));
                    checked(filtered->AddWebResourceRequestedFilterWithRequestSourceKinds(
                        L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL, COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL));
                } else {
                    checked(host->web->AddWebResourceRequestedFilter(L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL));
                }
                EventRegistrationToken token{};
                checked(host->web->add_WebResourceRequested(
                    Callback<ICoreWebView2WebResourceRequestedEventHandler>(
                        [environment = host->environment, url](ICoreWebView2*,
                            ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
                            ComPtr<ICoreWebView2WebResourceRequest> request;
                            LPWSTR uri = nullptr;
                            HRESULT hr = args->get_Request(&request);
                            if (SUCCEEDED(hr)) hr = request->get_Uri(&uri);
                            const bool document = SUCCEEDED(hr) && uri && url == uri;
                            CoTaskMemFree(uri);
                            ComPtr<ICoreWebView2WebResourceResponse> response;
                            hr = environment->CreateWebResourceResponse(nullptr, document ? 200 : 403,
                                document ? L"OK" : L"Forbidden",
                                L"Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
                                L"Content-Security-Policy: default-src 'none'; sandbox allow-same-origin", &response);
                            return FAILED(hr) ? hr : args->put_Response(response.Get());
                        }).Get(), &token));
                ++host->pending;
                const auto hr = host->web->CallDevToolsProtocolMethod(
                    L"Network.setBypassServiceWorker", LR"({"bypass":true})",
                    Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                        [host, url, reply](HRESULT status, LPCWSTR) -> HRESULT {
                            if (SUCCEEDED(status)) {
                                status = host->stopping ? E_ABORT : host->web->Navigate(url.c_str());
                            }
                            reply->set_value(status);
                            host->finishPending();
                            return S_OK;
                        }).Get());
                if (FAILED(hr)) { host->finishPending(); reply->set_value(hr); }
            } catch (...) { reply->set_value(E_FAIL); }
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return SUCCEEDED(result.get()) ? 0 : -4;
    } catch (...) { return -5; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_document(unsigned port) noexcept {
    return siteStorageDocument(port, false);
}

extern "C" __declspec(dllexport) int sb_test_site_storage_inert_document(unsigned port) noexcept {
    return siteStorageDocument(port, true);
}

extern "C" __declspec(dllexport) int sb_test_site_storage(
    unsigned port, int operation, wchar_t* output, unsigned capacity) noexcept {
    try {
        if (port == 0 || port > 65535) return -1;
        const auto storage = L"{\"storageId\":{\"securityOrigin\":\"" + siteStorageOrigin(port) +
            L"\",\"isLocalStorage\":true}";
        const wchar_t* method;
        std::wstring parameters;
        switch (operation) {
            case 0:
                method = L"DOMStorage.getDOMStorageItems";
                parameters = storage + L"}";
                break;
            case 1:
                method = L"DOMStorage.setDOMStorageItem";
                parameters = storage + LR"(,"key":"accessToken","value":"synthetic-applied"})";
                break;
            case 2:
                method = L"DOMStorage.removeDOMStorageItem";
                parameters = storage + LR"(,"key":"accessToken"})";
                break;
            case 3:
                method = L"Runtime.evaluate";
                parameters = LR"json({"expression":"localStorage.getItem('accessToken')","returnByValue":true})json";
                break;
            case 4:
                method = L"Page.getFrameTree";
                parameters = L"{}";
                break;
            case 5:
                method = L"Runtime.evaluate";
                parameters = LR"json({"expression":"localStorage.setItem('accessToken','x'.repeat(8193))","returnByValue":true})json";
                break;
            case 6:
                method = L"Runtime.evaluate";
                parameters = LR"json({"expression":"history.pushState({},'', '#storage-history')","returnByValue":true})json";
                break;
            case 7:
            case 8:
            case 9: {
                constexpr const wchar_t* extra[] = {L"refreshToken", L"userId", L"isTaskSign"};
                method = L"DOMStorage.removeDOMStorageItem";
                parameters = storage + L",\"key\":\"" + extra[operation - 7] + L"\"}";
                break;
            }
            default:
                return -1;
        }
        return siteStorageCall(method, parameters, output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_world(
    const wchar_t* frame, wchar_t* output, unsigned capacity) noexcept {
    try {
        if (!frame || wcsnlen(frame, 65) != 32) return -1;
        const std::wstring id(frame);
        if (id.find_first_not_of(L"0123456789abcdefABCDEF") != std::wstring::npos) return -1;
        return siteStorageCall(L"Page.createIsolatedWorld", L"{\"frameId\":\"" + id +
            L"\",\"worldName\":\"mihon-test-storage\"}", output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_site_storage_key(
    unsigned port, unsigned context, wchar_t* output, unsigned capacity) noexcept {
    try {
        if (port == 0 || port > 65535 || context == 0) return -1;
        return siteStorageCall(L"Runtime.evaluate", L"{\"contextId\":" + std::to_wstring(context) +
            L",\"expression\":\"location.origin === '" + siteStorageOrigin(port) +
            L"' ? localStorage.getItem('accessToken') : null\",\"returnByValue\":true}", output, capacity);
    } catch (...) { return -6; }
}
