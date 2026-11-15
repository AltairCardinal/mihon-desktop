// Test-only queue barrier. The real production focus request stays queued until
// the caller has revoked its ticket. This never activates or focuses a window.
static std::mutex intentBarrierMutex;
static std::shared_ptr<std::promise<void>> intentBarrierRelease;

extern "C" __declspec(dllexport) unsigned long long sb_test_focus_intent_host() noexcept {
    std::lock_guard<std::mutex> lock(registryMutex);
    return registry.size() == 1 ? registry.begin()->first : 0;
}
extern "C" __declspec(dllexport) int sb_test_focus_intent_pause(int pause) noexcept {
    try {
        if (!pause) {
            std::shared_ptr<std::promise<void>> release;
            { std::lock_guard<std::mutex> lock(intentBarrierMutex); release = std::move(intentBarrierRelease); }
            if (!release) return -1;
            release->set_value(); return 0;
        }
        auto host = onlyTestHost(); if (!host) return -1;
        auto entered = std::make_shared<std::promise<void>>(); auto started = entered->get_future();
        auto release = std::make_shared<std::promise<void>>(); auto resume = release->get_future().share();
        { std::lock_guard<std::mutex> lock(intentBarrierMutex);
          if (intentBarrierRelease) return -2;
          intentBarrierRelease = release; }
        if (!post(host, [entered, resume] { entered->set_value(); resume.wait_for(10s); })) {
            std::lock_guard<std::mutex> lock(intentBarrierMutex); intentBarrierRelease.reset(); return -3;
        }
        return started.wait_for(5s) == std::future_status::ready ? 0 : -4;
    } catch (...) { return -6; }
}
extern "C" __declspec(dllexport) int sb_test_focus_intent_pending() noexcept {
    auto host = onlyTestHost(); if (!host) return -1;
    std::lock_guard<std::mutex> lock(host->queueMutex);
    return static_cast<int>(host->queue.size());
}
