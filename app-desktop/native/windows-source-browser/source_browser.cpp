#define NOMINMAX
#include <winsock2.h>
#include <windows.h>
#pragma comment(lib, "ws2_32.lib")
#include <wrl.h>
#include <WebView2.h>
#include <WebView2EnvironmentOptions.h>
#include <atomic>
#include <chrono>
#include <functional>
#include <deque>
#include <future>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <stdexcept>
#include <cmath>
#include <vector>
#include <algorithm>

using Microsoft::WRL::Callback;
using Microsoft::WRL::ComPtr;
using namespace std::chrono_literals;
using Reply = std::shared_ptr<std::promise<std::string>>;
struct StorageContext {
    std::wstring uniqueId, frameId;
    unsigned long long generation;
};
struct BrowserNetworkContext {
    std::wstring userAgent, arguments;
    std::vector<std::wstring> origins;
    std::vector<std::pair<std::wstring, std::wstring>> headers;
};
// A private, non-forwarding proxy. It exists before Chromium starts and outlives its browser process.
class StorageDenyProxy {
    SOCKET listener = INVALID_SOCKET;
    bool initialized = false;
    std::atomic<bool> running{false};
    std::thread worker;
    unsigned boundPort = 0;
public:
    StorageDenyProxy() {
        WSADATA data{};
        if (WSAStartup(MAKEWORD(2, 2), &data)) throw std::runtime_error("Storage proxy initialization");
        initialized = true;
        try {
            listener = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
            if (listener == INVALID_SOCKET) throw std::runtime_error("Storage proxy socket");
            const BOOL exclusive = TRUE;
            if (setsockopt(listener, SOL_SOCKET, SO_EXCLUSIVEADDRUSE,
                reinterpret_cast<const char*>(&exclusive), sizeof(exclusive)) == SOCKET_ERROR)
                throw std::runtime_error("Storage proxy ownership");
            sockaddr_in address{}; address.sin_family = AF_INET; address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            if (bind(listener, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == SOCKET_ERROR ||
                listen(listener, SOMAXCONN) == SOCKET_ERROR) throw std::runtime_error("Storage proxy bind");
            int size = sizeof(address);
            if (getsockname(listener, reinterpret_cast<sockaddr*>(&address), &size) == SOCKET_ERROR)
                throw std::runtime_error("Storage proxy address");
            boundPort = ntohs(address.sin_port);
            u_long nonblocking = 1;
            if (ioctlsocket(listener, FIONBIO, &nonblocking) == SOCKET_ERROR) throw std::runtime_error("Storage proxy mode");
            running = true;
            worker = std::thread([this] {
                while (running) {
                    WSAPOLLFD poll{listener, POLLRDNORM, 0};
                    if (WSAPoll(&poll, 1, 100) <= 0) continue;
                    const SOCKET client = accept(listener, nullptr, nullptr);
                    if (client == INVALID_SOCKET) continue;
                    u_long nonblocking = 1; ioctlsocket(client, FIONBIO, &nonblocking);
                    // Never interpret a target, create an upstream socket, or expose any profile values.
                    constexpr char denied[] = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    send(client, denied, sizeof(denied) - 1, 0);
                    closesocket(client);
                }
            });
        } catch (...) {
            if (listener != INVALID_SOCKET) closesocket(listener);
            listener = INVALID_SOCKET; WSACleanup(); initialized = false; throw;
        }
    }
    ~StorageDenyProxy() {
        running = false;
        if (worker.joinable()) worker.join();
        if (listener != INVALID_SOCKET) closesocket(listener);
        if (initialized) WSACleanup();
    }
    unsigned port() const { return boundPort; }
};
struct Host {
    std::atomic<DWORD> threadId{0};
    HWND window = nullptr;
    HMODULE module = nullptr;
    HANDLE profileLock = INVALID_HANDLE_VALUE;
    HANDLE browserProcess = nullptr;
    bool shutdownVerified = true;
    FILETIME startedAt{};
    ComPtr<ICoreWebView2Environment> environment;
    ComPtr<ICoreWebView2Controller> controller;
    ComPtr<ICoreWebView2> web;
    ComPtr<ICoreWebView2CookieManager> cookies;
    std::shared_ptr<const BrowserNetworkContext> network;
    std::shared_ptr<StorageDenyProxy> storageDenyProxy;
    std::wstring storageClearOrigin = L"https://www.creative-comic.tw";
    bool storageClearConfigured = false;
#ifdef MIHON_SOURCE_BROWSER_TEST
    int storageClearFailBefore = -1;
#endif
    ComPtr<ICoreWebView2EnvironmentOptions> environmentOptions;
    ComPtr<ICoreWebView2WebResourceRequestedEventHandler> networkHandler;
    ComPtr<ICoreWebView2MoveFocusRequestedEventHandler> focusExitHandler;
    ComPtr<ICoreWebView2AcceleratorKeyPressedEventHandler> acceleratorHandler;
    ComPtr<ICoreWebView2DevToolsProtocolEventReceiver> dialogOpeningReceiver, dialogClosedReceiver;
    HRESULT error = E_PENDING;
    unsigned pending = 1;
    unsigned navigations = 0;
    bool navigationFailed = false;
    int navigationHttpStatus = 0;
    bool loadingDocumentContent = false;
    bool documentReady = false;
    std::wstring navigationUri;
    unsigned long long storageGeneration = 0;
    UINT64 storageNavigationId = 0;
    bool storageCommitted = false;
    std::wstring storageSource;
    bool storageRuntimeReady = false;
    bool storageRuntimeStarted = false;
    bool storageLifecycleReady = false;
    std::map<std::wstring, StorageContext> storageContexts;
    ComPtr<ICoreWebView2DevToolsProtocolEventReceiver> storageCreatedReceiver, storageDestroyedReceiver, storageClearedReceiver;
    bool stopping = false;
    bool returnRequested = false;
    bool dialogActive = false;
    bool dialogObservationReady = false;
    bool escapePressBlocked = false;
    bool networkPolicyFailed = false;
    std::vector<ComPtr<ICoreWebView2Deferral>> blockedNetworkRequests;
    unsigned long long focusExitSerial = 0;
    unsigned long long backRequestedSerial = 0;
    unsigned long long historyChangedSerial = 0;
    int focusExitDirection = 0;
    std::mutex queueMutex;
    std::deque<std::function<void()>> queue;
    bool accepting = true;
    std::mutex focusIntentMutex;
    bool focusIntentsOpen = true;
    HWND focusIntentParent = nullptr;
    HWND focusAttachedParent = nullptr;
    unsigned long long focusIntentGeneration = 0;
    unsigned long long focusIntentToken = 0;
    EventRegistrationToken navigationToken{}, historyToken{}, acceleratorToken{}, focusExitToken{};
    EventRegistrationToken contentLoadingToken{}, domReadyToken{}, documentResponseToken{};
    EventRegistrationToken storageStartingToken{}, storageSourceToken{}, storageProcessToken{};
    EventRegistrationToken storageCreatedToken{}, storageDestroyedToken{}, storageClearedToken{};
    EventRegistrationToken dialogOpeningToken{}, dialogClosedToken{};
    EventRegistrationToken networkToken{};
    std::promise<void> exited;
    std::shared_future<void> exit = exited.get_future().share();
    void resetNavigationProgress() {
        navigationFailed = false;
        navigationHttpStatus = 0;
        loadingDocumentContent = false;
        documentReady = false;
        navigationUri.clear();
    }
    void finishPending() { --pending; if (stopping && pending == 0) PostQuitMessage(0); }
};
static std::mutex registryMutex;
static std::map<unsigned long long, std::shared_ptr<Host>> registry;
static std::atomic<unsigned long long> nextId{1};
static constexpr UINT dispatchMessage = WM_APP + 71;
static int bridgeModuleAnchor;

// This lock protects only small native-owned values. Never hold it over COM,
// posting/waiting, or a callback into the JVM/EDT.
static void invalidateFocusIntent(const std::shared_ptr<Host>& host, bool close = false, bool unbind = false) {
    std::lock_guard<std::mutex> lock(host->focusIntentMutex);
    host->focusIntentToken = 0; host->focusIntentParent = nullptr;
    if (close) host->focusIntentsOpen = false;
    if (close || unbind) host->focusAttachedParent = nullptr;
}
static bool matchesFocusIntent(const std::shared_ptr<Host>& host, HWND parent, unsigned long long token) {
    std::lock_guard<std::mutex> lock(host->focusIntentMutex);
    return token && host->focusIntentsOpen && host->focusIntentToken == token &&
        host->focusIntentParent == parent && host->focusAttachedParent == parent;
}

// Window classes and detached STA epilogues outlive an individual JNA wrapper.
// Pin only this small bridge, once per actual module, before publishing native callbacks.
static HMODULE pinBridgeModule() {
    static HMODULE module = [] {
        HMODULE actual = nullptr;
        if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
            reinterpret_cast<LPCWSTR>(&bridgeModuleAnchor), &actual)) return static_cast<HMODULE>(nullptr);
        return actual;
    }();
    return module;
}

