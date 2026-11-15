// Test-only standard Alt+Left args delivered to the actual registered production handler.
class HistoryAltLeftArgs final : public Microsoft::WRL::RuntimeClass<
    Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>, ICoreWebView2AcceleratorKeyPressedEventArgs> {
    bool repeated;
    BOOL handled = FALSE;
public:
    explicit HistoryAltLeftArgs(bool value) : repeated(value) {}
    HRESULT STDMETHODCALLTYPE get_KeyEventKind(COREWEBVIEW2_KEY_EVENT_KIND* value) override {
        *value = COREWEBVIEW2_KEY_EVENT_KIND_SYSTEM_KEY_DOWN; return S_OK;
    }
    HRESULT STDMETHODCALLTYPE get_VirtualKey(UINT* value) override { *value = VK_LEFT; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_KeyEventLParam(INT* value) override {
        *value = (1 << 29) | (repeated ? (1 << 30) : 0) | 1; return S_OK;
    }
    HRESULT STDMETHODCALLTYPE get_PhysicalKeyStatus(COREWEBVIEW2_PHYSICAL_KEY_STATUS* value) override {
        *value = {}; value->WasKeyDown = repeated; value->RepeatCount = 1; return S_OK;
    }
    HRESULT STDMETHODCALLTYPE get_Handled(BOOL* value) override { *value = handled; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_Handled(BOOL value) override { handled = value; return S_OK; }
};
struct HistoryKeyboardState {
    BYTE original[256]{};
    explicit HistoryKeyboardState(bool control) {
        if (!GetKeyboardState(original)) throw std::runtime_error("Test keyboard state unavailable");
        BYTE replacement[256]; CopyMemory(replacement, original, sizeof(replacement));
        for (const auto key : {VK_CONTROL, VK_LCONTROL, VK_RCONTROL, VK_SHIFT, VK_LSHIFT, VK_RSHIFT, VK_LWIN, VK_RWIN})
            replacement[key] = 0;
        if (control) replacement[VK_CONTROL] = 0x80;
        if (!SetKeyboardState(replacement)) throw std::runtime_error("Test keyboard state unavailable");
    }
    ~HistoryKeyboardState() { SetKeyboardState(original); }
};
static int historyAltLeft(int repeated, bool control) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, repeated, control, reply] {
            try {
                if (!host->controller || !host->acceleratorHandler || host->stopping) { reply->set_value(-1); return; }
                // Only this test STA's state changes; no desktop input or foreground activation.
                HistoryKeyboardState keyboard(control);
                auto args = Microsoft::WRL::Make<HistoryAltLeftArgs>(repeated != 0);
                checked(host->acceleratorHandler->Invoke(host->controller.Get(), args.Get()));
                BOOL handled = FALSE; checked(args->get_Handled(&handled)); reply->set_value(handled ? 1 : 0);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
extern "C" __declspec(dllexport) int sb_test_history_alt_left(int repeated) noexcept {
    return historyAltLeft(repeated, false);
}
extern "C" __declspec(dllexport) int sb_test_history_ctrl_alt_left() noexcept {
    return historyAltLeft(0, true);
}

extern "C" __declspec(dllexport) int sb_test_history_push_state() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            if (!host->web || host->stopping) { reply->set_value(-1); return; }
            ++host->pending;
            const HRESULT hr = host->web->CallDevToolsProtocolMethod(L"Runtime.evaluate",
                LR"json({"expression":"history.pushState({},'', '#step');fetch('/seen/fragment');addEventListener('popstate',()=>fetch('/seen/fragment-pop'))","userGesture":true})json",
                Callback<ICoreWebView2CallDevToolsProtocolMethodCompletedHandler>(
                    [host, reply](HRESULT hr, LPCWSTR) -> HRESULT {
                        reply->set_value(SUCCEEDED(hr) ? 0 : -4); host->finishPending(); return S_OK;
                    }).Get());
            if (FAILED(hr)) { host->finishPending(); reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_history_can_go_back() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            BOOL available = FALSE;
            if (!host->web || FAILED(host->web->get_CanGoBack(&available))) { reply->set_value(-4); return; }
            reply->set_value(available ? 1 : 0);
        })) return -2;
        if (result.wait_for(5s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}
