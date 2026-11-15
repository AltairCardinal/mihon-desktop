// Test-only: the actual bridge/engine initializes normally, then its STA reports
// a controlled mandatory-initialization error before returning to the real JVM factory.
// This proves error handling, not that WebView2 naturally rejected registration.
#define sb_open sb_fixture_real_open
#include "../source_browser.cpp"
#undef sb_open
static int initializationInjections = 0;
static int initializationReadyAfterError = -1;

extern "C" __declspec(dllexport) unsigned long long sb_open(const wchar_t* profile, void* owner, int visible) noexcept {
    const auto id = sb_fixture_real_open(profile, owner, visible);
    try {
        auto host = findHost(id); if (!host) return id;
        const auto deadline = std::chrono::steady_clock::now() + 20s;
        char state[4096]{};
        while (std::chrono::steady_clock::now() < deadline) {
            const auto size = sb_call(id, 3, L"", state, sizeof(state));
            if (size > 0 && std::string(state).find("\"ready\":true") != std::string::npos) {
                auto reply = std::make_shared<std::promise<void>>(); auto result = reply->get_future();
                if (!post(host, [host, reply] {
                    host->error = E_FAIL; ++initializationInjections; reply->set_value();
                }) || result.wait_for(10s) != std::future_status::ready) return id;
                if (sb_call(id, 3, L"", state, sizeof(state)) > 0) {
                    initializationReadyAfterError = std::string(state).find("\"ready\":true") != std::string::npos ? 1 : 0;
                }
                return id;
            }
            std::this_thread::sleep_for(10ms);
        }
    } catch (...) { }
    return id;
}
extern "C" __declspec(dllexport) int fixture_initialization_injections() noexcept { return initializationInjections; }
extern "C" __declspec(dllexport) int fixture_ready_after_error() noexcept { return initializationReadyAfterError; }