static std::string utf8(const wchar_t* value) {
    if (!value) return {};
    int size = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, value, -1, nullptr, 0, nullptr, nullptr);
    if (!size) throw std::runtime_error("Invalid UTF-16");
    std::string result(size, '\0');
    WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, value, -1, result.data(), size, nullptr, nullptr);
    result.pop_back(); return result;
}
static std::string quote(const std::string& value) {
    std::string out = "\"";
    const char* digits = "0123456789abcdef";
    for (unsigned char c : value) {
        if (c == '\\' || c == '"') { out += '\\'; out += c; }
        else if (c < 32) { out += "\\u00"; out += digits[c >> 4]; out += digits[c & 15]; }
        else out += c;
    }
    return out + "\"";
}
static void checked(HRESULT result) { if (FAILED(result)) throw std::runtime_error("Native operation failed"); }
static std::wstring lowerAscii(std::wstring value) {
    for (auto& c : value) if (c >= L'A' && c <= L'Z') c += L'a' - L'A';
    return value;
}
static std::wstring requestOrigin(const std::wstring& uri) {
    const auto separator = uri.find(L"://");
    if (separator == std::wstring::npos) return {};
    const auto scheme = lowerAscii(uri.substr(0, separator));
    if (scheme != L"http" && scheme != L"https") return {};
    const auto begin = separator + 3, end = uri.find_first_of(L"/?#", begin);
    auto authority = lowerAscii(uri.substr(begin, end == std::wstring::npos ? end : end - begin));
    const auto user = authority.rfind(L'@');
    if (user != std::wstring::npos) authority.erase(0, user + 1);
    if (authority.empty() || std::any_of(authority.begin(), authority.end(), [](wchar_t c) {
        return c <= 32 || c >= 127 || c == L'\\' || c == L'"';
    })) return {};
    const std::wstring port = scheme == L"https" ? L":443" : L":80";
    if (authority.size() > port.size() && authority.compare(authority.size() - port.size(), port.size(), port) == 0)
        authority.erase(authority.size() - port.size());
    return scheme + L"://" + authority;
}
static std::wstring boundedWide(const wchar_t* value, size_t maximum) {
    if (!value || wcsnlen_s(value, maximum + 1) > maximum) throw std::runtime_error("Network context limit");
    return std::wstring(value);
}
// Bounded CDP metadata reader. Object fields are scoped and duplicates are rejected.
class StorageJson {
    const std::wstring& text;
    size_t position = 0;
    void space() { while (position < text.size() && std::wstring(L" \t\r\n").find(text[position]) != std::wstring::npos) ++position; }
    bool consume(wchar_t c) { space(); if (position == text.size() || text[position] != c) return false; ++position; return true; }
    void expect(wchar_t c) { if (!consume(c)) throw std::runtime_error("Storage JSON structure"); }
    std::wstring string() {
        space(); expect(L'"'); std::wstring value;
        while (position < text.size()) {
            wchar_t c = text[position++];
            if (c == L'"') return value;
            if (c < 32) throw std::runtime_error("Storage JSON string");
            if (c == L'\\') {
                if (position == text.size()) throw std::runtime_error("Storage JSON escape");
                c = text[position++];
                if (c == L'u') {
                    unsigned code = 0;
                    for (int i = 0; i < 4; ++i) {
                        if (position == text.size()) throw std::runtime_error("Storage JSON unicode");
                        const auto digit = text[position++];
                        const auto hex = digit >= L'0' && digit <= L'9' ? digit - L'0' :
                            digit >= L'a' && digit <= L'f' ? digit - L'a' + 10 :
                            digit >= L'A' && digit <= L'F' ? digit - L'A' + 10 : -1;
                        if (hex < 0) throw std::runtime_error("Storage JSON unicode");
                        code = code * 16 + hex;
                    }
                    c = static_cast<wchar_t>(code);
                } else {
                    const auto index = std::wstring(L"\"\\/bfnrt").find(c);
                    if (index == std::wstring::npos) throw std::runtime_error("Storage JSON escape");
                    c = std::wstring(L"\"\\/\b\f\n\r\t")[index];
                }
            }
            value += c;
        }
        throw std::runtime_error("Storage JSON unterminated string");
    }
    void value(unsigned depth) {
        space(); if (depth > 12 || position == text.size()) throw std::runtime_error("Storage JSON depth");
        const auto c = text[position];
        if (c == L'{') { fields(depth + 1); return; }
        if (c == L'[') {
            ++position; if (consume(L']')) return;
            do { value(depth + 1); } while (consume(L',')); expect(L']'); return;
        }
        if (c == L'"') { string(); return; }
        const auto begin = position;
        while (position < text.size() && std::wstring(L",]} \t\r\n").find(text[position]) == std::wstring::npos) ++position;
        const auto token = text.substr(begin, position - begin);
        if (token.empty()) throw std::runtime_error("Storage JSON value");
        if (token == L"true" || token == L"false" || token == L"null") return;
        size_t number = token[0] == L'-' ? 1 : 0;
        auto digits = [&] { const auto start = number; while (number < token.size() && token[number] >= L'0' && token[number] <= L'9') ++number; return number > start; };
        if (number == token.size()) throw std::runtime_error("Storage JSON value");
        if (token[number] == L'0') ++number;
        else if (token[number] < L'1' || token[number] > L'9' || !digits()) throw std::runtime_error("Storage JSON number");
        if (number < token.size() && token[number] == L'.') { ++number; if (!digits()) throw std::runtime_error("Storage JSON number"); }
        if (number < token.size() && (token[number] == L'e' || token[number] == L'E')) {
            ++number; if (number < token.size() && (token[number] == L'+' || token[number] == L'-')) ++number;
            if (!digits()) throw std::runtime_error("Storage JSON exponent");
        }
        if (number != token.size()) throw std::runtime_error("Storage JSON value");
    }
    std::map<std::wstring, std::wstring> fields(unsigned depth) {
        expect(L'{'); std::map<std::wstring, std::wstring> result;
        if (consume(L'}')) return result;
        do {
            const auto key = string(); expect(L':'); space(); const auto begin = position;
            value(depth); if (!result.emplace(key, text.substr(begin, position - begin)).second)
                throw std::runtime_error("Storage JSON duplicate field");
        } while (consume(L','));
        expect(L'}'); return result;
    }
    void end() { space(); if (position != text.size()) throw std::runtime_error("Storage JSON trailing content"); }
public:
    explicit StorageJson(const std::wstring& value) : text(value) { if (text.empty() || text.size() > 65536) throw std::runtime_error("Storage JSON limit"); }
    std::map<std::wstring, std::wstring> object() { auto result = fields(0); end(); return result; }
    std::wstring stringValue() { auto result = string(); end(); return result; }
    std::vector<std::wstring> array() {
        std::vector<std::wstring> result; expect(L'[');
        if (!consume(L']')) {
            do {
                space(); const auto begin = position; value(0);
                result.push_back(text.substr(begin, position - begin));
                if (result.size() > 4096) throw std::runtime_error("Storage array limit");
            } while (consume(L','));
            expect(L']');
        }
        end(); return result;
    }
};
static std::wstring storageInteger(const std::wstring& value) {
    if (value.empty() || value.size() > 10 || value.front() == L'0' ||
        value.find_first_not_of(L"0123456789") != std::wstring::npos || std::stoull(value) > 2147483647ULL)
        throw std::runtime_error("Storage context identity");
    return value;
}
static std::wstring storageSource(const std::shared_ptr<Host>& host) {
    LPWSTR source = nullptr;
    const auto result = host->web->get_Source(&source);
    try {
        std::wstring value = SUCCEEDED(result) && source && wcsnlen_s(source, 8193) <= 8192 ? source : L"";
        CoTaskMemFree(source); return value;
    } catch (...) { CoTaskMemFree(source); throw; }
}
static bool storageCurrent(const std::shared_ptr<Host>& host, unsigned long long generation,
    UINT32 pid, const std::wstring& source) {
    UINT32 actualPid = 0;
    return host->web && !host->stopping && host->storageRuntimeReady && !host->networkPolicyFailed && host->storageCommitted &&
        host->storageGeneration == generation && host->storageSource == source &&
        SUCCEEDED(host->web->get_BrowserProcessId(&actualPid)) && actualPid == pid &&
        host->browserProcess && WaitForSingleObject(host->browserProcess, 0) == WAIT_TIMEOUT &&
        storageSource(host) == source;
}
static bool storageOriginAllowed(const std::wstring& origin) {
    if (origin == L"https://www.creative-comic.tw") return true;
#ifdef MIHON_SOURCE_BROWSER_TEST
    const std::wstring prefix = L"http://127.0.0.1:";
    if (origin.rfind(prefix, 0) == 0) {
        const auto port = origin.substr(prefix.size());
        return !port.empty() && port.size() <= 5 && port[0] != L'0' &&
            std::all_of(port.begin(), port.end(), [](wchar_t c) { return c >= L'0' && c <= L'9'; }) &&
            std::stoul(port) <= 65535;
    }
#endif
    return false;
}
static std::wstring storageContextId(const wchar_t* response) {
    if (!response || wcsnlen_s(response, 129) > 128) throw std::runtime_error("Storage context response");
    const auto fields = StorageJson(std::wstring(response)).object();
    if (fields.size() != 1) throw std::runtime_error("Storage context schema");
    return storageInteger(fields.at(L"executionContextId"));
}
static void configureStorageRuntime(const std::shared_ptr<Host>& host) {
    host->storageRuntimeStarted = true;
    try {
        checked(host->web->GetDevToolsProtocolEventReceiver(L"Runtime.executionContextCreated", &host->storageCreatedReceiver));
        checked(host->web->GetDevToolsProtocolEventReceiver(L"Runtime.executionContextDestroyed", &host->storageDestroyedReceiver));
        checked(host->web->GetDevToolsProtocolEventReceiver(L"Runtime.executionContextsCleared", &host->storageClearedReceiver));
        checked(host->storageCreatedReceiver->add_DevToolsProtocolEventReceived(
            Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs* args) -> HRESULT {
                    auto host = weak.lock(); if (!host || host->stopping) return S_OK;
                    LPWSTR json = nullptr;
                    try {
                        checked(args->get_ParameterObjectAsJson(&json));
                        if (!json || wcsnlen_s(json, 65537) > 65536) throw std::runtime_error("Storage event limit");
                        const auto event = StorageJson(std::wstring(json)).object();
                        const auto context = StorageJson(event.at(L"context")).object();
                        const auto name = StorageJson(context.at(L"name")).stringValue();
                        if (name == L"mihon-declared-storage-v1") {
                            const auto id = storageInteger(context.at(L"id"));
                            const auto unique = StorageJson(context.at(L"uniqueId")).stringValue();
                            const auto auxiliary = StorageJson(context.at(L"auxData")).object();
                            const auto frame = StorageJson(auxiliary.at(L"frameId")).stringValue();
                            if (unique.empty() || unique.size() > 128 ||
                                unique.find_first_not_of(L"0123456789.-") != std::wstring::npos ||
                                frame.size() != 32 || frame.find_first_not_of(L"0123456789abcdefABCDEF") != std::wstring::npos ||
                                host->storageContexts.size() >= 64) throw std::runtime_error("Storage world identity");
                            host->storageContexts[id] = StorageContext{unique, frame, host->storageGeneration};
                        }
                    } catch (...) { host->storageRuntimeReady = false; host->storageContexts.clear(); ++host->storageGeneration; }
                    CoTaskMemFree(json); return S_OK;
                }).Get(), &host->storageCreatedToken));
        checked(host->storageDestroyedReceiver->add_DevToolsProtocolEventReceived(
            Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs* args) -> HRESULT {
                    auto host = weak.lock(); if (!host || host->stopping) return S_OK;
                    LPWSTR json = nullptr;
                    try {
                        checked(args->get_ParameterObjectAsJson(&json));
                        if (!json || wcsnlen_s(json, 65537) > 65536) throw std::runtime_error("Storage event limit");
                        const auto event = StorageJson(std::wstring(json)).object();
                        const auto id = storageInteger(event.at(L"executionContextId"));
                        const auto unique = StorageJson(event.at(L"executionContextUniqueId")).stringValue();
                        const auto found = host->storageContexts.find(id);
                        if (found != host->storageContexts.end() && found->second.uniqueId == unique)
                            host->storageContexts.erase(found);
                    } catch (...) { host->storageRuntimeReady = false; host->storageContexts.clear(); ++host->storageGeneration; }
                    CoTaskMemFree(json); return S_OK;
                }).Get(), &host->storageDestroyedToken));
        checked(host->storageClearedReceiver->add_DevToolsProtocolEventReceived(
            Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs*) -> HRESULT {
                    auto host = weak.lock(); if (host) { host->storageContexts.clear(); ++host->storageGeneration; }
                    return S_OK;
                }).Get(), &host->storageClearedToken));
        ++host->pending;
        const auto hr = host->web->CallDevToolsProtocolMethod(L"Runtime.enable", L"{}",
            Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                [host](HRESULT status, LPCWSTR) -> HRESULT {
                    host->storageRuntimeReady = SUCCEEDED(status); host->finishPending(); return S_OK;
                }).Get());
        if (FAILED(hr)) { host->finishPending(); host->storageRuntimeReady = false; }
    } catch (...) { host->storageRuntimeReady = false; }
}
static std::vector<std::wstring> lines(const std::wstring& value) {
    std::vector<std::wstring> result;
    if (value.empty()) return result;
    size_t begin = 0;
    for (;;) {
        const auto end = value.find(L'\n', begin);
        result.push_back(value.substr(begin, end == std::wstring::npos ? end : end - begin));
        if (end == std::wstring::npos) return result;
        begin = end + 1;
    }
}
static std::shared_ptr<const BrowserNetworkContext> parseNetworkContext(const wchar_t* agent,
    const wchar_t* origins, const wchar_t* headers, const wchar_t* route) {
    auto context = std::make_shared<BrowserNetworkContext>();
    context->userAgent = boundedWide(agent, 2048);
    if (context->userAgent.empty() || std::any_of(context->userAgent.begin(), context->userAgent.end(), [](wchar_t c) {
        return c < 32 || c == 127;
    })) throw std::runtime_error("Invalid user agent");
    const auto allowed = lines(boundedWide(origins, 64 * 2048));
    if (allowed.empty() || allowed.size() > 64) throw std::runtime_error("Origin limit");
    for (const auto& declared : allowed) {
        auto origin = requestOrigin(declared);
        if (origin.empty()) throw std::runtime_error("Invalid origin");
        context->origins.push_back(std::move(origin));
    }
    const auto payload = boundedWide(headers, 65536);
    if (utf8(payload.c_str()).size() > 65536) throw std::runtime_error("Header limit");
    const auto pairs = lines(payload);
    if (pairs.size() % 2 || pairs.size() > 128) throw std::runtime_error("Header limit");
    const std::wstring punctuation = L"!#$%&'*+-.^_`|~";
    const std::vector<std::wstring> forbidden = {L"host", L"connection", L"proxy-authorization", L"proxy-connection",
        L"content-length", L"transfer-encoding", L"user-agent"};
    for (size_t i = 0; i < pairs.size(); i += 2) {
        const auto name = lowerAscii(pairs[i]); const auto& value = pairs[i + 1];
        if (name.empty() || name.size() > 1024 || std::find(forbidden.begin(), forbidden.end(), name) != forbidden.end() ||
            std::any_of(name.begin(), name.end(), [&punctuation](wchar_t c) {
                return !((c >= L'a' && c <= L'z') || (c >= L'0' && c <= L'9') || punctuation.find(c) != std::wstring::npos);
            }) || std::any_of(value.begin(), value.end(), [](wchar_t c) { return (c < 32 && c != L'\t') || c == 127; }))
            throw std::runtime_error("Invalid source header");
        if (std::any_of(context->headers.begin(), context->headers.end(), [&name](const auto& entry) { return entry.first == name; }))
            throw std::runtime_error("Duplicate source header");
        context->headers.emplace_back(name, value);
    }
    const auto routePayload = boundedWide(route, 512 + 1 + 4096);
    const auto routeLines = lines(routePayload);
    if (routeLines.empty()) throw std::runtime_error("Missing proxy route");
    const auto& selected = routeLines.front();
    if (selected.size() > 512 || (routeLines.size() > 1 && routePayload.size() > selected.size() + 1 + 4096))
        throw std::runtime_error("Proxy route limit");
    if (routeLines.size() > 1 && (selected == L"direct" || selected == L"system"))
        throw std::runtime_error("Unexpected proxy bypass");
    if (selected == L"direct") context->arguments = L"--no-proxy-server";
    else if (selected != L"system") {
        const auto prefix = selected.rfind(L"http://", 0) == 0 ? 7U :
            selected.rfind(L"socks5://", 0) == 0 ? 9U : 0U;
        if (!prefix) throw std::runtime_error("Unsupported proxy");
        const auto authority = selected.substr(prefix);
        const auto colon = authority.rfind(L':');
        if (colon == std::wstring::npos || colon == 0 || colon + 1 == authority.size()) throw std::runtime_error("Invalid proxy");
        const auto host = authority.substr(0, colon), port = authority.substr(colon + 1);
        if ((host.front() == L'[' && (host.back() != L']' || host.find(L':') == std::wstring::npos)) ||
            (host.front() != L'[' && host.find_first_of(L":[]") != std::wstring::npos))
            throw std::runtime_error("Invalid proxy host");
        if (port.size() > 5 || std::any_of(port.begin(), port.end(), [](wchar_t c) { return c < L'0' || c > L'9'; }) ||
            std::stoul(port) < 1 || std::stoul(port) > 65535 || std::any_of(host.begin(), host.end(), [](wchar_t c) {
                return !((c >= L'a' && c <= L'z') || (c >= L'A' && c <= L'Z') || (c >= L'0' && c <= L'9') ||
                    c == L'.' || c == L'-' || c == L'_' || c == L':' || c == L'[' || c == L']');
            })) throw std::runtime_error("Invalid proxy");
        context->arguments = L"--proxy-server=" + selected + L" --proxy-bypass-list=<-loopback>";
        for (size_t i = 1; i < routeLines.size(); ++i) {
            const auto& rule = routeLines[i];
            if (rule != L"<local>" && (rule.empty() || rule.front() == L'.' ||
                std::any_of(rule.begin(), rule.end(), [](wchar_t c) {
                    return !((c >= L'a' && c <= L'z') || (c >= L'0' && c <= L'9') ||
                        c == L'.' || c == L'-' || c == L'_' || c == L'*');
                }))) throw std::runtime_error("Invalid proxy bypass");
            context->arguments += L";" + rule;
        }
    }
    return context;
}
static bool post(std::shared_ptr<Host> host, std::function<void()> action);

