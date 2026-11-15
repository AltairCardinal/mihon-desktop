// Included by browser_fixture.cpp after the actual production bridge.
// Hidden AWT peer experiment only: no synthetic Win32 parent, activation, or input.
static std::shared_ptr<Host> hostShapeHost() {
    std::lock_guard<std::mutex> lock(registryMutex);
    return registry.size() == 1 ? registry.begin()->second : nullptr;
}

static int hostShapeSync(const std::shared_ptr<Host>& host) {
    HWND parent = nullptr; RECT client{};
    if (host->stopping || !host->controller) return -1;
    checked(host->controller->get_ParentWindow(&parent));
    if (!IsWindow(parent) || !GetClientRect(parent, &client)) return -2;
    checked(host->controller->put_Bounds(client));
    checked(host->controller->NotifyParentWindowPositionChanged());
    return 0;
}

extern "C" __declspec(dllexport) int sb_test_host_shape_attach(void* canvas) noexcept {
    try {
        auto host = hostShapeHost(); const auto parent = static_cast<HWND>(canvas);
        DWORD pid = 0; GetWindowThreadProcessId(parent, &pid);
        // The caller must supply an existing, hidden, in-process AWT Canvas peer.
        // Its provenance is asserted by the JVM fixture, not guessed from its title.
        if (!host || !IsWindow(parent) || pid != GetCurrentProcessId() || IsWindowVisible(parent)) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, parent, reply] {
            try {
                if (host->stopping || !host->controller) { reply->set_value(-2); return; }
                const HRESULT status = host->controller->put_ParentWindow(parent);
                if (FAILED(status)) { reply->set_value(static_cast<int>(status)); return; }
                reply->set_value(hostShapeSync(host));
            } catch (...) { reply->set_value(-3); }
        })) return -4;
        if (result.wait_for(10s) != std::future_status::ready) return -5;
        return result.get();
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_host_shape_sync() noexcept {
    try {
        auto host = hostShapeHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            try { reply->set_value(hostShapeSync(host)); }
            catch (...) { reply->set_value(-2); }
        })) return -3;
        if (result.wait_for(10s) != std::future_status::ready) return -4;
        return result.get();
    } catch (...) { return -5; }
}

extern "C" __declspec(dllexport) int sb_test_host_shape_resize_owned(int width, int height) noexcept {
    try {
        auto host = hostShapeHost();
        if (!host || width < 1 || height < 1 || width > 4096 || height > 4096) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, width, height, reply] {
            try {
                HWND parent = nullptr; checked(host->controller->get_ParentWindow(&parent));
                if (parent != host->window || IsWindowVisible(host->window)) { reply->set_value(-2); return; }
                RECT rectangle{0, 0, width, height};
                if (!AdjustWindowRectExForDpi(&rectangle, static_cast<DWORD>(GetWindowLongPtrW(parent, GWL_STYLE)),
                    FALSE, static_cast<DWORD>(GetWindowLongPtrW(parent, GWL_EXSTYLE)), GetDpiForWindow(parent)) ||
                    !SetWindowPos(parent, nullptr, 0, 0, rectangle.right - rectangle.left, rectangle.bottom - rectangle.top,
                        SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE)) { reply->set_value(-3); return; }
                // SetWindowPos synchronously dispatches WM_SIZE to the production WndProc.
                // Do not repair its bounds here: the owned test must exercise that wiring.
                reply->set_value(0);
            } catch (...) { reply->set_value(-4); }
        })) return -5;
        if (result.wait_for(10s) != std::future_status::ready) return -6;
        return result.get();
    } catch (...) { return -7; }
}

extern "C" __declspec(dllexport) int sb_test_host_shape_metadata(unsigned char* output, int capacity) noexcept {
    try {
        auto host = hostShapeHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            try {
                if (host->stopping || !host->controller) { reply->set_value("!closed"); return; }
                HWND parent = nullptr; RECT client{}, bounds{}; BOOL visible = FALSE;
                checked(host->controller->get_ParentWindow(&parent));
                checked(host->controller->get_Bounds(&bounds));
                checked(host->controller->get_IsVisible(&visible));
                if (!IsWindow(parent) || !GetClientRect(parent, &client)) { reply->set_value("!parent"); return; }
                DWORD pid = 0; const auto parentThread = GetWindowThreadProcessId(parent, &pid);
                ComPtr<ICoreWebView2Controller3> controller3; double rasterization = 0; double zoom = 0;
                checked(host->controller->get_ZoomFactor(&zoom));
                if (SUCCEEDED(host->controller.As(&controller3))) checked(controller3->get_RasterizationScale(&rasterization));
                auto number = [](auto value) { return std::to_string(value); };
                reply->set_value("{\"parent\":" + number(reinterpret_cast<UINT_PTR>(parent)) +
                    ",\"window\":" + number(reinterpret_cast<UINT_PTR>(host->window)) +
                    ",\"owner\":" + number(reinterpret_cast<UINT_PTR>(GetWindow(host->window, GW_OWNER))) +
                    ",\"parentThread\":" + number(parentThread) + ",\"staThread\":" + number(host->threadId.load()) +
                    ",\"pid\":" + number(pid) + ",\"parentVisible\":" + number(IsWindowVisible(parent)) +
                    ",\"windowVisible\":" + number(IsWindowVisible(host->window)) +
                    ",\"controllerVisible\":" + number(visible) +
                    ",\"clientWidth\":" + number(client.right - client.left) +
                    ",\"clientHeight\":" + number(client.bottom - client.top) +
                    ",\"boundsLeft\":" + number(bounds.left) + ",\"boundsTop\":" + number(bounds.top) +
                    ",\"boundsWidth\":" + number(bounds.right - bounds.left) +
                    ",\"boundsHeight\":" + number(bounds.bottom - bounds.top) +
                    ",\"dpi\":" + number(GetDpiForWindow(parent)) +
                    ",\"dpiAwareness\":" + number(GetAwarenessFromDpiAwarenessContext(GetWindowDpiAwarenessContext(parent))) +
                    ",\"rasterization\":" + number(rasterization) + ",\"zoom\":" + number(zoom) + "}");
            } catch (...) { reply->set_value("!metadata"); }
        })) return -2;
        return presentationReply(result, output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_host_shape_is_window(void* window) noexcept {
    return IsWindow(static_cast<HWND>(window)) ? 1 : 0;
}
