// Test-only augmentation of the actual bridge. Never built into production resources.
#define MIHON_SOURCE_BROWSER_TEST
#include "../source_browser.cpp"
#include <algorithm>

static EventRegistrationToken testCertificateToken{};
static EventRegistrationToken testRequestToken{};
static bool testCertificateInstalled = false;
static bool testRequestInstalled = false;
static std::atomic<unsigned> testCertificateErrors{0}, testCertificateAllowed{0};
static std::atomic<unsigned> testRequestDenied{0};

static std::wstring compactPem(std::wstring value) {
    value.erase(std::remove_if(value.begin(), value.end(), [](wchar_t c) {
        return c == L'\r' || c == L'\n' || c == L' ' || c == L'\t';
    }), value.end());
    return value;
}

static std::shared_ptr<Host> onlyTestHost() {
    std::lock_guard<std::mutex> lock(registryMutex);
    return registry.size() == 1 ? registry.begin()->second : nullptr;
}

// Restrict trust to two explicitly named loopback origins and one fresh leaf certificate.
// All other errors, origins, and certificates stay denied. No system/profile root store changes.
extern "C" __declspec(dllexport) int sb_test_tls_policy(const wchar_t* origin1,
    const wchar_t* origin2, const wchar_t* pem) noexcept {
    try {
        auto host = onlyTestHost(); if (!host || !origin1 || !origin2 || !pem) return -1;
        std::wstring first(origin1), second(origin2), pinned = compactPem(pem);
        const auto loopbackOrigin = [](const std::wstring& origin) {
            const std::wstring prefixes[] = {L"https://sb01.localhost:", L"https://api.sb01.localhost:"};
            for (const auto& prefix : prefixes) {
                if (origin.rfind(prefix, 0) != 0) continue;
                const auto port = origin.substr(prefix.size());
                if (!port.empty() && port.size() <= 5 &&
                    std::all_of(port.begin(), port.end(), [](wchar_t c) { return c >= L'0' && c <= L'9'; }) &&
                    std::stoul(port) > 0 && std::stoul(port) <= 65535) return true;
            }
            return false;
        };
        if (!loopbackOrigin(first) || !loopbackOrigin(second) || pinned.empty()) return -2;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, first, second, pinned, reply] {
            try {
                ComPtr<ICoreWebView2_14> web;
                if (host->stopping || FAILED(host->web.As(&web)) || testCertificateInstalled) { reply->set_value(-3); return; }
                testCertificateErrors = 0; testCertificateAllowed = 0; testRequestDenied = 0;
                HRESULT hr = web->add_ServerCertificateErrorDetected(
                    Callback<ICoreWebView2ServerCertificateErrorDetectedEventHandler>(
                    [first, second, pinned](ICoreWebView2*, ICoreWebView2ServerCertificateErrorDetectedEventArgs* args) -> HRESULT {
                        ++testCertificateErrors;
                        LPWSTR uri = nullptr, actualPem = nullptr;
                        try {
                            checked(args->put_Action(COREWEBVIEW2_SERVER_CERTIFICATE_ERROR_ACTION_CANCEL));
                            COREWEBVIEW2_WEB_ERROR_STATUS status;
                            checked(args->get_ErrorStatus(&status)); checked(args->get_RequestUri(&uri));
                            const std::wstring request(uri ? uri : L"");
                            ComPtr<ICoreWebView2Certificate> certificate;
                            checked(args->get_ServerCertificate(&certificate)); checked(certificate->ToPemEncoding(&actualPem));
                            if (status == COREWEBVIEW2_WEB_ERROR_STATUS_CERTIFICATE_IS_INVALID &&
                                (request.rfind(first + L"/", 0) == 0 || request.rfind(second + L"/", 0) == 0) &&
                                actualPem && compactPem(actualPem) == pinned) {
                                checked(args->put_Action(COREWEBVIEW2_SERVER_CERTIFICATE_ERROR_ACTION_ALWAYS_ALLOW));
                                ++testCertificateAllowed;
                            }
                        } catch (...) { args->put_Action(COREWEBVIEW2_SERVER_CERTIFICATE_ERROR_ACTION_CANCEL); }
                        CoTaskMemFree(uri); CoTaskMemFree(actualPem); return S_OK;
                    }).Get(), &testCertificateToken);
                testCertificateInstalled = SUCCEEDED(hr);
                if (FAILED(hr)) { reply->set_value(-4); return; }
                // Certificate decisions can be cached beyond a port. Block every non-fixture
                // network request independently of whether the certificate event fires again.
                checked(host->web->AddWebResourceRequestedFilter(L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL));
                hr = host->web->add_WebResourceRequested(Callback<ICoreWebView2WebResourceRequestedEventHandler>(
                    [weak = std::weak_ptr<Host>(host), first, second](ICoreWebView2*, ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
                        LPWSTR uri = nullptr;
                        try {
                            ComPtr<ICoreWebView2WebResourceRequest> request; checked(args->get_Request(&request));
                            checked(request->get_Uri(&uri)); const std::wstring target(uri ? uri : L"");
                            if (target.rfind(first + L"/", 0) != 0 && target.rfind(second + L"/", 0) != 0) {
                                auto owner = weak.lock(); if (!owner) { CoTaskMemFree(uri); return E_ABORT; }
                                ComPtr<ICoreWebView2WebResourceResponse> response;
                                checked(owner->environment->CreateWebResourceResponse(nullptr, 403, L"Fixture origin denied", L"Content-Type: text/plain", &response));
                                checked(args->put_Response(response.Get()));
                                ++testRequestDenied;
                            }
                        } catch (...) { CoTaskMemFree(uri); return E_FAIL; }
                        CoTaskMemFree(uri); return S_OK;
                    }).Get(), &testRequestToken);
                testRequestInstalled = SUCCEEDED(hr); reply->set_value(SUCCEEDED(hr) ? 0 : -4);
            } catch (...) { reply->set_value(-5); }
        })) return -6;
        if (result.wait_for(30s) != std::future_status::ready) return -7;
        return result.get();
    } catch (...) { return -8; }
}

extern "C" __declspec(dllexport) unsigned sb_test_tls_errors() noexcept { return testCertificateErrors.load(); }
extern "C" __declspec(dllexport) unsigned sb_test_tls_allowed() noexcept { return testCertificateAllowed.load(); }
extern "C" __declspec(dllexport) unsigned sb_test_tls_denied_requests() noexcept { return testRequestDenied.load(); }
extern "C" __declspec(dllexport) int sb_test_tls_remove() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            ComPtr<ICoreWebView2_14> web;
            if (testCertificateInstalled && SUCCEEDED(host->web.As(&web))) web->remove_ServerCertificateErrorDetected(testCertificateToken);
            if (testRequestInstalled && host->web) {
                host->web->remove_WebResourceRequested(testRequestToken);
                host->web->RemoveWebResourceRequestedFilter(L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL);
            }
            testCertificateInstalled = false; reply->set_value(0);
            testRequestInstalled = false;
        })) return -2;
        if (result.wait_for(30s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -4; }
}

#include "presentation_fixture.cpp"
#include "host_shape_fixture.cpp"
#include "focus_fixture.cpp"
#include "attachment_fixture.cpp"
#include "focus_intent_fixture.cpp"
#include "dialog_fixture.cpp"
#include "history_fixture.cpp"
#include "site_storage_fixture.cpp"