// Runs on the owning STA after the resource callback has returned. A failed Close retains
// both the controller and its uncompleted requests for the existing explicit close retry.
static bool closeFailedNetworkController(const std::shared_ptr<Host>& host) {
    if (host->controller && FAILED(host->controller->Close())) return false;
    host->cookies.Reset(); host->web.Reset(); host->controller.Reset();
    invalidateFocusIntent(host, true);
    // Do not rely on Close to commit request mutations or cancel requests. Never release an
    // unconfirmed request here; preserve its owner and report explicit close pending.
    return host->blockedNetworkRequests.empty();
}
static bool neutralizeNetworkRequest(const ComPtr<ICoreWebView2WebResourceRequest>& request) {
    if (!request || FAILED(request->put_Uri(L"about:blank"))) return false;
    LPWSTR actual = nullptr;
    const HRESULT read = request->get_Uri(&actual);
    const bool safe = SUCCEEDED(read) && actual && wcscmp(actual, L"about:blank") == 0;
    CoTaskMemFree(actual);
    return safe;
}
static void failNetworkPolicy(const std::shared_ptr<Host>& host, ComPtr<ICoreWebView2Deferral> deferred) {
    host->networkPolicyFailed = true;
    host->error = E_ACCESSDENIED;
    if (deferred) host->blockedNetworkRequests.push_back(std::move(deferred));
    // A full/shutting-down queue must not release a blocked request. Unconfirmed requests
    // retain their Host/STA/profile owner as cleanup-pending, even if a later Close succeeds.
    post(host, [host] { closeFailedNetworkController(host); });
}
static void configureNetwork(const std::shared_ptr<Host>& host) {
    if (!host->network) return;
    ComPtr<ICoreWebView2Settings> settings; checked(host->web->get_Settings(&settings));
    ComPtr<ICoreWebView2Settings2> settings2; checked(settings.As(&settings2));
    checked(settings2->put_UserAgent(host->network->userAgent.c_str()));
    checked(host->web->AddWebResourceRequestedFilter(L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL));
    host->networkHandler = Callback<ICoreWebView2WebResourceRequestedEventHandler>(
        [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
            auto host = weak.lock(); if (!host || host->stopping) return S_OK;
            LPWSTR uri = nullptr;
            ComPtr<ICoreWebView2Deferral> deferred;
            ComPtr<ICoreWebView2WebResourceRequest> request;
            if (FAILED(args->GetDeferral(&deferred)) || !deferred) {
                failNetworkPolicy(host, nullptr);
                return E_ACCESSDENIED;
            }
            try {
                checked(args->get_Request(&request));
                if (host->networkPolicyFailed) throw std::runtime_error("Browser policy is unavailable");
                checked(request->get_Uri(&uri)); const auto origin = requestOrigin(uri ? uri : L"");
                CoTaskMemFree(uri); uri = nullptr;
                ComPtr<ICoreWebView2HttpRequestHeaders> headers; checked(request->get_Headers(&headers));
                const auto& context = *host->network;
                const bool allowed = !origin.empty() && std::find(context.origins.begin(), context.origins.end(), origin) != context.origins.end();
                for (const auto& entry : context.headers) {
                    if (allowed) { checked(headers->SetHeader(entry.first.c_str(), entry.second.c_str())); continue; }
                    BOOL present = FALSE; checked(headers->Contains(entry.first.c_str(), &present));
                    if (!present) continue;
                    LPWSTR current = nullptr;
                    const HRESULT read = headers->GetHeader(entry.first.c_str(), &current);
                    const bool inherited = SUCCEEDED(read) && current && entry.second == current;
                    CoTaskMemFree(current); checked(read);
                    // Remove only this source's inherited value, preserving independently supplied SSO headers.
                    if (inherited) checked(headers->RemoveHeader(entry.first.c_str()));
                }
                checked(deferred->Complete());
            } catch (...) {
                CoTaskMemFree(uri);
                ComPtr<ICoreWebView2WebResourceResponse> denied;
                const bool installed = host->environment &&
                    SUCCEEDED(host->environment->CreateWebResourceResponse(nullptr, 403, L"Source request policy failed", L"", &denied)) &&
                    denied && SUCCEEDED(args->put_Response(denied.Get()));
                if (!installed || FAILED(deferred->Complete())) {
                    host->networkPolicyFailed = true;
                    host->error = E_ACCESSDENIED;
                    const bool neutralized = neutralizeNetworkRequest(request);
                    // Commit the fixed non-network URI while the request/controller are live.
                    // Do not rely on Close to commit request mutations or cancel requests.
                    if (neutralized && SUCCEEDED(deferred->Complete())) failNetworkPolicy(host, nullptr);
                    else failNetworkPolicy(host, std::move(deferred));
                }
            }
            return S_OK;
        });
    checked(host->web->add_WebResourceRequested(host->networkHandler.Get(), &host->networkToken));
}

static int documentResponseStatus(ICoreWebView2WebResourceResponseReceivedEventArgs* args, const std::wstring& target) {
    ComPtr<ICoreWebView2WebResourceRequest> request;
    if (FAILED(args->get_Request(&request)) || !request) return 0;
    LPWSTR uri = nullptr;
    const bool matches = SUCCEEDED(request->get_Uri(&uri)) && uri && target == uri;
    CoTaskMemFree(uri);
    if (!matches) return 0;

    ComPtr<ICoreWebView2HttpRequestHeaders> headers;
    if (FAILED(request->get_Headers(&headers)) || !headers) return 0;
    LPWSTR destination = nullptr;
    const bool topLevel = SUCCEEDED(headers->GetHeader(L"Sec-Fetch-Dest", &destination)) &&
        destination && wcscmp(destination, L"document") == 0;
    CoTaskMemFree(destination);
    if (!topLevel) return 0;

    ComPtr<ICoreWebView2WebResourceResponseView> response;
    int status = 0;
    if (FAILED(args->get_Response(&response)) || !response ||
        FAILED(response->get_StatusCode(&status))) return 0;
    // A redirect has the same navigation ID. Wait for its destination's actual response.
    return (status >= 200 && status < 300) || (status >= 400 && status <= 599) ? status : 0;
}

