// Included only by browser_fixture.cpp after the production translation unit.
// No window activation, input, or screen capture. The explicit visibility probe never shows the parent HWND.
static std::shared_ptr<Host> presentationHost() {
    std::lock_guard<std::mutex> lock(registryMutex);
    return registry.size() == 1 ? registry.begin()->second : nullptr;
}

static std::string presentationObjectName(HANDLE object) {
    wchar_t name[256]{}; DWORD size = 0;
    if (!object || !GetUserObjectInformationW(object, UOI_NAME, name, sizeof(name), &size)) return {};
    return utf8(name);
}

static int presentationReply(std::future<std::string>& result, unsigned char* output, int capacity) {
    if (result.wait_for(30s) != std::future_status::ready) return -3;
    const auto value = result.get();
    if (value.empty() || value[0] == '!') return -4;
    if (capacity < 0 || value.size() > static_cast<size_t>(capacity)) return -5;
    memcpy(output, value.data(), value.size());
    return static_cast<int>(value.size());
}

extern "C" __declspec(dllexport) int sb_test_presentation_metadata(unsigned char* output, int capacity) noexcept {
    try {
        auto host = presentationHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            try {
                if (host->stopping || !host->controller) { reply->set_value("!closed"); return; }
                BOOL controllerVisible = FALSE; RECT bounds{}, client{}, window{}; double zoom = 0;
                HWND parent = nullptr; DWORD pid = 0;
                checked(host->controller->get_IsVisible(&controllerVisible));
                checked(host->controller->get_Bounds(&bounds)); checked(host->controller->get_ZoomFactor(&zoom));
                checked(host->controller->get_ParentWindow(&parent));
                if (!GetClientRect(host->window, &client) || !GetWindowRect(host->window, &window)) {
                    reply->set_value("!window"); return;
                }
                const DWORD thread = GetWindowThreadProcessId(host->window, &pid);
                HDESK inputDesktop = OpenInputDesktop(0, FALSE, DESKTOP_READOBJECTS);
                const DWORD inputDesktopError = inputDesktop ? 0 : GetLastError();
                const auto inputDesktopName = presentationObjectName(inputDesktop);
                if (inputDesktop) CloseDesktop(inputDesktop);
                DWORD foregroundPid = 0, session = 0;
                GetWindowThreadProcessId(GetForegroundWindow(), &foregroundPid);
                ProcessIdToSessionId(GetCurrentProcessId(), &session);
                DWORD affinity = 0;
                const BOOL affinityKnown = GetWindowDisplayAffinity(host->window, &affinity);
                ComPtr<ICoreWebView2Controller3> controller3;
                double rasterization = 0; BOOL autoScale = FALSE;
                if (SUCCEEDED(host->controller.As(&controller3))) {
                    checked(controller3->get_RasterizationScale(&rasterization));
                    checked(controller3->get_ShouldDetectMonitorScaleChanges(&autoScale));
                }
                auto number = [](auto value) { return std::to_string(value); };
                const auto hwnd = reinterpret_cast<UINT_PTR>(host->window);
                reply->set_value("{\"controllerVisible\":" + number(controllerVisible) +
                    ",\"windowVisible\":" + number(IsWindowVisible(host->window)) +
                    ",\"iconic\":" + number(IsIconic(host->window)) +
                    ",\"style\":" + number(static_cast<UINT_PTR>(GetWindowLongPtrW(host->window, GWL_STYLE))) +
                    ",\"extendedStyle\":" + number(static_cast<UINT_PTR>(GetWindowLongPtrW(host->window, GWL_EXSTYLE))) +
                    ",\"hwnd\":" + number(hwnd) + ",\"parentMatches\":" + number(parent == host->window) +
                    ",\"owner\":" + number(reinterpret_cast<UINT_PTR>(GetWindow(host->window, GW_OWNER))) +
                    ",\"pid\":" + number(pid) + ",\"thread\":" + number(thread) +
                    ",\"session\":" + number(session) + ",\"foregroundPid\":" + number(foregroundPid) +
                    ",\"threadFocus\":" + number(reinterpret_cast<UINT_PTR>(GetFocus())) +
                    ",\"windowStation\":" + quote(presentationObjectName(GetProcessWindowStation())) +
                    ",\"threadDesktop\":" + quote(presentationObjectName(GetThreadDesktop(thread))) +
                    ",\"inputDesktop\":" + quote(inputDesktopName) + ",\"inputDesktopError\":" + number(inputDesktopError) +
                    ",\"clientWidth\":" + number(client.right - client.left) +
                    ",\"clientHeight\":" + number(client.bottom - client.top) +
                    ",\"windowWidth\":" + number(window.right - window.left) +
                    ",\"windowHeight\":" + number(window.bottom - window.top) +
                    ",\"boundsWidth\":" + number(bounds.right - bounds.left) +
                    ",\"boundsHeight\":" + number(bounds.bottom - bounds.top) +
                    ",\"dpi\":" + number(GetDpiForWindow(host->window)) +
                    ",\"dpiAwareness\":" + number(GetAwarenessFromDpiAwarenessContext(GetWindowDpiAwarenessContext(host->window))) +
                    ",\"zoom\":" + number(zoom) + ",\"rasterization\":" + number(rasterization) +
                    ",\"autoScale\":" + number(autoScale) + ",\"affinityKnown\":" + number(affinityKnown) +
                    ",\"affinity\":" + number(affinity) + "}");
            } catch (...) { reply->set_value("!metadata"); }
        })) return -2;
        return presentationReply(result, output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_presentation_preview(unsigned char* output, int capacity) noexcept {
    try {
        auto host = presentationHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<std::string>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            try {
                if (host->stopping || !host->web) { reply->set_value("!closed"); return; }
                ComPtr<IStream> stream; checked(CreateStreamOnHGlobal(nullptr, TRUE, &stream));
                auto callback = Callback<ICoreWebView2CapturePreviewCompletedHandler>(
                    [host, reply, stream](HRESULT status) -> HRESULT {
                        try {
                            checked(status); STATSTG stat{}; checked(stream->Stat(&stat, STATFLAG_NONAME));
                            if (!stat.cbSize.QuadPart || stat.cbSize.QuadPart > 8 * 1024 * 1024) throw std::runtime_error("Preview size limit");
                            LARGE_INTEGER start{}; checked(stream->Seek(start, STREAM_SEEK_SET, nullptr));
                            std::string png(static_cast<size_t>(stat.cbSize.QuadPart), '\0'); ULONG read = 0;
                            checked(stream->Read(png.data(), static_cast<ULONG>(png.size()), &read));
                            if (read != png.size()) throw std::runtime_error("Incomplete preview");
                            reply->set_value(std::move(png));
                        } catch (...) { reply->set_value("!preview"); }
                        host->finishPending(); return S_OK;
                    });
                ++host->pending;
                HRESULT status = host->web->CapturePreview(COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_PNG, stream.Get(), callback.Get());
                if (FAILED(status)) { host->finishPending(); reply->set_value("!preview"); }
            } catch (...) { reply->set_value("!preview"); }
        })) return -2;
        return presentationReply(result, output, capacity);
    } catch (...) { return -6; }
}

extern "C" __declspec(dllexport) int sb_test_presentation_enable_controller() noexcept {
    try {
        auto host = presentationHost(); if (!host) return -1;
        auto reply = std::make_shared<std::promise<int>>(); auto result = reply->get_future();
        if (!post(host, [host, reply] {
            if (host->stopping || !host->controller || IsWindowVisible(host->window)) { reply->set_value(-2); return; }
            const HRESULT status = host->controller->put_IsVisible(TRUE);
            reply->set_value(SUCCEEDED(status) && !IsWindowVisible(host->window) ? 0 : -3);
        })) return -4;
        if (result.wait_for(30s) != std::future_status::ready) return -5;
        return result.get();
    } catch (...) { return -6; }
}
