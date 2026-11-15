// Test-only observer: production HWND events call a proxy which delegates to the actual engine COM controller.
// Never uses ShowWindow, SetForegroundWindow, SendInput, or a fake MoveFocus result.
class FocusControllerObserver final : public Microsoft::WRL::RuntimeClass<
    Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>, ICoreWebView2Controller> {
    ComPtr<ICoreWebView2Controller> actual;
public:
    unsigned calls = 0;
    unsigned parentWrites = 0;
    int reason = -1;
    HRESULT moveResult = E_PENDING;
    explicit FocusControllerObserver(ICoreWebView2Controller* controller) : actual(controller) {}
    HRESULT STDMETHODCALLTYPE get_IsVisible(BOOL* value) override { return actual->get_IsVisible(value); }
    HRESULT STDMETHODCALLTYPE put_IsVisible(BOOL value) override { return actual->put_IsVisible(value); }
    HRESULT STDMETHODCALLTYPE get_Bounds(RECT* value) override { return actual->get_Bounds(value); }
    HRESULT STDMETHODCALLTYPE put_Bounds(RECT value) override { return actual->put_Bounds(value); }
    HRESULT STDMETHODCALLTYPE get_ZoomFactor(double* value) override { return actual->get_ZoomFactor(value); }
    HRESULT STDMETHODCALLTYPE put_ZoomFactor(double value) override { return actual->put_ZoomFactor(value); }
    HRESULT STDMETHODCALLTYPE add_ZoomFactorChanged(ICoreWebView2ZoomFactorChangedEventHandler* handler, EventRegistrationToken* token) override { return actual->add_ZoomFactorChanged(handler, token); }
    HRESULT STDMETHODCALLTYPE remove_ZoomFactorChanged(EventRegistrationToken token) override { return actual->remove_ZoomFactorChanged(token); }
    HRESULT STDMETHODCALLTYPE SetBoundsAndZoomFactor(RECT bounds, double zoom) override { return actual->SetBoundsAndZoomFactor(bounds, zoom); }
    HRESULT STDMETHODCALLTYPE MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON value) override {
        ++calls; reason = static_cast<int>(value); moveResult = actual->MoveFocus(value); return moveResult;
    }
    HRESULT STDMETHODCALLTYPE add_MoveFocusRequested(ICoreWebView2MoveFocusRequestedEventHandler* handler, EventRegistrationToken* token) override { return actual->add_MoveFocusRequested(handler, token); }
    HRESULT STDMETHODCALLTYPE remove_MoveFocusRequested(EventRegistrationToken token) override { return actual->remove_MoveFocusRequested(token); }
    HRESULT STDMETHODCALLTYPE add_GotFocus(ICoreWebView2FocusChangedEventHandler* handler, EventRegistrationToken* token) override { return actual->add_GotFocus(handler, token); }
    HRESULT STDMETHODCALLTYPE remove_GotFocus(EventRegistrationToken token) override { return actual->remove_GotFocus(token); }
    HRESULT STDMETHODCALLTYPE add_LostFocus(ICoreWebView2FocusChangedEventHandler* handler, EventRegistrationToken* token) override { return actual->add_LostFocus(handler, token); }
    HRESULT STDMETHODCALLTYPE remove_LostFocus(EventRegistrationToken token) override { return actual->remove_LostFocus(token); }
    HRESULT STDMETHODCALLTYPE add_AcceleratorKeyPressed(ICoreWebView2AcceleratorKeyPressedEventHandler* handler, EventRegistrationToken* token) override { return actual->add_AcceleratorKeyPressed(handler, token); }
    HRESULT STDMETHODCALLTYPE remove_AcceleratorKeyPressed(EventRegistrationToken token) override { return actual->remove_AcceleratorKeyPressed(token); }
    HRESULT STDMETHODCALLTYPE get_ParentWindow(HWND* value) override { return actual->get_ParentWindow(value); }
    HRESULT STDMETHODCALLTYPE put_ParentWindow(HWND value) override { ++parentWrites; return actual->put_ParentWindow(value); }
    HRESULT STDMETHODCALLTYPE NotifyParentWindowPositionChanged() override { return actual->NotifyParentWindowPositionChanged(); }
    HRESULT STDMETHODCALLTYPE Close() override { return actual->Close(); }
    HRESULT STDMETHODCALLTYPE get_CoreWebView2(ICoreWebView2** value) override { return actual->get_CoreWebView2(value); }
};

struct FocusProbeRestore {
    std::shared_ptr<Host> host;
    ComPtr<ICoreWebView2Controller> controller;
    bool stopping;
    bool returnRequested;
    BYTE keyboard[256]{};
    bool saved = false;
    explicit FocusProbeRestore(std::shared_ptr<Host> value) : host(value), controller(value->controller), stopping(value->stopping), returnRequested(value->returnRequested) {
        saved = GetKeyboardState(keyboard) != 0;
    }
    ~FocusProbeRestore() {
        host->controller = controller; host->stopping = stopping; host->returnRequested = returnRequested;
        if (saved) SetKeyboardState(keyboard);
    }
};

extern "C" __declspec(dllexport) int sb_test_focus_dispatch(int kind, unsigned char* output, int capacity) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, reply, kind] {
            try {
                if (!host->controller || host->stopping || IsWindowVisible(host->window)) { reply->set_value("!state"); return; }
                FocusProbeRestore restore(host);
                if (!restore.saved) { reply->set_value("!keyboard"); return; }
                BYTE keyboard[256]; memcpy(keyboard, restore.keyboard, sizeof(keyboard));
                keyboard[VK_SHIFT] = kind == 2 ? 0x80 : 0;
                if (!SetKeyboardState(keyboard)) { reply->set_value("!keyboard"); return; }
                auto observer = Microsoft::WRL::Make<FocusControllerObserver>(host->controller.Get());
                if (!observer) { reply->set_value("!observer"); return; }
                // Only this STA's input queue is affected; no activation or visible focus is asserted.
                SetFocus(nullptr);
                host->controller = observer;
                if (kind == 3 || kind == 6) host->stopping = true;
                if (kind == 5) host->controller.Reset();
                const UINT message = kind == 7 ? WM_CLOSE : ((kind == 0 || kind == 3 || kind == 5) ? WM_SETFOCUS : WM_KEYDOWN);
                if (kind == 6) observer->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
                else SendMessageW(host->window, message, message == WM_SETFOCUS ? 0 : (kind == 4 ? 'A' : VK_TAB), 0);
                reply->set_value("{\"calls\":" + std::to_string(observer->calls) + ",\"reason\":" + std::to_string(observer->reason) +
                    ",\"moveResult\":" + std::to_string(observer->moveResult) + ",\"windowVisible\":" + std::to_string(IsWindowVisible(host->window)) +
                    ",\"returnRequested\":" + std::to_string(host->returnRequested) + "}");
            } catch (...) { reply->set_value("!probe"); }
        })) return -2;
        return presentationReply(result, output, capacity);
    } catch (...) { return -6; }
}