static void observeDocumentProgress(const std::shared_ptr<Host>& host, const ComPtr<ICoreWebView2_2>& web) {
    checked(host->web->add_ContentLoading(Callback<ICoreWebView2ContentLoadingEventHandler>(
        [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2ContentLoadingEventArgs* args) -> HRESULT {
            auto host = weak.lock();
            if (!host || host->stopping || host->navigationUri.empty()) return S_OK;
            UINT64 id = 0;
            BOOL errorPage = TRUE;
            if (SUCCEEDED(args->get_NavigationId(&id)) && id == host->storageNavigationId &&
                SUCCEEDED(args->get_IsErrorPage(&errorPage))) {
                host->loadingDocumentContent = !errorPage;
            }
            return S_OK;
        }).Get(), &host->contentLoadingToken));
    checked(web->add_DOMContentLoaded(Callback<ICoreWebView2DOMContentLoadedEventHandler>(
        [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DOMContentLoadedEventArgs* args) -> HRESULT {
            auto host = weak.lock();
            if (!host || host->stopping || !host->loadingDocumentContent) return S_OK;
            UINT64 id = 0;
            if (SUCCEEDED(args->get_NavigationId(&id)) && id == host->storageNavigationId) host->documentReady = true;
            return S_OK;
        }).Get(), &host->domReadyToken));
    checked(web->add_WebResourceResponseReceived(Callback<ICoreWebView2WebResourceResponseReceivedEventHandler>(
        [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2WebResourceResponseReceivedEventArgs* args) -> HRESULT {
            auto host = weak.lock();
            if (!host || host->stopping || host->navigationUri.empty() ||
                host->navigationFailed || host->navigationHttpStatus != 0) return S_OK;
            host->navigationHttpStatus = documentResponseStatus(args, host->navigationUri);
            return S_OK;
        }).Get(), &host->documentResponseToken));
}

