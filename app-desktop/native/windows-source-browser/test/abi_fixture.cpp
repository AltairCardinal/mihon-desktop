// Test-only legacy/missing-export DLLs. Never included in application resources.
#ifdef MISSING_ABI
extern "C" __declspec(dllexport) int fixture_not_an_abi() noexcept { return 0; }
#elif defined(MISSING_RUNTIME) || defined(ABI4) || defined(ABI5) || defined(ABI6) || defined(ABI7)
// Complete exports distinguish an old version from a missing symbol. No engine/host is created.
static int openCalls = 0;
#ifdef ABI4
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 40064; }
#elif defined(ABI5)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 50064; }
#elif defined(ABI6)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 60064; }
#elif defined(ABI7)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 70064; }
#else
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 80064; }
#endif
extern "C" __declspec(dllexport) int sb_runtime(void*, int) noexcept { return -1; }
extern "C" __declspec(dllexport) unsigned long long sb_open(const wchar_t*, void*, int) noexcept { ++openCalls; return 0; }
extern "C" __declspec(dllexport) unsigned long long sb_open_context(const wchar_t*, void*, int, const wchar_t*, const wchar_t*, const wchar_t*, const wchar_t*) noexcept { ++openCalls; return 0; }
extern "C" __declspec(dllexport) int sb_call(unsigned long long, int, const wchar_t*, char*, int) noexcept { return -1; }
extern "C" __declspec(dllexport) int sb_cookie(unsigned long long, const wchar_t*, const wchar_t*, const wchar_t*, const wchar_t*, double, int, int, int) noexcept { return -1; }
extern "C" __declspec(dllexport) int sb_close(unsigned long long) noexcept { return 0; }
extern "C" __declspec(dllexport) int sb_attach(unsigned long long, void*) noexcept { return -1; }
extern "C" __declspec(dllexport) int sb_focus(unsigned long long, int) noexcept { return -1; }
extern "C" __declspec(dllexport) unsigned long long sb_focus_intent(unsigned long long, void*, int) noexcept { return 0; }
extern "C" __declspec(dllexport) int sb_focus_with_intent(unsigned long long, void*, unsigned long long, int) noexcept { return -1; }
extern "C" __declspec(dllexport) int fixture_open_calls() noexcept { return openCalls; }
#elif defined(CURRENT_ABI)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 80064; }
#elif defined(ABI3)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 30064; }
#elif defined(OLD_ABI)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 20064; }
#else
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 10064; }
#endif
