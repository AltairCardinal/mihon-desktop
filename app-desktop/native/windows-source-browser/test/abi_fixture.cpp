// Test-only legacy/missing-export DLLs. Never included in application resources.
#ifdef MISSING_ABI
extern "C" __declspec(dllexport) int fixture_not_an_abi() noexcept { return 0; }
#elif defined(CURRENT_ABI)
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 20064; }
#else
extern "C" __declspec(dllexport) int sb_abi() noexcept { return 10064; }
#endif