static std::string cookieJson(ICoreWebView2Cookie* cookie) {
    LPWSTR name = nullptr, value = nullptr, domain = nullptr, path = nullptr;
    auto release = [&] { CoTaskMemFree(name); CoTaskMemFree(value); CoTaskMemFree(domain); CoTaskMemFree(path); };
    try {
        checked(cookie->get_Name(&name)); checked(cookie->get_Value(&value));
        checked(cookie->get_Domain(&domain)); checked(cookie->get_Path(&path));
        BOOL secure, httpOnly, session; double expiry; COREWEBVIEW2_COOKIE_SAME_SITE_KIND sameSite;
        checked(cookie->get_IsSecure(&secure)); checked(cookie->get_IsHttpOnly(&httpOnly));
        checked(cookie->get_IsSession(&session)); checked(cookie->get_Expires(&expiry));
        checked(cookie->get_SameSite(&sameSite));
        std::string result = "{\"name\":" + quote(utf8(name)) + ",\"value\":" + quote(utf8(value)) +
            ",\"domain\":" + quote(utf8(domain)) + ",\"path\":" + quote(utf8(path)) +
            ",\"secure\":" + (secure ? "true" : "false") + ",\"httpOnly\":" + (httpOnly ? "true" : "false") +
            ",\"expiresAt\":" + (session ? "null" : std::to_string(static_cast<long long>(expiry * 1000))) +
            ",\"sameSite\":" + std::to_string(sameSite) + "}";
        release(); return result;
    } catch (...) { release(); throw; }
}
static LRESULT CALLBACK windowProc(HWND hwnd, UINT message, WPARAM w, LPARAM l) {
    auto host = reinterpret_cast<Host*>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    if (message == WM_NCCREATE) {
        host = static_cast<Host*>(reinterpret_cast<CREATESTRUCTW*>(l)->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(host));
    }
    if (host && message == WM_SIZE && host->controller) {
        HWND parent = nullptr;
        if (SUCCEEDED(host->controller->get_ParentWindow(&parent)) && parent == hwnd) {
            RECT bounds; GetClientRect(hwnd, &bounds); host->controller->put_Bounds(bounds);
        }
        return 0;
    }
    if (host && host->controller && !host->stopping) {
        if (message == WM_SETFOCUS) {
            host->controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
            return 0;
        }
        if (message == WM_KEYDOWN && w == VK_TAB) {
            host->controller->MoveFocus((GetKeyState(VK_SHIFT) & 0x8000)
                ? COREWEBVIEW2_MOVE_FOCUS_REASON_PREVIOUS : COREWEBVIEW2_MOVE_FOCUS_REASON_NEXT);
            return 0;
        }
    }
    if (host && message == WM_CLOSE) { host->returnRequested = true; return 0; }
    return DefWindowProcW(hwnd, message, w, l);
}
static void configureStorageClear(const std::shared_ptr<Host>& host) {
    if (!host->storageDenyProxy) return;
    ComPtr<ICoreWebView2Settings> settings;
    ComPtr<ICoreWebView2_22> filtered;
    checked(host->web->get_Settings(&settings));
    checked(settings->put_IsScriptEnabled(FALSE));
    checked(host->web.As(&filtered));
    checked(filtered->AddWebResourceRequestedFilterWithRequestSourceKinds(
        L"*", COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL, COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL));
    // The earlier generic network observer may set only headers; this final observer supplies every response.
    EventRegistrationToken token{};
    checked(host->web->add_WebResourceRequested(Callback<ICoreWebView2WebResourceRequestedEventHandler>(
        [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2WebResourceRequestedEventArgs* args) -> HRESULT {
            auto host = weak.lock(); if (!host || host->stopping) return E_ABORT;
            ComPtr<ICoreWebView2WebResourceRequest> request; LPWSTR uri = nullptr;
            HRESULT status = args->get_Request(&request);
            if (SUCCEEDED(status)) status = request->get_Uri(&uri);
            const bool document = SUCCEEDED(status) && uri && host->storageClearConfigured &&
                host->storageClearOrigin + L"/__mihon_storage_document" == uri;
            CoTaskMemFree(uri);
            ComPtr<ICoreWebView2WebResourceResponse> response;
            status = host->environment->CreateWebResourceResponse(nullptr, document ? 200 : 403,
                document ? L"OK" : L"Forbidden",
                L"Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
                L"Content-Security-Policy: default-src 'none'; sandbox allow-same-origin", &response);
            if (SUCCEEDED(status)) status = args->put_Response(response.Get());
            if (FAILED(status)) { host->networkPolicyFailed = true; host->error = E_ACCESSDENIED; }
            return status;
        }).Get(), &token));
}
static void runHost(std::shared_ptr<Host> host, std::wstring profile, HWND owner, bool visible,
                    std::shared_ptr<std::promise<void>> started) {
    GetSystemTimeAsFileTime(&host->startedAt);
    const HRESULT initialized = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    host->threadId = GetCurrentThreadId();
    MSG message; PeekMessageW(&message, nullptr, WM_USER, WM_USER, PM_NOREMOVE); started->set_value();
    try { if (SUCCEEDED(initialized)) {
        WNDCLASSEXW klass{}; klass.cbSize = sizeof(klass); klass.lpfnWndProc = windowProc; klass.hInstance = host->module;
        klass.lpszClassName = L"MihonSourceBrowserV1"; klass.hCursor = LoadCursor(nullptr, IDC_ARROW);
        if (!RegisterClassExW(&klass)) {
            const DWORD registrationError = GetLastError();
            WNDCLASSEXW existing{}; existing.cbSize = sizeof(existing);
            if (registrationError != ERROR_CLASS_ALREADY_EXISTS ||
                !GetClassInfoExW(host->module, klass.lpszClassName, &existing) ||
                existing.hInstance != host->module || existing.lpfnWndProc != windowProc) {
                throw std::runtime_error("Native window class registration failed");
            }
        }
        host->window = CreateWindowExW(0, klass.lpszClassName, L"Mihon — 图源网页", WS_OVERLAPPEDWINDOW,
            CW_USEDEFAULT, CW_USEDEFAULT, 960, 720, owner, nullptr, klass.hInstance, host.get());
        if (host->window) {
            if (visible) ShowWindow(host->window, SW_SHOWNOACTIVATE);
            if (host->network) {
                auto options = Microsoft::WRL::Make<CoreWebView2EnvironmentOptions>();
                checked(options.As(&host->environmentOptions));
                checked(host->environmentOptions->put_AdditionalBrowserArguments(host->network->arguments.c_str()));
            }
            // Until a process handle proves exit, an uncertain startup must keep this proxy/profile owner.
            if (host->storageDenyProxy) host->shutdownVerified = false;
            auto hr = CreateCoreWebView2EnvironmentWithOptions(nullptr, profile.c_str(), host->environmentOptions.Get(),
                Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>(
                [host, profile](HRESULT result, ICoreWebView2Environment* environment) -> HRESULT {
                    try {
                    host->error = result;
                    if (FAILED(result)) { host->finishPending(); return S_OK; }
                    host->environment = environment;
                    ComPtr<ICoreWebView2Environment7> environment7;
                    LPWSTR actual = nullptr;
                    if (FAILED(environment->QueryInterface(IID_PPV_ARGS(&environment7))) ||
                        FAILED(environment7->get_UserDataFolder(&actual)) || !actual ||
                        _wcsicmp(actual, profile.c_str()) != 0) {
                        CoTaskMemFree(actual); host->error = E_ACCESSDENIED; host->finishPending(); return S_OK;
                    }
                    CoTaskMemFree(actual);
                    HRESULT create = environment->CreateCoreWebView2Controller(host->window,
                        Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>(
                        [host](HRESULT result, ICoreWebView2Controller* controller) -> HRESULT {
                            try {
                            host->error = result;
                            if (SUCCEEDED(result)) {
                                host->controller = controller; controller->get_CoreWebView2(&host->web);
                                if (!host->browserProcess && host->web) {
                                    UINT32 pid = 0; host->web->get_BrowserProcessId(&pid);
                                    host->shutdownVerified = false;
                                    host->browserProcess = OpenProcess(SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
                                    if (!host->browserProcess) {
                                        host->error = HRESULT_FROM_WIN32(GetLastError()); host->finishPending(); return S_OK;
                                    }
                                    FILETIME creation, exitTime, kernel, user;
                                    if (!GetProcessTimes(host->browserProcess, &creation, &exitTime, &kernel, &user) ||
                                        GetProcessId(host->browserProcess) != pid || CompareFileTime(&creation, &host->startedAt) < 0) {
                                        CloseHandle(host->browserProcess); host->browserProcess = nullptr;
                                        host->error = E_ACCESSDENIED; host->finishPending(); return S_OK;
                                    }
                                }
                                if (host->stopping) { host->finishPending(); return S_OK; }
                                ComPtr<ICoreWebView2_2> web2;
                                host->error = host->web.As(&web2);
                                if (web2) host->error = web2->get_CookieManager(&host->cookies);
                                configureNetwork(host);
                                configureStorageClear(host);
                                if (web2 && !host->storageDenyProxy) observeDocumentProgress(host, web2);
                                RECT bounds; GetClientRect(host->window, &bounds); controller->put_Bounds(bounds);
                                try {
                                checked(host->web->add_NavigationStarting(Callback<ICoreWebView2NavigationStartingEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2NavigationStartingEventArgs* args) -> HRESULT {
                                        auto host = weak.lock(); if (!host) return S_OK;
                                        if (host->storageDenyProxy) {
                                            LPWSTR uri = nullptr;
                                            const auto status = args->get_Uri(&uri);
                                            const bool allowed = SUCCEEDED(status) && uri && host->storageClearConfigured &&
                                                host->storageClearOrigin + L"/__mihon_storage_document" == uri;
                                            CoTaskMemFree(uri);
                                            if (!allowed) { args->put_Cancel(TRUE); return S_OK; }
                                        }
                                        ++host->storageGeneration; host->storageCommitted = false;
                                        host->resetNavigationProgress();
                                        host->storageSource.clear();
                                        if (FAILED(args->get_NavigationId(&host->storageNavigationId))) host->storageNavigationId = 0;
                                        if (host->storageNavigationId && !host->storageDenyProxy) {
                                            LPWSTR uri = nullptr;
                                            if (SUCCEEDED(args->get_Uri(&uri)) && uri && !requestOrigin(uri).empty()) {
                                                host->navigationUri = uri;
                                            }
                                            CoTaskMemFree(uri);
                                        }
                                        return S_OK;
                                    }).Get(), &host->storageStartingToken));
                                checked(host->web->add_SourceChanged(Callback<ICoreWebView2SourceChangedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2SourceChangedEventArgs* args) -> HRESULT {
                                        auto host = weak.lock(); if (!host) return S_OK;
                                        ++host->storageGeneration;
                                        BOOL document = TRUE;
                                        if (FAILED(args->get_IsNewDocument(&document)) || document) {
                                            host->storageCommitted = false; host->storageSource.clear(); host->storageContexts.clear();
                                        } else {
                                            if (host->storageCommitted) host->storageSource = storageSource(host);
                                            for (auto& context : host->storageContexts) context.second.generation = host->storageGeneration;
                                        }
                                        return S_OK;
                                    }).Get(), &host->storageSourceToken));
                                checked(host->web->add_ProcessFailed(Callback<ICoreWebView2ProcessFailedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2ProcessFailedEventArgs*) -> HRESULT {
                                        auto host = weak.lock(); if (!host) return S_OK;
                                        ++host->storageGeneration; host->storageCommitted = false;
                                        host->storageNavigationId = 0; host->storageSource.clear(); host->storageContexts.clear();
                                        return S_OK;
                                    }).Get(), &host->storageProcessToken));
                                host->storageLifecycleReady = true;
                                } catch (...) { host->storageRuntimeReady = false; }
                                host->web->add_NavigationCompleted(Callback<ICoreWebView2NavigationCompletedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2NavigationCompletedEventArgs* args) -> HRESULT {
                                        auto host = weak.lock(); if (!host) return S_OK;
                                        BOOL success = FALSE; args->get_IsSuccess(&success);
                                        UINT64 id = 0;
                                        if (SUCCEEDED(args->get_NavigationId(&id)) && id != 0 && id == host->storageNavigationId && success) {
                                            host->storageSource = storageSource(host);
                                            host->storageCommitted = !host->storageSource.empty();
                                            if (host->storageLifecycleReady && storageOriginAllowed(requestOrigin(host->storageSource)) && !host->storageRuntimeStarted)
                                                configureStorageRuntime(host);
                                        }
                                        if (id != 0 && id == host->storageNavigationId) {
                                            ComPtr<ICoreWebView2NavigationCompletedEventArgs2> response;
                                            int status = 0;
                                            if (SUCCEEDED(args->QueryInterface(IID_PPV_ARGS(&response))))
                                                response->get_HttpStatusCode(&status);
                                            host->navigationHttpStatus = status;
                                            // HTTP error documents remain interactive, including verification pages.
                                            const bool document = success || (status >= 400 && status <= 599);
                                            host->navigationFailed = !document;
                                            if (document) ++host->navigations;
                                        }
                                        return S_OK;
                                    }).Get(), &host->navigationToken);
                                checked(host->web->add_HistoryChanged(Callback<ICoreWebView2HistoryChangedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, IUnknown*) -> HRESULT {
                                        auto host = weak.lock();
                                        if (host && !host->stopping) ++host->historyChangedSerial;
                                        return S_OK;
                                    }).Get(), &host->historyToken));
                                host->acceleratorHandler = Callback<ICoreWebView2AcceleratorKeyPressedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2Controller*, ICoreWebView2AcceleratorKeyPressedEventArgs* args) -> HRESULT {
                                        auto host = weak.lock(); if (!host || host->stopping) return S_OK;
                                        UINT key = 0; COREWEBVIEW2_KEY_EVENT_KIND kind{};
                                        if (FAILED(args->get_VirtualKey(&key)) || FAILED(args->get_KeyEventKind(&kind))) return S_OK;
                                        if (key == VK_LEFT && (kind == COREWEBVIEW2_KEY_EVENT_KIND_SYSTEM_KEY_DOWN ||
                                            kind == COREWEBVIEW2_KEY_EVENT_KIND_KEY_DOWN)) {
                                            INT details = 0; COREWEBVIEW2_PHYSICAL_KEY_STATUS physical{};
                                            if (FAILED(args->get_KeyEventLParam(&details)) || !(details & (1 << 29)) ||
                                                FAILED(args->get_PhysicalKeyStatus(&physical))) return S_OK;
                                            if ((GetKeyState(VK_CONTROL) & 0x8000) || (GetKeyState(VK_SHIFT) & 0x8000) ||
                                                (GetKeyState(VK_LWIN) & 0x8000) || (GetKeyState(VK_RWIN) & 0x8000)) return S_OK;
                                            if (FAILED(args->put_Handled(TRUE))) return S_OK;
                                            if (!physical.WasKeyDown && !host->dialogActive) ++host->backRequestedSerial;
                                            return S_OK;
                                        }
                                        if (key != VK_ESCAPE) return S_OK;
                                        if (kind == COREWEBVIEW2_KEY_EVENT_KIND_KEY_UP) { host->escapePressBlocked = false; return S_OK; }
                                        if (kind != COREWEBVIEW2_KEY_EVENT_KIND_KEY_DOWN) return S_OK;
                                        COREWEBVIEW2_PHYSICAL_KEY_STATUS physical{};
                                        if (FAILED(args->get_PhysicalKeyStatus(&physical))) return S_OK;
                                        // Keep the entire physical press with the default dialog, including
                                        // repeats arriving after its Closed event. A fresh down clears a missed up.
                                        if (host->dialogActive) { host->escapePressBlocked = true; return S_OK; }
                                        if (host->escapePressBlocked && physical.WasKeyDown) return S_OK;
                                        host->escapePressBlocked = false;
                                        host->returnRequested = true; args->put_Handled(TRUE);
                                        return S_OK;
                                    });
                                checked(controller->add_AcceleratorKeyPressed(host->acceleratorHandler.Get(), &host->acceleratorToken));
                                host->focusExitHandler = Callback<ICoreWebView2MoveFocusRequestedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2Controller*, ICoreWebView2MoveFocusRequestedEventArgs* args) -> HRESULT {
                                        auto host = weak.lock(); if (!host || host->stopping || !host->controller) return S_OK;
                                        HWND parent = nullptr; COREWEBVIEW2_MOVE_FOCUS_REASON reason;
                                        if (FAILED(host->controller->get_ParentWindow(&parent)) || !IsWindow(parent) || parent == host->window ||
                                            FAILED(args->get_Reason(&reason)) ||
                                            (reason != COREWEBVIEW2_MOVE_FOCUS_REASON_NEXT && reason != COREWEBVIEW2_MOVE_FOCUS_REASON_PREVIOUS)) return S_OK;
                                        if (FAILED(args->put_Handled(TRUE))) return E_FAIL;
                                        host->focusExitDirection = static_cast<int>(reason); ++host->focusExitSerial;
                                        return S_OK;
                                    });
                                checked(controller->add_MoveFocusRequested(host->focusExitHandler.Get(), &host->focusExitToken));
                                checked(host->web->GetDevToolsProtocolEventReceiver(L"Page.javascriptDialogOpening", &host->dialogOpeningReceiver));
                                checked(host->web->GetDevToolsProtocolEventReceiver(L"Page.javascriptDialogClosed", &host->dialogClosedReceiver));
                                checked(host->dialogOpeningReceiver->add_DevToolsProtocolEventReceived(
                                    Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs*) -> HRESULT {
                                        auto host = weak.lock(); if (host && !host->stopping) host->dialogActive = true;
                                        return S_OK;
                                    }).Get(), &host->dialogOpeningToken));
                                checked(host->dialogClosedReceiver->add_DevToolsProtocolEventReceived(
                                    Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                                    [weak = std::weak_ptr<Host>(host)](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs*) -> HRESULT {
                                        auto host = weak.lock(); if (host && !host->stopping) host->dialogActive = false;
                                        return S_OK;
                                    }).Get(), &host->dialogClosedToken));
                                // Subscribe before enabling; the public JVM factory waits for ready
                                // before returning a host that can navigate (raw C ABI callers must too).
                                // The two callbacks deliberately never read dialog/prompt payloads.
                                if (SUCCEEDED(host->error)) {
                                    auto completion = Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                                        [host](HRESULT status, LPCWSTR) -> HRESULT {
                                            host->error = status; host->dialogObservationReady = SUCCEEDED(status);
                                            host->finishPending(); return S_OK;
                                        });
                                    ++host->pending;
                                    const HRESULT enable = host->web->CallDevToolsProtocolMethod(L"Page.enable", L"{}", completion.Get());
                                    if (FAILED(enable)) { host->error = enable; host->finishPending(); }
                                }
                            }
                            host->finishPending(); return S_OK;
                            } catch (...) { host->error = E_FAIL; host->finishPending(); return S_OK; }
                        }).Get());
                    if (FAILED(create)) { host->error = create; host->finishPending(); }
                    return S_OK;
                    } catch (...) { host->error = E_FAIL; host->finishPending(); return S_OK; }
                }).Get());
            if (FAILED(hr)) { host->error = hr; host->finishPending(); }
        } else { host->error = HRESULT_FROM_WIN32(GetLastError()); host->finishPending(); }
        while (GetMessageW(&message, nullptr, 0, 0) > 0) {
            if (message.message == dispatchMessage) {
                for (;;) {
                    std::function<void()> action;
                    { std::lock_guard<std::mutex> lock(host->queueMutex);
                      if (host->queue.empty()) break;
                      action = std::move(host->queue.front()); host->queue.pop_front(); }
                    action();
                }
            } else { TranslateMessage(&message); DispatchMessageW(&message); }
        }
    } else host->error = initialized;
    } catch (...) { host->error = E_FAIL; }
    invalidateFocusIntent(host, true);
    { std::lock_guard<std::mutex> lock(host->queueMutex); host->accepting = false; host->queue.clear(); }
        if (host->web) host->web->remove_NavigationCompleted(host->navigationToken);
        if (host->web && !host->storageDenyProxy) {
            host->web->remove_ContentLoading(host->contentLoadingToken);
            ComPtr<ICoreWebView2_2> web2;
            if (SUCCEEDED(host->web.As(&web2))) {
                web2->remove_DOMContentLoaded(host->domReadyToken);
                web2->remove_WebResourceResponseReceived(host->documentResponseToken);
            }
        }
        if (host->web) host->web->remove_NavigationStarting(host->storageStartingToken);
        if (host->web) host->web->remove_SourceChanged(host->storageSourceToken);
        if (host->web) host->web->remove_ProcessFailed(host->storageProcessToken);
        if (host->storageCreatedReceiver) host->storageCreatedReceiver->remove_DevToolsProtocolEventReceived(host->storageCreatedToken);
        if (host->storageDestroyedReceiver) host->storageDestroyedReceiver->remove_DevToolsProtocolEventReceived(host->storageDestroyedToken);
        if (host->storageClearedReceiver) host->storageClearedReceiver->remove_DevToolsProtocolEventReceived(host->storageClearedToken);
        host->storageCreatedReceiver.Reset(); host->storageDestroyedReceiver.Reset(); host->storageClearedReceiver.Reset();
        if (host->web) host->web->remove_HistoryChanged(host->historyToken);
        if (host->web && host->networkHandler) host->web->remove_WebResourceRequested(host->networkToken);
        host->networkHandler.Reset();
        if (host->dialogOpeningReceiver) host->dialogOpeningReceiver->remove_DevToolsProtocolEventReceived(host->dialogOpeningToken);
        if (host->dialogClosedReceiver) host->dialogClosedReceiver->remove_DevToolsProtocolEventReceived(host->dialogClosedToken);
        host->dialogOpeningReceiver.Reset(); host->dialogClosedReceiver.Reset();
        if (host->controller) {
            host->controller->remove_AcceleratorKeyPressed(host->acceleratorToken);
            host->controller->remove_MoveFocusRequested(host->focusExitToken); host->controller->Close();
        }
        host->focusExitHandler.Reset();
        host->acceleratorHandler.Reset();
        host->cookies.Reset(); host->web.Reset(); host->controller.Reset(); host->environment.Reset();
        host->environmentOptions.Reset();
        if (host->window) { DestroyWindow(host->window); host->window = nullptr; }
        if (SUCCEEDED(initialized)) CoUninitialize();
    if (host->browserProcess && WaitForSingleObject(host->browserProcess, INFINITE) == WAIT_OBJECT_0) {
        host->shutdownVerified = true; CloseHandle(host->browserProcess); host->browserProcess = nullptr;
    }
    if (host->shutdownVerified) {
        host->storageDenyProxy.reset();
        CloseHandle(host->profileLock); host->profileLock = INVALID_HANDLE_VALUE;
    }
    host->exited.set_value();
}
static std::shared_ptr<Host> findHost(unsigned long long id) {
    std::lock_guard<std::mutex> lock(registryMutex);
    auto entry = registry.find(id); return entry == registry.end() ? nullptr : entry->second;
}
static bool post(std::shared_ptr<Host> host, std::function<void()> action) {
    std::lock_guard<std::mutex> lock(host->queueMutex);
    if (!host->accepting || host->queue.size() >= 256) return false;
    host->queue.push_back(std::move(action));
    if (!PostThreadMessageW(host->threadId, dispatchMessage, 0, 0)) { host->queue.pop_back(); return false; }
    return true;
}
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 80064; }
extern "C" __declspec(dllexport) int sb_storage_abi() noexcept { return 1; }
extern "C" __declspec(dllexport) int sb_attach(unsigned long long id, void* target) noexcept {
    try {
        auto host = findHost(id); if (!host) return -1;
        if (host->storageDenyProxy) return -1;
        auto parent = static_cast<HWND>(target);
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, parent, reply] {
            try {
                DWORD pid = 0; RECT client{}; HWND actual = nullptr;
                GetWindowThreadProcessId(parent, &pid);
                if (host->stopping || !host->controller || !IsWindow(parent) || pid != GetCurrentProcessId() ||
                    !GetClientRect(parent, &client)) { invalidateFocusIntent(host); reply->set_value(-1); return; }
                checked(host->controller->get_ParentWindow(&actual));
                if (actual != parent) {
                    // A grant cannot bind to a half-completed/failed reparent.
                    invalidateFocusIntent(host, false, true);
                    checked(host->controller->put_ParentWindow(parent));
                }
                checked(host->controller->put_Bounds(client));
                checked(host->controller->put_IsVisible(IsWindowVisible(parent) && !IsIconic(GetAncestor(parent, GA_ROOT))));
                checked(host->controller->NotifyParentWindowPositionChanged());
                { std::lock_guard<std::mutex> lock(host->focusIntentMutex);
                  if (host->focusAttachedParent != parent) {
                      host->focusIntentToken = 0; host->focusIntentParent = nullptr;
                  }
                  host->focusAttachedParent = parent; }
                reply->set_value(0);
            } catch (...) { invalidateFocusIntent(host, false, true); reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(30s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
static int requestFocus(unsigned long long id, int reason, HWND requestedParent, unsigned long long token, bool withIntent) noexcept {
    try {
        auto host = findHost(id); if (!host || reason < 0 || reason > 2) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply, reason, requestedParent, token, withIntent] {
            try {
                // Check before OS guards, so a hidden peer cannot mask an expired ticket.
                if (withIntent && !matchesFocusIntent(host, requestedParent, token)) { reply->set_value(2); return; }
                if (host->stopping || !host->controller) { reply->set_value(-1); return; }
                HWND parent = nullptr; checked(host->controller->get_ParentWindow(&parent));
                if (withIntent && parent != requestedParent) { reply->set_value(2); return; }
                DWORD pid = 0; const DWORD thread = GetWindowThreadProcessId(parent, &pid);
                GUITHREADINFO info{}; info.cbSize = sizeof(info);
                const auto root = GetAncestor(parent, GA_ROOT);
                if (!IsWindow(parent) || pid != GetCurrentProcessId() || !IsWindowVisible(parent) || !IsWindowEnabled(parent) ||
                    !root || IsIconic(root) || GetForegroundWindow() != root || !GetGUIThreadInfo(thread, &info) ||
                    (info.hwndFocus != parent && !IsChild(parent, info.hwndFocus) &&
                        !(withIntent && info.hwndFocus == root))) { reply->set_value(0); return; }
                // Linearization point: revokes before this check reject the handoff.
                // After admission commits, a later revoke cannot retract the following COM call.
                if (withIntent && !matchesFocusIntent(host, parent, token)) { reply->set_value(2); return; }
                checked(host->controller->MoveFocus(static_cast<COREWEBVIEW2_MOVE_FOCUS_REASON>(reason)));
                reply->set_value(1);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(30s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
extern "C" __declspec(dllexport) int sb_focus(unsigned long long id, int reason) noexcept {
    return requestFocus(id, reason, nullptr, 0, false);
}
extern "C" __declspec(dllexport) unsigned long long sb_focus_intent(unsigned long long id, void* target, int active) noexcept {
    try {
        auto host = findHost(id); if (!host || (active != 0 && active != 1)) return 0;
        const auto parent = static_cast<HWND>(target);
        std::lock_guard<std::mutex> lock(host->focusIntentMutex);
        if (!active) { if (host->focusIntentParent == parent) host->focusIntentToken = 0; return 0; }
        if (!host->focusIntentsOpen || !parent || host->focusAttachedParent != parent) return 0;
        if (++host->focusIntentGeneration == 0) {
            host->focusIntentsOpen = false; host->focusIntentToken = 0; host->focusIntentParent = nullptr; return 0;
        }
        host->focusIntentParent = parent;
        host->focusIntentToken = host->focusIntentGeneration;
        return host->focusIntentToken;
    } catch (...) { return 0; }
}
extern "C" __declspec(dllexport) int sb_focus_with_intent(unsigned long long id, void* parent, unsigned long long token, int reason) noexcept {
    return requestFocus(id, reason, static_cast<HWND>(parent), token, true);
}
extern "C" __declspec(dllexport) int sb_runtime(wchar_t* buffer, int capacity) noexcept {
    LPWSTR version = nullptr; HRESULT hr = GetAvailableCoreWebView2BrowserVersionString(nullptr, &version);
    if (FAILED(hr) || !version) return -1;
    int length = static_cast<int>(wcslen(version)) + 1;
    if (capacity >= length) wcscpy_s(buffer, capacity, version);
    CoTaskMemFree(version); return capacity >= length ? length : -2;
}
static unsigned long long openHost(const wchar_t* profile, void* owner, int visible,
    std::shared_ptr<const BrowserNetworkContext> network = nullptr,
    std::shared_ptr<StorageDenyProxy> storageProxy = nullptr) noexcept {
    try {
        if (!profile || !*profile) return 0;
        auto host = std::make_shared<Host>();
        host->network = std::move(network);
        host->storageDenyProxy = std::move(storageProxy);
        host->profileLock = CreateFileW((std::wstring(profile) + L"\\.mihon-browser.lock").c_str(),
            GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (host->profileLock == INVALID_HANDLE_VALUE) return 0;
        host->module = pinBridgeModule();
        if (!host->module) { CloseHandle(host->profileLock); return 0; }
        auto started = std::make_shared<std::promise<void>>(); auto ready = started->get_future();
        const auto id = nextId.fetch_add(1);
        { std::lock_guard<std::mutex> lock(registryMutex); registry[id] = host; }
        try {
            std::thread(runHost, host, std::wstring(profile), static_cast<HWND>(owner), visible != 0, started).detach();
        } catch (...) {
            CloseHandle(host->profileLock); std::lock_guard<std::mutex> lock(registryMutex); registry.erase(id); return 0;
        }
        ready.wait_for(5s); return id;
    } catch (...) { return 0; }
}
extern "C" __declspec(dllexport) unsigned long long sb_open(const wchar_t* profile, void* owner, int visible) noexcept {
    return openHost(profile, owner, visible);
}
extern "C" __declspec(dllexport) unsigned long long sb_open_context(const wchar_t* profile, void* owner, int visible,
    const wchar_t* userAgent, const wchar_t* origins, const wchar_t* headers, const wchar_t* route) noexcept {
    try { return openHost(profile, owner, visible, parseNetworkContext(userAgent, origins, headers, route)); }
    catch (...) { return 0; }
}
extern "C" __declspec(dllexport) int sb_storage_clear_abi() noexcept { return 1; }
extern "C" __declspec(dllexport) unsigned long long sb_open_creativecomic_clear(const wchar_t* profile) noexcept {
    try {
        auto proxy = std::make_shared<StorageDenyProxy>();
        auto network = std::make_shared<BrowserNetworkContext>();
        network->userAgent = L"Mihon fixed session cleanup";
        network->arguments = L"--proxy-server=http://127.0.0.1:" + std::to_wstring(proxy->port()) +
            L" --proxy-bypass-list=<-loopback> --disable-quic --disable-background-networking"
            L" --force-webrtc-ip-handling-policy=disable_non_proxied_udp";
        return openHost(profile, nullptr, 0, network, proxy);
    } catch (...) { return 0; }
}

class StorageClearRun : public std::enable_shared_from_this<StorageClearRun> {
    std::shared_ptr<Host> host;
    Reply reply;
    unsigned long long generation;
    UINT32 pid = 0;
    std::wstring source, frame;
    unsigned step = 0;
    bool done = false;
    static constexpr const wchar_t* keys[] = {L"accessToken", L"refreshToken", L"userId", L"isTaskSign"};
    bool current() const {
        return host->storageDenyProxy && host->storageClearConfigured &&
            source == host->storageClearOrigin + L"/__mihon_storage_document" &&
            storageCurrent(host, generation, pid, source);
    }
    void fail() { if (!done) { done = true; reply->set_value("!storage-clear"); } }
    void call(const wchar_t* method, const std::wstring& parameters,
        std::function<void(const std::wstring&)> next) {
        if (!current()) { fail(); return; }
        auto self = shared_from_this(); ++host->pending;
        const auto hr = host->web->CallDevToolsProtocolMethod(method, parameters.c_str(),
            Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                [self, next](HRESULT status, LPCWSTR value) -> HRESULT {
                    try {
                        checked(status);
                        if (!self->current() || !value || wcsnlen_s(value, 65537) > 65536)
                            throw std::runtime_error("Storage cleanup document changed");
                        next(std::wstring(value));
                    } catch (...) { self->fail(); }
                    self->host->finishPending(); return S_OK;
                }).Get());
        if (FAILED(hr)) { host->finishPending(); fail(); }
    }
    void verify(std::function<void()> next) {
        auto self = shared_from_this();
        call(L"Page.getFrameTree", L"{}", [self, next](const std::wstring& value) {
            const auto root = StorageJson(value).object();
            const auto tree = StorageJson(root.at(L"frameTree")).object();
            const auto top = StorageJson(tree.at(L"frame")).object();
            const auto id = StorageJson(top.at(L"id")).stringValue();
            if (id.size() != 32 || id.find_first_not_of(L"0123456789abcdefABCDEF") != std::wstring::npos ||
                StorageJson(top.at(L"securityOrigin")).stringValue() != self->host->storageClearOrigin ||
                StorageJson(top.at(L"url")).stringValue() != self->source ||
                (!self->frame.empty() && self->frame != id)) throw std::runtime_error("Storage cleanup frame");
            self->frame = id; next();
        });
    }
    void verifyKeysAbsent() {
        auto self = shared_from_this();
        call(L"Page.createIsolatedWorld",
            L"{\"frameId\":\"" + frame + L"\",\"worldName\":\"mihon-declared-storage-v1\"}",
            [self](const std::wstring& value) {
                const auto contextId = storageContextId(value.c_str());
                const auto found = self->host->storageContexts.find(contextId);
                if (found == self->host->storageContexts.end() || found->second.frameId != self->frame ||
                    found->second.generation != self->generation) throw std::runtime_error("Storage cleanup world");
                const auto uniqueId = found->second.uniqueId;
                // Evaluate only fixed names in the inert document and return one boolean.
                std::wstring script = L"top===self&&location.origin==='" + self->host->storageClearOrigin + L"'";
                for (const auto key : keys) script += std::wstring(L"&&localStorage.getItem('") + key + L"')===null";
                const auto request = std::string("{\"uniqueContextId\":") + quote(utf8(uniqueId.c_str())) +
                    ",\"expression\":" + quote(utf8(script.c_str())) + ",\"returnByValue\":true}";
                self->call(L"Runtime.evaluate", std::wstring(request.begin(), request.end()),
                    [self, contextId, uniqueId](const std::wstring& result) {
                        const auto active = self->host->storageContexts.find(contextId);
                        if (active == self->host->storageContexts.end() || active->second.uniqueId != uniqueId ||
                            active->second.frameId != self->frame || active->second.generation != self->generation)
                            throw std::runtime_error("Storage cleanup world changed");
                        const auto root = StorageJson(result).object();
                        const auto remote = StorageJson(root.at(L"result")).object();
                        if (root.size() != 1 || StorageJson(remote.at(L"type")).stringValue() != L"boolean" ||
                            remote.at(L"value") != L"true") throw std::runtime_error("Storage cleanup incomplete");
                        self->verify([self] {
                            if (!self->done) { self->done = true; self->reply->set_value("{\"cleared\":true}"); }
                        });
                    });
            });
    }
    std::wstring storage() const {
        return L"{\"storageId\":{\"securityOrigin\":\"" + host->storageClearOrigin + L"\",\"isLocalStorage\":true}";
    }
public:
    StorageClearRun(std::shared_ptr<Host> owner, Reply result) : host(std::move(owner)), reply(std::move(result)),
        generation(host->storageGeneration), source(host->storageSource) {
        checked(host->web->get_BrowserProcessId(&pid));
    }
    void advance() {
        auto self = shared_from_this();
        verify([self] {
            if (self->step == 4) {
                self->verifyKeysAbsent();
                return;
            }
            if (self->step > 4) throw std::runtime_error("Storage cleanup key");
#ifdef MIHON_SOURCE_BROWSER_TEST
            if (self->host->storageClearFailBefore == static_cast<int>(self->step))
                throw std::runtime_error("Synthetic storage cleanup interruption");
#endif
            self->call(L"DOMStorage.removeDOMStorageItem", self->storage() + L",\"key\":\"" + keys[self->step] + L"\"}",
                [self](const std::wstring& value) {
                    if (!StorageJson(value).object().empty()) throw std::runtime_error("Storage cleanup response");
                    self->verify([self] { ++self->step; self->advance(); });
                });
        });
    }
};
extern "C" __declspec(dllexport) int sb_call(unsigned long long id, int operation, const wchar_t* input,
                                            char* output, int capacity) noexcept {
    try {
        auto host = findHost(id); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        std::wstring text = input ? input : L"";
        if (!post(host, [host, reply, operation, text] {
            try {
                if (host->stopping) { reply->set_value("!closed"); return; }
                if (operation == 3) {
                    UINT32 pid = 0; if (host->web) host->web->get_BrowserProcessId(&pid);
                    reply->set_value("{\"ready\":" + std::string(host->cookies && SUCCEEDED(host->error) && host->dialogObservationReady ? "true" : "false") +
                        ",\"error\":" + std::to_string(host->error) + ",\"navigations\":" + std::to_string(host->navigations) +
                        ",\"navigationFailed\":" + (host->navigationFailed ? "true" : "false") +
                        ",\"navigationHttpStatus\":" + std::to_string(host->navigationHttpStatus) +
                        ",\"documentReady\":" + (host->documentReady ? "true" : "false") +
                        ",\"returnRequested\":" + (host->returnRequested ? "true" : "false") +
                        ",\"focusExitSerial\":" + std::to_string(host->focusExitSerial) +
                        ",\"focusExitDirection\":" + std::to_string(host->focusExitDirection) +
                        ",\"policyFailed\":" + (host->networkPolicyFailed ? "true" : "false") +
                        ",\"backRequestedSerial\":" + std::to_string(host->backRequestedSerial) +
                        ",\"historyChangedSerial\":" + std::to_string(host->historyChangedSerial) +
                        ",\"browserPid\":" + std::to_string(pid) + "}"); return;
                }
                if (!host->cookies) { reply->set_value("!unavailable"); return; }
                if (operation == 11) {
                    if (!text.empty() || !host->storageDenyProxy || host->storageClearConfigured ||
                        host->networkPolicyFailed || !host->storageLifecycleReady) throw std::runtime_error("Storage cleanup owner");
                    host->storageClearConfigured = true;
                    const auto target = host->storageClearOrigin + L"/__mihon_storage_document";
                    ++host->pending;
                    const auto hr = host->web->CallDevToolsProtocolMethod(L"Network.setBypassServiceWorker", LR"({"bypass":true})",
                        Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                            [host, reply, target](HRESULT status, LPCWSTR) -> HRESULT {
                                try { checked(status); checked(host->web->Navigate(target.c_str())); reply->set_value("{}"); }
                                catch (...) { reply->set_value("!storage-clear-document"); }
                                host->finishPending(); return S_OK;
                            }).Get());
                    if (FAILED(hr)) { host->finishPending(); reply->set_value("!storage-clear-document"); }
                    return;
                }
                if (operation == 12) {
                    if (!text.empty() || !host->storageDenyProxy) throw std::runtime_error("Storage cleanup command");
                    std::make_shared<StorageClearRun>(host, reply)->advance(); return;
                }
                if (operation == 9 || operation == 10) {
                    const auto generation = host->storageGeneration;
                    const auto source = host->storageSource;
                    UINT32 pid = 0;
                    checked(host->web->get_BrowserProcessId(&pid));
                    if (!storageCurrent(host, generation, pid, source)) throw std::runtime_error("Storage document unavailable");
                    if (operation == 9) {
                        if (!text.empty()) throw std::runtime_error("Storage proof input");
                        ++host->pending;
                        const auto hr = host->web->CallDevToolsProtocolMethod(L"Page.getFrameTree", L"{}",
                            Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                                [host, reply, generation, pid, source](HRESULT status, LPCWSTR json) -> HRESULT {
                                    try {
                                        checked(status);
                                        if (!storageCurrent(host, generation, pid, source) || !json ||
                                            wcsnlen_s(json, 65537) > 65536) throw std::runtime_error("Storage proof changed");
                                        const auto value = utf8(json);
                                        if (value.empty() || value.size() > 65536) throw std::runtime_error("Storage proof limit");
                                        reply->set_value(std::to_string(generation) + "\n" + value);
                                    } catch (...) { reply->set_value("!storage-proof"); }
                                    host->finishPending(); return S_OK;
                                }).Get());
                        if (FAILED(hr)) { host->finishPending(); reply->set_value("!storage-proof"); }
                        return;
                    }
                    if (text.size() > 256) throw std::runtime_error("Storage capture limit");
                    const auto fields = lines(text);
                    if (fields.size() != 3 || !storageOriginAllowed(fields[0]) || requestOrigin(source) != fields[0] ||
                        fields[1].size() != 32 || fields[1].find_first_not_of(L"0123456789abcdefABCDEF") != std::wstring::npos ||
                        fields[2].empty() || fields[2].size() > 20 ||
                        fields[2].find_first_not_of(L"0123456789") != std::wstring::npos ||
                        std::stoull(fields[2]) != generation) throw std::runtime_error("Storage capture identity");
                    const auto origin = fields[0];
                    const auto parameters = L"{\"frameId\":\"" + fields[1] + L"\",\"worldName\":\"mihon-declared-storage-v1\"}";
                    ++host->pending;
                    const auto hr = host->web->CallDevToolsProtocolMethod(L"Page.createIsolatedWorld", parameters.c_str(),
                        Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                            [host, reply, generation, pid, source, origin, frame = fields[1]](HRESULT status, LPCWSTR json) -> HRESULT {
                                try {
                                    checked(status);
                                    if (!storageCurrent(host, generation, pid, source)) throw std::runtime_error("Storage document changed");
                                    const auto contextId = storageContextId(json);
                                    const auto found = host->storageContexts.find(contextId);
                                    if (found == host->storageContexts.end() || found->second.frameId != frame ||
                                        found->second.generation != generation) throw std::runtime_error("Storage world unavailable");
                                    const auto uniqueId = found->second.uniqueId;
                                    // Only a committed top-level same-origin document may disclose the one declared key.
                                    const auto script = L"(()=>{if(top!==self||location.origin!=='" + origin +
                                        L"')throw Error('Storage origin unavailable');const value=localStorage.getItem('accessToken');"
                                        L"if(value!==null&&value.length>8192)throw Error('Storage value limit');return value})()";
                                    const auto expression = quote(utf8(script.c_str()));
                                    const auto request = std::string("{\"uniqueContextId\":") + quote(utf8(uniqueId.c_str())) +
                                        ",\"expression\":" + expression + ",\"returnByValue\":true}";
                                    std::wstring wideRequest(request.begin(), request.end());
                                    ++host->pending;
                                    const auto evaluate = host->web->CallDevToolsProtocolMethod(L"Runtime.evaluate", wideRequest.c_str(),
                                        Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                                            [host, reply, generation, pid, source, contextId, uniqueId](HRESULT status, LPCWSTR value) -> HRESULT {
                                                try {
                                                    checked(status);
                                                    const auto active = host->storageContexts.find(contextId);
                                                    if (!storageCurrent(host, generation, pid, source) || active == host->storageContexts.end() ||
                                                        active->second.uniqueId != uniqueId || active->second.generation != generation || !value ||
                                                        wcsnlen_s(value, 16385) > 16384) throw std::runtime_error("Storage capture changed");
                                                    auto result = utf8(value);
                                                    if (result.empty() || result.size() > 16384) throw std::runtime_error("Storage capture limit");
                                                    reply->set_value(std::move(result));
                                                } catch (...) { reply->set_value("!storage-capture"); }
                                                host->finishPending(); return S_OK;
                                            }).Get());
                                    if (FAILED(evaluate)) { host->finishPending(); reply->set_value("!storage-capture"); }
                                } catch (...) { reply->set_value("!storage-context"); }
                                host->finishPending(); return S_OK;
                            }).Get());
                    if (FAILED(hr)) { host->finishPending(); reply->set_value("!storage-context"); }
                    return;
                }
                if (operation == 1) {
                    if (host->storageDenyProxy) throw std::runtime_error("Storage cleanup navigation forbidden");
                    host->resetNavigationProgress();
                    checked(host->web->Navigate(text.c_str())); reply->set_value("{}"); return;
                }
                if (operation == 8) {
                    if (host->storageDenyProxy) throw std::runtime_error("Storage cleanup history forbidden");
                    if (!text.empty() || host->dialogActive) throw std::runtime_error("History navigation unavailable");
                    BOOL canGoBack = FALSE; checked(host->web->get_CanGoBack(&canGoBack));
                    const auto historyBefore = host->historyChangedSerial;
                    const auto navigationsBefore = host->navigations;
                    if (canGoBack) checked(host->web->GoBack());
                    reply->set_value(std::string("{\"wentBack\":") + (canGoBack ? "true" : "false") +
                        ",\"historySerial\":" + std::to_string(historyBefore) +
                        ",\"navigations\":" + std::to_string(navigationsBefore) + "}"); return;
                }
                // Only these fixed Cookie methods are exposed. The asynchronous callback owns
                // its result and Host; no JVM buffer or arbitrary DevTools method crosses the ABI.
                if (operation == 5 || operation == 6 || operation == 7) {
                    if ((operation == 5 && !text.empty()) || text.size() > 4 * 1024 * 1024)
                        throw std::runtime_error("Cookie protocol limit");
                    const wchar_t* method = operation == 5 ? L"Storage.getCookies" :
                        operation == 6 ? L"Network.setCookies" : L"Network.deleteCookies";
                    const auto parameters = operation == 5 ? std::wstring(L"{}") : text;
                    ++host->pending;
                    const HRESULT hr = host->web->CallDevToolsProtocolMethod(method, parameters.c_str(),
                        Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                        [host, reply](HRESULT result, LPCWSTR json) -> HRESULT {
                            try {
                                checked(result);
                                auto value = utf8(json);
                                if (value.empty() || value.size() > 4 * 1024 * 1024)
                                    throw std::runtime_error("Cookie protocol limit");
                                reply->set_value(std::move(value));
                            } catch (...) { reply->set_value("!cookie-protocol"); }
                            host->finishPending(); return S_OK;
                        }).Get());
                    if (FAILED(hr)) { host->finishPending(); reply->set_value("!cookie-protocol"); }
                    return;
                }
                if (operation == 4) {
                    if (text.size() > 5377) throw std::runtime_error("Cookie identity limit");
                    const auto first = text.find(L'\n');
                    const auto second = first == std::wstring::npos ? first : text.find(L'\n', first + 1);
                    if (first == std::wstring::npos || second == std::wstring::npos ||
                        text.find(L'\n', second + 1) != std::wstring::npos || first == 0 ||
                        second == first + 1 || second + 1 == text.size()) throw std::runtime_error("Cookie identity");
                    const auto name = text.substr(0, first), domain = text.substr(first + 1, second - first - 1), path = text.substr(second + 1);
                    if (name.size() > 1024 || domain.size() > 255 || path.size() > 4096 || path[0] != L'/')
                        throw std::runtime_error("Cookie identity limit");
                    checked(host->cookies->DeleteCookiesWithDomainAndPath(name.c_str(), domain.c_str(), path.c_str()));
                    reply->set_value("{}"); return;
                }
                if (operation == 13) {
                    const auto separator = text.find(L'\n');
                    if (!host->documentReady || host->networkPolicyFailed || separator == std::wstring::npos ||
                        separator > 8192 || text.size() > 42 * 1024) {
                        reply->set_value("false"); return;
                    }
                    const auto origin = requestOrigin(text.substr(0, separator));
                    const auto source = storageSource(host);
                    if (origin.empty() || requestOrigin(source) != origin) {
                        reply->set_value("false"); return;
                    }
                    const auto names = lines(text.substr(separator + 1));
                    if (names.empty() || names.size() > 32) { reply->set_value("false"); return; }

                    const auto navigation = host->storageNavigationId;
                    ++host->pending;
                    const auto started = host->cookies->GetCookies(source.c_str(),
                        Callback<ICoreWebView2GetCookiesCompletedHandler>(
                            [host, reply, source, navigation, remaining = names](
                                HRESULT status, ICoreWebView2CookieList* list) mutable -> HRESULT {
                                try {
                                    UINT count = 0;
                                    if (!host->stopping && !host->networkPolicyFailed && host->documentReady &&
                                        navigation == host->storageNavigationId && storageSource(host) == source &&
                                        SUCCEEDED(status) && list && SUCCEEDED(list->get_Count(&count)) && count <= 4096) {
                                        for (UINT i = 0; i < count && !remaining.empty(); ++i) {
                                            ComPtr<ICoreWebView2Cookie> cookie;
                                            checked(list->GetValueAtIndex(i, &cookie));
                                            LPWSTR name = nullptr;
                                            const auto nameStatus = cookie->get_Name(&name);
                                            if (SUCCEEDED(nameStatus) && name) {
                                                const auto found = std::find(remaining.begin(), remaining.end(), name);
                                                if (found != remaining.end()) remaining.erase(found);
                                            }
                                            CoTaskMemFree(name);
                                        }
                                    }
                                    reply->set_value(remaining.empty() ? "true" : "false");
                                } catch (...) { reply->set_value("false"); }
                                host->finishPending(); return S_OK;
                            }).Get());
                    if (FAILED(started)) { host->finishPending(); reply->set_value("false"); }
                    return;
                }
                if (operation == 2) {
                    ++host->pending;
                    HRESULT hr = host->cookies->GetCookies(nullptr, Callback<ICoreWebView2GetCookiesCompletedHandler>(
                        [host, reply](HRESULT hr, ICoreWebView2CookieList* list) -> HRESULT {
                            try {
                                checked(hr); UINT count; checked(list->get_Count(&count));
                                if (count > 4096) throw std::runtime_error("Cookie limit");
                                std::string json = "[";
                                for (UINT i = 0; i < count; ++i) {
                                    ComPtr<ICoreWebView2Cookie> cookie; checked(list->GetValueAtIndex(i, &cookie));
                                    if (i) json += ','; json += cookieJson(cookie.Get());
                                }
                                reply->set_value(json + "]");
                            } catch (...) { reply->set_value("!cookies"); }
                            host->finishPending(); return S_OK;
                        }).Get());
                    if (FAILED(hr)) { host->finishPending(); reply->set_value("!cookies"); }
                    return;
                }
                reply->set_value("!operation");
            } catch (...) { reply->set_value("!native"); }
        })) return -2;
        if (result.wait_for(30s) != std::future_status::ready) return -3;
        auto value = result.get();
        if (!value.empty() && value[0] == '!') return -4;
        if (value.size() + 1 > static_cast<size_t>(capacity)) return -5;
        memcpy(output, value.c_str(), value.size() + 1); return static_cast<int>(value.size());
    } catch (...) { return -6; }
}
extern "C" __declspec(dllexport) int sb_cookie(unsigned long long id, const wchar_t* name, const wchar_t* value,
    const wchar_t* domain, const wchar_t* path, double expires, int secure, int httpOnly, int sameSite) noexcept {
    try {
        auto host = findHost(id); if (!host) return -1;
        if (!name || !value || !domain || !path || sameSite < 0 || sameSite > 2 ||
            !std::isfinite(expires) || (expires < 0 && expires != -1)) return -4;
        std::wstring copiedName(name), copiedValue(value), copiedDomain(domain), copiedPath(path);
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply, copiedName, copiedValue, copiedDomain, copiedPath, expires, secure, httpOnly, sameSite] {
            try {
                if (host->stopping || !host->cookies) { reply->set_value(-1); return; }
                ComPtr<ICoreWebView2Cookie> cookie;
                checked(host->cookies->CreateCookie(copiedName.c_str(), copiedValue.c_str(), copiedDomain.c_str(), copiedPath.c_str(), &cookie));
                checked(cookie->put_IsSecure(secure != 0)); checked(cookie->put_IsHttpOnly(httpOnly != 0));
                checked(cookie->put_SameSite(static_cast<COREWEBVIEW2_COOKIE_SAME_SITE_KIND>(sameSite)));
                checked(cookie->put_Expires(expires));
                checked(host->cookies->AddOrUpdateCookie(cookie.Get()));
                reply->set_value(0);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(30s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
extern "C" __declspec(dllexport) int sb_close(unsigned long long id) noexcept {
    try {
        auto host = findHost(id); if (!host) return 0;
        // Synchronous and independent of the STA queue: no new grants after close begins.
        invalidateFocusIntent(host, true);
        if (host->exit.wait_for(0s) != std::future_status::ready) {
            post(host, [host] {
                if (host->networkPolicyFailed && !closeFailedNetworkController(host)) return;
                { std::lock_guard<std::mutex> lock(host->queueMutex); host->accepting = false; }
                host->stopping = true; if (host->pending == 0) PostQuitMessage(0);
            });
            if (host->exit.wait_for(30s) != std::future_status::ready) return -2;
        }
        if (!host->shutdownVerified) {
            if (!host->browserProcess || WaitForSingleObject(host->browserProcess, 0) != WAIT_OBJECT_0) return -4;
            host->shutdownVerified = true; CloseHandle(host->browserProcess); host->browserProcess = nullptr;
            CloseHandle(host->profileLock); host->profileLock = INVALID_HANDLE_VALUE;
        }
        std::lock_guard<std::mutex> lock(registryMutex); registry.erase(id); return 0;
    } catch (...) { return -3; }
}
