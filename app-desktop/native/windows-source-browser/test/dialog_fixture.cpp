// Fixed, test-only commands for actual engine default dialogs. No arbitrary protocol/script input.
struct DialogProbe {
    ComPtr<ICoreWebView2DevToolsProtocolEventReceiver> opening, closed;
    EventRegistrationToken openingToken{}, closedToken{};
    unsigned sequence = 0, openedAt = 0, keyAt = 0, closedAt = 0, completed = 0;
    bool browserHandler = false;
    int kind = -1;
    HRESULT commandError = S_OK;
};
static DialogProbe dialogProbe;

static std::wstring dialogScalar(LPCWSTR json, const wchar_t* key) {
    std::wstring text = json ? json : L"";
    auto offset = text.find(std::wstring(L"\"") + key + L"\"");
    if (offset == std::wstring::npos) return {};
    offset = text.find(L':', offset); if (offset == std::wstring::npos) return {};
    ++offset; while (offset < text.size() && iswspace(text[offset])) ++offset;
    const auto end = text.find_first_of(L",}", offset);
    return text.substr(offset, end - offset);
}

class DialogEscapeArgs final : public Microsoft::WRL::RuntimeClass<
    Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>, ICoreWebView2AcceleratorKeyPressedEventArgs> {
    COREWEBVIEW2_KEY_EVENT_KIND kind;
    COREWEBVIEW2_PHYSICAL_KEY_STATUS physical{};
    BOOL handled = FALSE;
public:
    DialogEscapeArgs(int eventKind, int wasDown, int repeats) : kind(static_cast<COREWEBVIEW2_KEY_EVENT_KIND>(eventKind)) {
        physical.WasKeyDown = wasDown != 0; physical.RepeatCount = repeats;
    }
    HRESULT STDMETHODCALLTYPE get_KeyEventKind(COREWEBVIEW2_KEY_EVENT_KIND* value) override { *value = kind; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_VirtualKey(UINT* value) override { *value = VK_ESCAPE; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_KeyEventLParam(INT* value) override { *value = physical.WasKeyDown ? (1 << 30) : 1; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_PhysicalKeyStatus(COREWEBVIEW2_PHYSICAL_KEY_STATUS* value) override { *value = physical; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_Handled(BOOL* value) override { *value = handled; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_Handled(BOOL value) override { handled = value; return S_OK; }
};

extern "C" __declspec(dllexport) int sb_test_dialog_start(int kind) noexcept {
    try {
        auto host = onlyTestHost(); if (!host || kind < 0 || kind > 3) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, kind, reply] {
            try {
                if (host->stopping || !host->web || IsWindowVisible(host->window) || dialogProbe.opening) { reply->set_value(-1); return; }
                ComPtr<ICoreWebView2Settings> settings; BOOL defaults = FALSE;
                checked(host->web->get_Settings(&settings)); checked(settings->get_AreDefaultScriptDialogsEnabled(&defaults));
                if (!defaults) { reply->set_value(-2); return; }
                dialogProbe = {};
                checked(host->web->GetDevToolsProtocolEventReceiver(L"Page.javascriptDialogOpening", &dialogProbe.opening));
                checked(host->web->GetDevToolsProtocolEventReceiver(L"Page.javascriptDialogClosed", &dialogProbe.closed));
                checked(dialogProbe.opening->add_DevToolsProtocolEventReceived(
                    Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                    [](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs* args) -> HRESULT {
                        LPWSTR json = nullptr;
                        try {
                            checked(args->get_ParameterObjectAsJson(&json));
                            dialogProbe.browserHandler = dialogScalar(json, L"hasBrowserHandler") == L"true";
                            const auto type = dialogScalar(json, L"type");
                            dialogProbe.kind = type == L"\"alert\"" ? 0 : type == L"\"confirm\"" ? 1 :
                                type == L"\"prompt\"" ? 2 : type == L"\"beforeunload\"" ? 3 : -1;
                            dialogProbe.openedAt = ++dialogProbe.sequence;
                        } catch (...) { dialogProbe.commandError = E_FAIL; }
                        CoTaskMemFree(json); return S_OK;
                    }).Get(), &dialogProbe.openingToken));
                checked(dialogProbe.closed->add_DevToolsProtocolEventReceived(
                    Callback<ICoreWebView2DevToolsProtocolEventReceivedEventHandler>(
                    [](ICoreWebView2*, ICoreWebView2DevToolsProtocolEventReceivedEventArgs*) -> HRESULT {
                        dialogProbe.closedAt = ++dialogProbe.sequence; return S_OK;
                    }).Get(), &dialogProbe.closedToken));
                const wchar_t* expressions[] = {
                    LR"json({"expression":"alert('SB01 neutral');fetch('/resumed')","userGesture":true})json",
                    LR"json({"expression":"confirm('SB01 neutral');fetch('/resumed')","userGesture":true})json",
                    LR"json({"expression":"prompt('SB01 neutral','');fetch('/resumed')","userGesture":true})json",
                    LR"json({"expression":"window.onbeforeunload=()=>true;location.href='/after'","userGesture":true})json"
                };
                ++host->pending;
                const HRESULT status = host->web->CallDevToolsProtocolMethod(L"Runtime.evaluate", expressions[kind],
                    Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                    [host](HRESULT status, LPCWSTR) -> HRESULT {
                        dialogProbe.commandError = status; ++dialogProbe.completed; host->finishPending(); return S_OK;
                    }).Get());
                if (FAILED(status)) { host->finishPending(); checked(status); }
                reply->set_value(0);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(10s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_dialog_escape(int kind, int wasDown, int repeats) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, kind, wasDown, repeats, reply] {
            try {
                if (host->stopping || !host->acceleratorHandler) { reply->set_value(-1); return; }
                auto args = Microsoft::WRL::Make<DialogEscapeArgs>(kind, wasDown, repeats);
                dialogProbe.keyAt = ++dialogProbe.sequence;
                checked(host->acceleratorHandler->Invoke(host->controller.Get(), args.Get()));
                BOOL handled = FALSE; checked(args->get_Handled(&handled)); reply->set_value(handled ? 1 : 0);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(10s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_dialog_state(unsigned char* output, int capacity) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            try {
                ComPtr<ICoreWebView2Settings> settings; BOOL defaults = FALSE;
                checked(host->web->get_Settings(&settings)); checked(settings->get_AreDefaultScriptDialogsEnabled(&defaults));
                reply->set_value("{\"active\":" + std::to_string(host->dialogActive) +
                    ",\"defaultDialogs\":" + std::to_string(defaults != FALSE) +
                    ",\"browserHandler\":" + std::to_string(dialogProbe.browserHandler) +
                    ",\"kind\":" + std::to_string(dialogProbe.kind) +
                    ",\"openedAt\":" + std::to_string(dialogProbe.openedAt) +
                    ",\"keyAt\":" + std::to_string(dialogProbe.keyAt) +
                    ",\"closedAt\":" + std::to_string(dialogProbe.closedAt) +
                    ",\"completed\":" + std::to_string(dialogProbe.completed) +
                    ",\"commandError\":" + std::to_string(dialogProbe.commandError) + "}");
            } catch (...) { reply->set_value("!state"); }
        })) return -2;
        return presentationReply(result, output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_dialog_dismiss() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            if (host->stopping || !host->web) { reply->set_value(-1); return; }
            ++host->pending;
            const auto status = host->web->CallDevToolsProtocolMethod(L"Page.handleJavaScriptDialog", L"{\"accept\":false}",
                Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                [host, reply](HRESULT status, LPCWSTR) -> HRESULT {
                    reply->set_value(SUCCEEDED(status) ? 0 : -4); host->finishPending(); return S_OK;
                }).Get());
            if (FAILED(status)) { host->finishPending(); reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(10s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_dialog_release() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [reply] {
            if (dialogProbe.opening) dialogProbe.opening->remove_DevToolsProtocolEventReceived(dialogProbe.openingToken);
            if (dialogProbe.closed) dialogProbe.closed->remove_DevToolsProtocolEventReceived(dialogProbe.closedToken);
            dialogProbe.opening.Reset(); dialogProbe.closed.Reset(); reply->set_value(0);
        })) return -2;
        if (result.wait_for(10s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
