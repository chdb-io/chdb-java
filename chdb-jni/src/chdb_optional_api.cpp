#include "chdb_optional_api.h"

#ifdef _WIN32
#    define WIN32_LEAN_AND_MEAN
#    include <windows.h>
#else
#    include <dlfcn.h>
#endif

namespace chdb_jni
{

namespace
{

template <typename Fn>
Fn resolve(const char * name)
{
#ifdef _WIN32
    // No RTLD_DEFAULT on Windows, but the module the shim is linked to is always loaded.
    // The cast goes through void * because GCC warns about casting between function types.
    const HMODULE engine = GetModuleHandleW(L"libchdb.dll");
    return reinterpret_cast<Fn>(reinterpret_cast<void *>(GetProcAddress(engine, name)));
#else
    // RTLD_DEFAULT searches everything already loaded, which includes libchdb: the Java
    // loader System.load()-s it before the shim, so its symbols are global by the time
    // anything here runs.
    return reinterpret_cast<Fn>(dlsym(RTLD_DEFAULT, name));
#endif
}

OptionalApi resolveAll()
{
    OptionalApi api;
    api.classify_query_n = resolve<decltype(OptionalApi::classify_query_n)>("chdb_classify_query_n");
    api.shutdown = resolve<decltype(OptionalApi::shutdown)>("chdb_shutdown");
    api.create_scalar_function
        = resolve<decltype(OptionalApi::create_scalar_function)>("chdb_create_scalar_function");
    api.drop_scalar_function = resolve<decltype(OptionalApi::drop_scalar_function)>("chdb_drop_scalar_function");
    return api;
}

}  // namespace

const OptionalApi & optionalApi()
{
    // Function-local static: the C++11 guarantee makes initialization thread-safe without
    // a lock of our own, and it happens on first use rather than at library load, so
    // resolution cannot race libchdb still being loaded.
    static const OptionalApi api = resolveAll();
    return api;
}

}  // namespace chdb_jni
