// Included only by the combined test DLL. Dispatches standard COM event arguments
// to the actual production handler registered on the real controller. This checks
// handler wiring/ownership; it does not manufacture an engine keyboard event.
static ComPtr<ICoreWebView2Controller> attachmentActual;
static ComPtr<FocusControllerObserver> attachmentObserver;

extern "C" __declspec(dllexport) int sb_test_attachment_observer(int install) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, install, reply] {
            try {
            if (host->stopping || !host->controller) { reply->set_value(-1); return; }
            if (install) {
                if (attachmentObserver) { reply->set_value(-2); return; }
                attachmentActual = host->controller;
                attachmentObserver = Microsoft::WRL::Make<FocusControllerObserver>(attachmentActual.Get());
                if (!attachmentObserver) { attachmentActual.Reset(); reply->set_value(-6); return; }
                host->controller = attachmentObserver;
                reply->set_value(0);
            } else {
                if (!attachmentObserver) { reply->set_value(-3); return; }
                const auto calls = attachmentObserver->calls + attachmentObserver->parentWrites;
                host->controller = attachmentActual;
                attachmentObserver.Reset(); attachmentActual.Reset();
                reply->set_value(static_cast<int>(calls));
            }
            } catch (...) { reply->set_value(-6); }
        })) return -4;
        if (result.wait_for(10s) != std::future_status::ready) return -5;
        return result.get();
    } catch (...) { return -6; }
}

class AttachmentExitArgs final : public Microsoft::WRL::RuntimeClass<
    Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>, ICoreWebView2MoveFocusRequestedEventArgs> {
    COREWEBVIEW2_MOVE_FOCUS_REASON reason;
    BOOL handled = FALSE;
public:
    explicit AttachmentExitArgs(int value) : reason(static_cast<COREWEBVIEW2_MOVE_FOCUS_REASON>(value)) {}
    HRESULT STDMETHODCALLTYPE get_Reason(COREWEBVIEW2_MOVE_FOCUS_REASON* value) override { *value = reason; return S_OK; }
    HRESULT STDMETHODCALLTYPE get_Handled(BOOL* value) override { *value = handled; return S_OK; }
    HRESULT STDMETHODCALLTYPE put_Handled(BOOL value) override { handled = value; return S_OK; }
};

extern "C" __declspec(dllexport) int sb_test_attachment_exit(int reason) noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reason, reply] {
            try {
                if (!host->controller || !host->focusExitHandler || host->stopping) { reply->set_value(-1); return; }
                auto args = Microsoft::WRL::Make<AttachmentExitArgs>(reason);
                checked(host->focusExitHandler->Invoke(host->controller.Get(), args.Get()));
                BOOL handled = FALSE; checked(args->get_Handled(&handled)); reply->set_value(handled ? 1 : 0);
            } catch (...) { reply->set_value(-4); }
        })) return -2;
        if (result.wait_for(10s) != std::future_status::ready) return -3;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_attachment_resize_anchor() noexcept {
    try {
        auto host = onlyTestHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            if (host->stopping || IsWindowVisible(host->window)) { reply->set_value(-1); return; }
            // A real resize dispatches the unchanged production WM_SIZE path.
            reply->set_value(SetWindowPos(host->window, nullptr, 0, 0, 880, 640,
                SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE) ? 0 : -2);
        })) return -3;
        if (result.wait_for(10s) != std::future_status::ready) return -4;
        return result.get();
    } catch (...) { return -6; }
}
