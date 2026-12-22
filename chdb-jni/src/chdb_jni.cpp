// JNI shim between org.chdb.internal.ChdbNative and the chDB stable C ABI.
//
// Responsibilities, per work plan section 3.1:
//   - own every native handle and reject invalid or closed ones (chdb_jni_handles.h)
//   - convert every C++ exception and every engine error into a Java exception, so that
//     nothing unwinds across the JNI boundary
//   - keep the host JVM's signal dispositions intact (chdb_jni_signals.h)
//   - hand Java the bytes of one result chunk, copied out before the engine's buffer goes
//   - run Java scalar functions on the engine's threads, and keep Java exceptions out of them
//
// It deliberately holds no query logic. Deciding what a statement is, mapping types and
// enforcing JDBC semantics all happen in Java, where they are testable without a build.

#include <jni.h>
#ifdef _WIN32
#    define WIN32_LEAN_AND_MEAN
#    define NOMINMAX
#    include <windows.h>
#else
#    include <pthread.h>
#endif

#include <atomic>
#include <cstring>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include "arrow_c_abi.h"
#include "chdb_jni_functions.h"
#include "chdb_jni_handles.h"
#include "chdb_jni_signals.h"
#include "chdb_optional_api.h"

extern "C" {
#include "chdb.h"
}

#ifdef CHDB_JNI_HAVE_GENERATED_HEADER
// javac -h output for org.chdb.internal.ChdbNative. Including it makes the compiler check
// every entry point below against the Java declaration it implements, so a signature that
// drifts is a build error here rather than an UnsatisfiedLinkError in a user's JVM.
#include "org_chdb_internal_ChdbNative.h"
#endif

using namespace chdb_jni;

namespace
{

constexpr const char * kNativeExceptionClass = "org/chdb/internal/ChdbNativeException";

// ---------------------------------------------------------------------- throwing

// Queues a Java exception. The caller must return to Java immediately afterwards; JNI
// calls made while an exception is pending are undefined for most functions.
void throwNative(JNIEnv * env, const std::string & message)
{
    if (env->ExceptionCheck())
        return;  // An earlier failure already queued something more specific.
    jclass clazz = env->FindClass(kNativeExceptionClass);
    if (clazz == nullptr)
        return;  // FindClass queued NoClassDefFoundError, which is the honest report here.
    env->ThrowNew(clazz, message.c_str());
    env->DeleteLocalRef(clazz);
}

void throwOutOfMemory(JNIEnv * env, const char * what)
{
    if (env->ExceptionCheck())
        return;
    jclass clazz = env->FindClass("java/lang/OutOfMemoryError");
    if (clazz == nullptr)
        return;
    env->ThrowNew(clazz, what);
    env->DeleteLocalRef(clazz);
}

// ---------------------------------------------------------------------- inside a scalar function

// Whether this thread is running a scalar function's Java code. chdb.h forbids calling into chDB
// from the callback, and the call would deadlock rather than fail: chDB can run the callback on the
// very thread that issued the query, which holds that connection's mutex for as long as the query
// runs, and on any other thread the call would wait for a query that is waiting for the callback.
// So every entry point that reaches the engine refuses first.
thread_local bool t_inside_scalar_function = false;

bool refuseInsideScalarFunction(JNIEnv * env)
{
    if (!t_inside_scalar_function)
        return false;
    throwNative(env, "chDB cannot be called from inside a scalar function: the function runs in the middle of"
                     " a query, and the call would wait for that query to finish. Work out what the function"
                     " needs before the query, or pass it in as an argument.");
    return true;
}

// ---------------------------------------------------------------------- handles

struct ConnHandle : HandleBase
{
    ConnHandle() : HandleBase(kKindConnection) { }

    ~ConnHandle() override { closeNow(); }

    // Idempotent, and safe to call from both closeConnection() and the destructor.
    void closeNow()
    {
        if (conn == nullptr)
            return;
        chdb_connection * to_close = conn;
        conn = nullptr;
        closed = true;
        chdb_close_conn(to_close);
    }

    chdb_connection * conn = nullptr;
};

struct ResultHandle : HandleBase
{
    ResultHandle() : HandleBase(kKindResult) { }

    ~ResultHandle() override { closeNow(); }

    void closeNow()
    {
        if (result == nullptr)
            return;
        chdb_result * to_destroy = result;
        result = nullptr;
        closed = true;
        chdb_destroy_query_result(to_destroy);
    }

    chdb_result * result = nullptr;
};



// ---------------------------------------------------------------------- lookups

std::shared_ptr<ConnHandle> requireConnection(JNIEnv * env, jlong id)
{
    auto base = HandleRegistry::instance().get(id, kKindConnection);
    if (!base)
    {
        throwNative(env, "connection handle " + std::to_string(id) + " is not open (it was "
                         "closed, or never existed). Reusing a closed Connection is a bug in "
                         "the caller, not a recoverable error.");
        return nullptr;
    }
    return std::static_pointer_cast<ConnHandle>(base);
}

std::shared_ptr<ResultHandle> requireResult(JNIEnv * env, jlong id)
{
    auto base = HandleRegistry::instance().get(id, kKindResult);
    if (!base)
    {
        throwNative(env, "result handle " + std::to_string(id) + " is not open");
        return nullptr;
    }
    return std::static_pointer_cast<ResultHandle>(base);
}


// ---------------------------------------------------------------------- string marshalling

// Copies a Java byte[] holding UTF-8 into a std::string. Length-carrying throughout: a
// value with an embedded NUL survives, which is the whole reason parameters cross as
// byte[] rather than as String (work plan section 5.5).
bool toBytes(JNIEnv * env, jbyteArray array, std::string & out)
{
    if (array == nullptr)
    {
        out.clear();
        return true;
    }
    const jsize length = env->GetArrayLength(array);
    out.resize(static_cast<size_t>(length));
    if (length > 0)
        env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte *>(&out[0]));
    return !env->ExceptionCheck();
}

bool toBytesVector(JNIEnv * env, jobjectArray array, std::vector<std::string> & out)
{
    out.clear();
    if (array == nullptr)
        return true;
    const jsize count = env->GetArrayLength(array);
    out.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i)
    {
        jobject element = env->GetObjectArrayElement(array, i);
        if (env->ExceptionCheck())
            return false;
        std::string value;
        if (!toBytes(env, static_cast<jbyteArray>(element), value))
        {
            env->DeleteLocalRef(element);
            return false;
        }
        out.push_back(std::move(value));
        env->DeleteLocalRef(element);
    }
    return true;
}

jobjectArray toStringArray(JNIEnv * env, const std::vector<std::string> & values)
{
    jclass string_class = env->FindClass("java/lang/String");
    if (string_class == nullptr)
        return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()), string_class, nullptr);
    if (result == nullptr)
    {
        env->DeleteLocalRef(string_class);
        return nullptr;
    }
    for (size_t i = 0; i < values.size(); ++i)
    {
        jstring element = env->NewStringUTF(values[i].c_str());
        if (element == nullptr)
        {
            env->DeleteLocalRef(string_class);
            return nullptr;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(i), element);
        env->DeleteLocalRef(element);
    }
    env->DeleteLocalRef(string_class);
    return result;
}

// Builds the char*/size_t argument arrays the chdb_*_with_params_n family expects. The
// std::string storage stays owned by the caller's vectors, so this must not outlive them.
struct ParamArrays
{
    std::vector<const char *> names;
    std::vector<size_t> name_lengths;
    std::vector<const char *> values;
    std::vector<size_t> value_lengths;
};

ParamArrays buildParams(const std::vector<std::string> & names, const std::vector<std::string> & values)
{
    ParamArrays arrays;
    arrays.names.reserve(names.size());
    arrays.name_lengths.reserve(names.size());
    arrays.values.reserve(values.size());
    arrays.value_lengths.reserve(values.size());
    for (const auto & name : names)
    {
        arrays.names.push_back(name.data());
        arrays.name_lengths.push_back(name.size());
    }
    for (const auto & value : values)
    {
        arrays.values.push_back(value.data());
        arrays.value_lengths.push_back(value.size());
    }
    return arrays;
}

// ---------------------------------------------------------------------- engine errors

// Reads the engine's error text off a result. Returns empty when the call succeeded.
std::string resultError(chdb_result * result)
{
    if (result == nullptr)
        return "chDB returned no result object";
    const char * error = chdb_result_error(result);
    return error == nullptr ? std::string() : std::string(error);
}

bool arrowOptions(JNIEnv * env, jint flags, chdb_arrow_options & out)
{
    if ((flags & ~7) != 0)
    {
        throwNative(env, "invalid Arrow output option flags");
        return false;
    }
    out = chdb_arrow_options{(flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0};
    return true;
}

}  // namespace

// ====================================================================== identity

extern "C" JNIEXPORT jint JNICALL
Java_org_chdb_internal_ChdbNative_jniAbiVersion(JNIEnv *, jclass)
{
    return static_cast<jint>(kJniAbiVersion);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_chdb_internal_ChdbNative_engineVersion(JNIEnv * env, jclass)
{
    const char * version = chdb_version();
    return env->NewStringUTF(version == nullptr ? "" : version);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_chdb_internal_ChdbNative_shimBuildInfo(JNIEnv * env, jclass)
{
    // CHDB_JNI_* come from the CMake build; CHDB_VERSION is the engine header's own
    // constant, so a header/library mismatch is visible without running a query.
    std::string info;
    info += "jni.abi.version=";
    info += std::to_string(kJniAbiVersion);
    info += "\nshim.commit=";
    info += CHDB_JNI_GIT_COMMIT;
    info += "\nshim.compiler=";
    info += CHDB_JNI_COMPILER;
    info += "\nshim.built.against.engine.header=";
    info += CHDB_VERSION;
    info += "\nshim.expected.engine.version=";
    info += CHDB_JNI_EXPECTED_ENGINE_VERSION;
    info += "\n";
    return env->NewStringUTF(info.c_str());
}

// ====================================================================== signals

extern "C" JNIEXPORT jstring JNICALL
Java_org_chdb_internal_ChdbNative_signalDispositions(JNIEnv * env, jclass)
{
    try
    {
        return env->NewStringUTF(describeSignalDispositions().c_str());
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to read signal dispositions: ") + e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_chdb_internal_ChdbNative_protectHostSignalHandlers(JNIEnv * env, jclass)
{
    try
    {
        std::vector<std::string> restored;
        {
            SignalGuard guard;
            chdb_set_signal_handlers_enabled(0);
            // Restored explicitly rather than by the destructor, because the set of signals
            // chDB clobbered is the return value and it has to be read while the guard is
            // still alive. The destructor's second restore() is then a no-op.
            for (int signum : guard.restore())
                restored.emplace_back(signalName(signum));
        }
        return toStringArray(env, restored);
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to disable chDB signal handlers: ") + e.what());
        return nullptr;
    }
}

// ====================================================================== connection

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_connect(JNIEnv * env, jclass, jobjectArray argv)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 0;
        std::vector<std::string> args;
        if (!toBytesVector(env, argv, args))
            return 0;
        if (args.empty())
        {
            throwNative(env, "chdb_connect needs at least argv[0]");
            return 0;
        }

        std::vector<char *> raw;
        raw.reserve(args.size());
        for (auto & arg : args)
            raw.push_back(const_cast<char *>(arg.c_str()));

        chdb_connection * conn = nullptr;
        {
            // chdb_connect() re-runs chdb_reset_signal_handlers() whenever the opt-out flag
            // is set (chdb-core chdb.cpp lines 237 and 550), so the connect path needs the
            // same bracket as the opt-out call itself.
            SignalGuard guard;
            conn = chdb_connect(static_cast<int>(raw.size()), raw.data());
        }

        if (conn == nullptr || *conn == nullptr)
        {
            // chdb_connect() reports failure by returning NULL, with no message of its own, so
            // the causes have to be listed here. Ordered by how often they are the answer, and
            // deliberately not led by the storage-path conflict: the Java layer checks that
            // itself before calling, so by this point it has almost certainly been ruled out.
            //
            // The settings cause is first because the arguments are printed directly below it,
            // which makes it the one a reader can check without leaving the message. It is also
            // new: on engine 26.7.0 an invalid value for a known setting connected successfully
            // with the setting ignored, so it could not be the reason. On v26.7.2-rc.2 it is --
            // --max_threads=not-a-number, --max_threads=-5 and --max_memory_usage=abc all fail
            // the connect, which is what chdb.h documents. An unrecognized setting *name* is
            // still accepted and ignored, so it is not a cause.
            std::string message = "chdb_connect failed. The engine gives no reason of its own, so"
                                  " check, in this order:\n"
                                  "  - a setting below has a value the engine rejects: since"
                                  " engine 26.7.2-rc.2 an invalid value for a known setting fails"
                                  " the connect rather than being ignored\n"
                                  "  - the storage path exists as a directory, or can be created:"
                                  " a path naming an existing regular file fails here\n"
                                  "  - the process can read and write it\n"
                                  "  - there is disk space and there are free file descriptors\n"
                                  "  - no incompatible engine data is already at that path\n"
                                  "Arguments passed to the engine:";
            for (const auto & arg : args)
            {
                message += "\n  ";
                message += arg;
            }
            throwNative(env, message);
            return 0;
        }

        auto handle = std::make_shared<ConnHandle>();
        handle->conn = conn;
        return static_cast<jlong>(HandleRegistry::instance().insert(handle));
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory opening a chDB connection");
        return 0;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("chdb_connect failed: ") + e.what());
        return 0;
    }
    catch (...)
    {
        throwNative(env, "chdb_connect failed with an unknown native exception");
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_closeConnection(JNIEnv * env, jclass, jlong id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        // Idempotent by construction: remove() returns null for an id that is already gone,
        // so a second close does nothing rather than double-freeing.
        auto base = HandleRegistry::instance().remove(id, kKindConnection);
        if (!base)
            return;
        auto handle = std::static_pointer_cast<ConnHandle>(base);
        std::lock_guard<std::mutex> lock(handle->mutex);
        handle->closeNow();
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to close the chDB connection: ") + e.what());
    }
    catch (...)
    {
        throwNative(env, "failed to close the chDB connection");
    }
}

// ====================================================================== non-streaming query

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_queryArrowMaterialized(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray sql_bytes, jlong stream_address,
    jint option_flags)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        if (stream_address == 0)
        {
            throwNative(env, "Arrow stream address is null");
            return;
        }
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;
        std::string sql;
        if (sql_bytes == nullptr || !toBytes(env, sql_bytes, sql))
        {
            if (!env->ExceptionCheck())
                throwNative(env, "SQL must not be null");
            return;
        }
        chdb_arrow_options options;
        if (!arrowOptions(env, option_flags, options))
            return;
        chdb_result * raw = nullptr;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "connection was closed before the Arrow query started");
                return;
            }
            raw = chdb_query_arrow_n(
                *connection->conn, sql.data(), sql.size(),
                reinterpret_cast<chdb_arrow_stream>(static_cast<uintptr_t>(stream_address)), &options);
        }
        std::unique_ptr<chdb_result, decltype(&chdb_destroy_query_result)> result(
            raw, &chdb_destroy_query_result);
        const std::string error = resultError(result.get());
        if (!error.empty())
            throwNative(env, error);
        // The ArrowArrayStream release callback belongs to Java after this point. The
        // metrics result is a separate object and is destroyed by the unique_ptr above.
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory executing an Arrow query");
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow query failed: ") + e.what());
    }
    catch (...)
    {
        throwNative(env, "Arrow query failed with an unknown native exception");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_registerArrowStream(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray name_bytes, jlong stream_address)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        if (stream_address == 0)
        {
            throwNative(env, "Arrow stream address is null");
            return;
        }
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;
        std::string name;
        if (name_bytes == nullptr || !toBytes(env, name_bytes, name))
            return;
        if (name.empty() || name.find('\0') != std::string::npos)
        {
            throwNative(env, "Arrow registration name is empty or contains a NUL byte");
            return;
        }
        std::lock_guard<std::mutex> lock(connection->mutex);
        if (connection->conn == nullptr)
        {
            throwNative(env, "connection is closed");
            return;
        }
        if (chdb_arrow_scan(*connection->conn, name.c_str(),
                reinterpret_cast<chdb_arrow_stream>(static_cast<uintptr_t>(stream_address))) != CHDBSuccess)
            throwNative(env, "chDB rejected the Arrow stream registration");
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory registering an Arrow stream");
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow registration failed: ") + e.what());
    }
    catch (...)
    {
        throwNative(env, "Arrow registration failed with an unknown native exception");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_unregisterArrowStream(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray name_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;
        std::string name;
        if (name_bytes == nullptr || !toBytes(env, name_bytes, name))
            return;
        if (name.empty() || name.find('\0') != std::string::npos)
        {
            throwNative(env, "Arrow registration name is empty or contains a NUL byte");
            return;
        }
        std::lock_guard<std::mutex> lock(connection->mutex);
        if (connection->conn == nullptr)
        {
            throwNative(env, "connection is closed");
            return;
        }
        if (chdb_arrow_unregister_table(*connection->conn, name.c_str()) != CHDBSuccess)
            throwNative(env, "chDB rejected the Arrow stream unregister request");
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow unregister failed: ") + e.what());
    }
    catch (...)
    {
        throwNative(env, "Arrow unregister failed with an unknown native exception");
    }
}

namespace
{
struct ArrowStreamHandle : HandleBase
{
    ArrowStreamHandle() : HandleBase(kKindArrowStream) { }
    ~ArrowStreamHandle() override { closeNow(); }
    void closeNow()
    {
        if (result != nullptr)
        {
            chdb_destroy_query_result(result);
            result = nullptr;
        }
    }
    chdb_result * result = nullptr;
    std::shared_ptr<ConnHandle> owner;
};

std::shared_ptr<ArrowStreamHandle> requireArrowStream(JNIEnv * env, jlong id)
{
    auto base = HandleRegistry::instance().get(id, kKindArrowStream);
    if (!base)
    {
        throwNative(env, "Arrow query handle " + std::to_string(id) + " is not open");
        return nullptr;
    }
    return std::static_pointer_cast<ArrowStreamHandle>(base);
}
} // namespace

static jlong arrowStreamOpenImpl(JNIEnv * env, jlong connection_id,
    jbyteArray sql_bytes, jint option_flags, jobjectArray param_name_bytes,
    jobjectArray param_value_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 0;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return 0;
        std::string sql;
        if (sql_bytes == nullptr || !toBytes(env, sql_bytes, sql))
            return 0;
        std::vector<std::string> names;
        std::vector<std::string> values;
        if (!toBytesVector(env, param_name_bytes, names)
            || !toBytesVector(env, param_value_bytes, values))
            return 0;
        if (names.size() != values.size())
        {
            throwNative(env, "parameter name and value arrays have different lengths");
            return 0;
        }
        chdb_arrow_options options;
        if (!arrowOptions(env, option_flags, options))
            return 0;
        chdb_result * raw = nullptr;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "connection was closed before Arrow stream open");
                return 0;
            }
            if (names.empty())
            {
                raw = chdb_stream_query_arrow_n(*connection->conn, sql.data(), sql.size(), &options);
            }
            else
            {
                ParamArrays params = buildParams(names, values);
                raw = chdb_stream_query_arrow_with_params_n(*connection->conn,
                    sql.data(), sql.size(), &options, params.names.data(),
                    params.name_lengths.data(), params.values.data(),
                    params.value_lengths.data(), params.names.size());
            }
        }
        std::unique_ptr<chdb_result, decltype(&chdb_destroy_query_result)> result(
            raw, &chdb_destroy_query_result);
        const std::string error = resultError(result.get());
        if (!error.empty())
        {
            throwNative(env, error);
            return 0;
        }
        auto handle = std::make_shared<ArrowStreamHandle>();
        handle->owner = connection;
        handle->result = result.release();
        return static_cast<jlong>(HandleRegistry::instance().insert(handle));
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory starting an Arrow query");
        return 0;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow stream open failed: ") + e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_arrowStreamOpen(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray sql_bytes, jint option_flags)
{
    return arrowStreamOpenImpl(env, connection_id, sql_bytes, option_flags, nullptr, nullptr);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_arrowStreamOpenWithParams(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray sql_bytes, jint option_flags,
    jobjectArray param_name_bytes, jobjectArray param_value_bytes)
{
    return arrowStreamOpenImpl(env, connection_id, sql_bytes, option_flags,
        param_name_bytes, param_value_bytes);
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_arrowStreamFetch(
    JNIEnv * env, jclass, jlong connection_id, jlong stream_id, jlong out_address)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        if (out_address == 0)
        {
            throwNative(env, "Arrow output stream address is null");
            return;
        }
        auto stream = requireArrowStream(env, stream_id);
        if (!stream)
            return;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;
        if (stream->owner != connection)
        {
            throwNative(env, "Arrow query belongs to another connection");
            return;
        }
        std::lock_guard<std::mutex> stream_lock(stream->mutex);
        std::lock_guard<std::mutex> conn_lock(connection->mutex);
        if (stream->result == nullptr || connection->conn == nullptr)
        {
            throwNative(env, "Arrow query or connection is closed");
            return;
        }
        const auto state = chdb_stream_fetch_arrow(
            *connection->conn, stream->result,
            reinterpret_cast<chdb_arrow_stream>(static_cast<uintptr_t>(out_address)));
        if (state != CHDBSuccess)
        {
            const std::string error = resultError(stream->result);
            throwNative(env, error.empty() ? "Arrow stream fetch failed" : error);
        }
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow stream fetch failed: ") + e.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_arrowStreamCancel(
    JNIEnv * env, jclass, jlong connection_id, jlong stream_id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        auto stream = requireArrowStream(env, stream_id);
        if (!stream)
            return;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;
        if (stream->owner != connection)
        {
            throwNative(env, "Arrow query belongs to another connection");
            return;
        }
        std::lock_guard<std::mutex> stream_lock(stream->mutex);
        std::lock_guard<std::mutex> conn_lock(connection->mutex);
        if (stream->result != nullptr && connection->conn != nullptr)
            chdb_stream_cancel_query(*connection->conn, stream->result);
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow stream cancel failed: ") + e.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_arrowStreamClose(JNIEnv * env, jclass, jlong stream_id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        auto base = HandleRegistry::instance().remove(stream_id, kKindArrowStream);
        if (!base)
            return;
        auto stream = std::static_pointer_cast<ArrowStreamHandle>(base);
        std::lock_guard<std::mutex> lock(stream->mutex);
        stream->closeNow();
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow stream close failed: ") + e.what());
    }
}

static jlong insertArrowStreamImpl(JNIEnv * env, jlong connection_id,
    jbyteArray table_bytes, jlong stream_address, jint option_flags)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 0;
        if (option_flags != 0 && option_flags != 1)
        {
            throwNative(env, "Unknown Arrow insert options");
            return 0;
        }
        if (stream_address == 0)
        {
            throwNative(env, "Arrow input stream address is null");
            return 0;
        }
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return 0;
        std::string table;
        if (table_bytes == nullptr || !toBytes(env, table_bytes, table))
            return 0;
        // core appends dest_table to SQL. Accept only simple, optionally qualified ASCII
        // identifiers and quote each segment here; no caller SQL or SETTINGS cross this seam.
        std::string quoted;
        size_t start = 0;
        unsigned segments = 0;
        while (start < table.size())
        {
            if (++segments > 2)
                break;
            size_t end = table.find('.', start);
            if (end == std::string::npos)
                end = table.size();
            if (end == start || !(table[start] == '_' ||
                    (table[start] >= 'A' && table[start] <= 'Z') ||
                    (table[start] >= 'a' && table[start] <= 'z')))
                break;
            bool valid = true;
            for (size_t i = start + 1; i < end; ++i)
            {
                const char c = table[i];
                if (!(c == '_' || (c >= 'A' && c <= 'Z') ||
                    (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')))
                    valid = false;
            }
            if (!valid)
                break;
            if (!quoted.empty())
                quoted += '.';
            quoted += '`';
            quoted.append(table, start, end - start);
            quoted += '`';
            if (end == table.size())
            {
                start = end;
                break;
            }
            start = end + 1;
        }
        if (table.empty() || start != table.size() || table.back() == '.' || segments > 2)
        {
            throwNative(env, "Arrow destination must be a simple table or database.table identifier");
            return 0;
        }
        chdb_result * raw = nullptr;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "connection closed before Arrow insert");
                return 0;
            }
            chdb_arrow_insert_options options{"insert_null_as_default=0"};
            raw = chdb_insert_arrow_stream(
                *connection->conn, quoted.c_str(),
                reinterpret_cast<chdb_arrow_stream>(static_cast<uintptr_t>(stream_address)),
                option_flags == 0 ? nullptr : &options);
        }
        std::unique_ptr<chdb_result, decltype(&chdb_destroy_query_result)> result(
            raw, &chdb_destroy_query_result);
        const std::string error = resultError(result.get());
        if (!error.empty())
        {
            throwNative(env, error);
            return 0;
        }
        return static_cast<jlong>(chdb_result_rows_written(result.get()));
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory inserting an Arrow stream");
        return 0;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("Arrow insert failed: ") + e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_insertArrowStream(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray table_bytes, jlong stream_address)
{
    return insertArrowStreamImpl(env, connection_id, table_bytes, stream_address, 0);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_insertArrowStreamWithOptions(
    JNIEnv * env, jclass, jlong connection_id, jbyteArray table_bytes,
    jlong stream_address, jint option_flags)
{
    return insertArrowStreamImpl(env, connection_id, table_bytes, stream_address, option_flags);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_query(
    JNIEnv * env,
    jclass,
    jlong connection_id,
    jbyteArray sql_bytes,
    jbyteArray format_bytes,
    jobjectArray param_name_bytes,
    jobjectArray param_value_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 0;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return 0;

        std::string sql;
        std::string format;
        std::vector<std::string> names;
        std::vector<std::string> values;
        if (!toBytes(env, sql_bytes, sql) || !toBytes(env, format_bytes, format)
            || !toBytesVector(env, param_name_bytes, names)
            || !toBytesVector(env, param_value_bytes, values))
            return 0;

        if (names.size() != values.size())
        {
            throwNative(env, "parameter name and value arrays have different lengths");
            return 0;
        }

        chdb_result * result = nullptr;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "the connection was closed while the query was starting");
                return 0;
            }
            chdb_connection conn = *connection->conn;
            if (names.empty())
            {
                result = chdb_query_n(conn, sql.data(), sql.size(), format.data(), format.size());
            }
            else
            {
                ParamArrays params = buildParams(names, values);
                result = chdb_query_with_params_n(
                    conn,
                    sql.data(),
                    sql.size(),
                    format.data(),
                    format.size(),
                    params.names.data(),
                    params.name_lengths.data(),
                    params.values.data(),
                    params.value_lengths.data(),
                    params.names.size());
            }
        }

        const std::string error = resultError(result);
        if (!error.empty())
        {
            // The result carries the message, so it has to be destroyed after reading it,
            // not before.
            chdb_destroy_query_result(result);
            throwNative(env, error);
            return 0;
        }
        if (result == nullptr)
        {
            throwNative(env, "chDB returned neither a result nor an error");
            return 0;
        }

        auto handle = std::make_shared<ResultHandle>();
        handle->result = result;
        return static_cast<jlong>(HandleRegistry::instance().insert(handle));
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory executing a chDB query");
        return 0;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("chDB query failed: ") + e.what());
        return 0;
    }
    catch (...)
    {
        throwNative(env, "chDB query failed with an unknown native exception");
        return 0;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_chdb_internal_ChdbNative_resultBytes(JNIEnv * env, jclass, jlong id)
{
    try
    {
        auto handle = requireResult(env, id);
        if (!handle)
            return nullptr;
        std::lock_guard<std::mutex> lock(handle->mutex);
        if (handle->result == nullptr)
            return env->NewByteArray(0);

        const char * buffer = chdb_result_buffer(handle->result);
        const size_t length = chdb_result_length(handle->result);
        if (buffer == nullptr || length == 0)
            return env->NewByteArray(0);
        if (length > static_cast<size_t>(INT32_MAX))
        {
            throwNative(env, "result payload is " + std::to_string(length)
                             + " bytes, which does not fit in a Java array. Use a streaming "
                               "query for results this large.");
            return nullptr;
        }

        jbyteArray array = env->NewByteArray(static_cast<jsize>(length));
        if (array == nullptr)
            return nullptr;
        env->SetByteArrayRegion(
            array, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(buffer));
        return array;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to read the result payload: ") + e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jdouble JNICALL
Java_org_chdb_internal_ChdbNative_resultElapsed(JNIEnv * env, jclass, jlong id)
{
    auto handle = requireResult(env, id);
    if (!handle)
        return 0.0;
    std::lock_guard<std::mutex> lock(handle->mutex);
    return handle->result == nullptr ? 0.0 : chdb_result_elapsed(handle->result);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_resultRowsRead(JNIEnv * env, jclass, jlong id)
{
    auto handle = requireResult(env, id);
    if (!handle)
        return 0;
    std::lock_guard<std::mutex> lock(handle->mutex);
    return handle->result == nullptr ? 0 : static_cast<jlong>(chdb_result_rows_read(handle->result));
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_resultRowsWritten(JNIEnv * env, jclass, jlong id)
{
    auto handle = requireResult(env, id);
    if (!handle)
        return 0;
    std::lock_guard<std::mutex> lock(handle->mutex);
    return handle->result == nullptr ? 0 : static_cast<jlong>(chdb_result_rows_written(handle->result));
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_destroyResult(JNIEnv * env, jclass, jlong id)
{
    try
    {
        auto base = HandleRegistry::instance().remove(id, kKindResult);
        if (!base)
            return;
        auto handle = std::static_pointer_cast<ResultHandle>(base);
        std::lock_guard<std::mutex> lock(handle->mutex);
        handle->closeNow();
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to destroy the chDB result: ") + e.what());
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_org_chdb_internal_ChdbNative_classifyQuery(JNIEnv * env, jclass, jlong connection_id, jbyteArray sql_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return nullptr;
        // Optional symbol: present from v26.7.2-rc.2, so on the pinned v26.11.2-rc.3 baseline,
        // absent on anything older. Null tells the Java side to use its own statement-shape
        // heuristic rather than failing the query.
        const auto classify = optionalApi().classify_query_n;
        if (classify == nullptr)
            return nullptr;

        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return nullptr;

        std::string sql;
        if (!toBytes(env, sql_bytes, sql))
            return nullptr;

        QueryAnalysisV1 analysis;
        std::memset(&analysis, 0, sizeof(analysis));
        analysis.struct_size = sizeof(analysis);

        chdb_state state;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "the connection was closed before the statement could be classified");
                return nullptr;
            }
            state = classify(*connection->conn, sql.data(), sql.size(), nullptr, 0, &analysis);
        }

        if (state != CHDBSuccess)
        {
            throwNative(env, "chdb_classify_query_n failed");
            return nullptr;
        }

        jint values[3] = {
            static_cast<jint>(analysis.query_class),
            static_cast<jint>(analysis.statement_count),
            static_cast<jint>(analysis.flags),
        };
        jintArray result = env->NewIntArray(3);
        if (result == nullptr)
            return nullptr;
        env->SetIntArrayRegion(result, 0, 3, values);
        return result;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to classify the statement: ") + e.what());
        return nullptr;
    }
}

// ====================================================================== streaming query







// ====================================================================== RowBinary streaming
//
// The one path results arrive on. It hands over the bytes of a RowBinaryWithNamesAndTypes
// stream, whose header carries every type as the engine declared it. The Arrow entry points
// this replaced handed over columnar buffers whose Arrow types are a lossy projection of
// ClickHouse's -- Enum8 arriving as Int8 with its labels gone, Int128 and IPv6 and UUID all
// arriving as sixteen bytes of fixed-size binary. All of the decoding is on the Java side; the
// shim only moves bytes and owns the engine handles.

namespace
{

struct RowBinaryHandle : HandleBase
{
    RowBinaryHandle() : HandleBase(kKindRowBinary) { }

    ~RowBinaryHandle() override { closeNow(); }

    void closeNow()
    {
        if (stream != nullptr)
        {
            chdb_destroy_query_result(stream);
            stream = nullptr;
        }
        finished = true;
    }

    std::mutex mutex;
    chdb_result * stream = nullptr;
    bool finished = false;
    std::shared_ptr<ConnHandle> owner;
};

std::shared_ptr<RowBinaryHandle> requireRowBinary(JNIEnv * env, jlong id)
{
    auto base = HandleRegistry::instance().get(id, kKindRowBinary);
    if (!base)
    {
        throwNative(env, "RowBinary stream handle " + std::to_string(id) + " is not open (it was "
                    "closed, or it belongs to a different kind of object)");
        return nullptr;
    }
    return std::static_pointer_cast<RowBinaryHandle>(base);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_rowBinaryOpen(
    JNIEnv * env,
    jclass,
    jlong connection_id,
    jbyteArray sql_bytes,
    jbyteArray format_bytes,
    jobjectArray param_name_bytes,
    jobjectArray param_value_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 0;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return 0;

        std::string sql;
        std::string format;
        std::vector<std::string> names;
        std::vector<std::string> values;
        if (!toBytes(env, sql_bytes, sql) || !toBytes(env, format_bytes, format)
            || !toBytesVector(env, param_name_bytes, names)
            || !toBytesVector(env, param_value_bytes, values))
            return 0;
        if (names.size() != values.size())
        {
            throwNative(env, "parameter name and value arrays have different lengths");
            return 0;
        }

        chdb_result * stream = nullptr;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "the connection was closed while the streaming query was starting");
                return 0;
            }
            chdb_connection conn = *connection->conn;
            // Always the _with_params_n form, even with no parameters: it is the only variant
            // that takes explicit lengths for both the query and the format, and a query is
            // allowed to contain a NUL byte.
            ParamArrays params = buildParams(names, values);
            stream = chdb_stream_query_with_params_n(
                conn,
                sql.data(),
                sql.size(),
                format.data(),
                format.size(),
                params.names.data(),
                params.name_lengths.data(),
                params.values.data(),
                params.value_lengths.data(),
                params.names.size());
        }

        const std::string error = resultError(stream);
        if (!error.empty())
        {
            chdb_destroy_query_result(stream);
            throwNative(env, error);
            return 0;
        }
        if (stream == nullptr)
        {
            throwNative(env, "chDB returned neither a stream nor an error");
            return 0;
        }

        auto handle = std::make_shared<RowBinaryHandle>();
        handle->stream = stream;
        handle->owner = connection;
        return static_cast<jlong>(HandleRegistry::instance().insert(handle));
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to start the RowBinary stream: ") + e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_chdb_internal_ChdbNative_rowBinaryFetch(
    JNIEnv * env, jclass, jlong connection_id, jlong id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return nullptr;
        auto handle = requireRowBinary(env, id);
        if (!handle)
            return nullptr;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return nullptr;

        std::string bytes;
        {
            // Lock order: the stream's mutex before the connection's, as declared in
            // chdb_jni_handles.h.
            std::lock_guard<std::mutex> stream_lock(handle->mutex);
            if (handle->finished || handle->stream == nullptr)
                return nullptr;

            std::lock_guard<std::mutex> conn_lock(connection->mutex);
            if (connection->conn == nullptr)
            {
                throwNative(env, "the connection was closed while the stream was being read");
                return nullptr;
            }

            chdb_result * chunk = chdb_stream_fetch_result(*connection->conn, handle->stream);
            const std::string error = resultError(chunk);
            if (!error.empty())
            {
                chdb_destroy_query_result(chunk);
                handle->finished = true;
                throwNative(env, error);
                return nullptr;
            }
            const char * buffer = chunk == nullptr ? nullptr : chdb_result_buffer(chunk);
            const size_t length = chunk == nullptr ? 0 : chdb_result_length(chunk);
            if (buffer == nullptr || length == 0)
            {
                // An empty chunk is how the stream says it is done.
                chdb_destroy_query_result(chunk);
                handle->finished = true;
                return nullptr;
            }
            // Copied out before the chunk is destroyed: the buffer belongs to it, and holding
            // the pointer past the destroy would be a use-after-free the JVM cannot catch.
            bytes.assign(buffer, length);
            chdb_destroy_query_result(chunk);
        }

        jbyteArray out = env->NewByteArray(static_cast<jsize>(bytes.size()));
        if (out == nullptr)
            return nullptr;
        env->SetByteArrayRegion(
            out, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte *>(bytes.data()));
        return out;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to fetch from the RowBinary stream: ") + e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_rowBinaryCancel(
    JNIEnv * env, jclass, jlong connection_id, jlong id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        auto handle = requireRowBinary(env, id);
        if (!handle)
            return;
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;

        std::lock_guard<std::mutex> stream_lock(handle->mutex);
        if (handle->finished || handle->stream == nullptr)
            return;
        std::lock_guard<std::mutex> conn_lock(connection->mutex);
        if (connection->conn == nullptr)
            return;
        chdb_stream_cancel_query(*connection->conn, handle->stream);
        handle->finished = true;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to cancel the RowBinary stream: ") + e.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_rowBinaryClose(JNIEnv * env, jclass, jlong id)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        auto base = HandleRegistry::instance().remove(id, kKindRowBinary);
        if (!base)
            return;
        auto handle = std::static_pointer_cast<RowBinaryHandle>(base);
        std::lock_guard<std::mutex> lock(handle->mutex);
        handle->closeNow();
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("failed to close the RowBinary stream: ") + e.what());
    }
}

// ====================================================================== scalar functions
//
// chDB calls a registered function's callback once per block of rows, on its own threads and
// several at once. The callback attaches its thread to the JVM and calls
// ScalarFunctionCallback.invoke with the addresses of the batch's Arrow C Data structs. Java reads
// them through copyArrowArray -- chdb-jdbc's row-at-a-time functions -- or imports them with Arrow
// Java, for chdb-arrow's, and fills the result the same two ways. invoke catches every Throwable
// and returns its message, so nothing Java throws reaches chDB's frames; the message goes into
// chDB's error buffer and becomes the query's error.

namespace
{

// The Java side of one registration, owned by chDB from a successful
// chdb_create_scalar_function until it calls destroyScalarFunction.
struct ScalarFunctionState
{
    JavaVM * vm = nullptr;
    // Global reference to the org.chdb.internal.ScalarFunctionCallback.
    jobject callback = nullptr;
    // byte[] invoke(long, long, long, long) and void destroyed(), looked up once, on the Java
    // thread that registered the function: an engine thread has no Java frame, so FindClass there
    // would search the system class loader, which need not be the one that loaded the driver.
    jmethodID invoke = nullptr;
    jmethodID destroyed = nullptr;
};

// Marks this thread as running a scalar function for the length of an upcall.
class InsideScalarFunction
{
public:
    InsideScalarFunction() : outer_(t_inside_scalar_function) { t_inside_scalar_function = true; }
    ~InsideScalarFunction() { t_inside_scalar_function = outer_; }

    InsideScalarFunction(const InsideScalarFunction &) = delete;
    InsideScalarFunction & operator=(const InsideScalarFunction &) = delete;

private:
    const bool outer_;
};

// Sets aside an exception pending on this thread for the length of an upcall, and throws it again
// afterwards. One can be pending when chDB calls back on a thread that is itself inside a JNI call:
// a destroy run by the cleanup of a statement the shim has already queued an error for. Calling
// into Java with one pending is undefined.
class PendingException
{
public:
    explicit PendingException(JNIEnv * env) : env_(env), pending_(env->ExceptionOccurred())
    {
        if (pending_ != nullptr)
            env_->ExceptionClear();
    }

    ~PendingException()
    {
        if (pending_ == nullptr)
            return;
        env_->Throw(pending_);
        env_->DeleteLocalRef(pending_);
    }

    PendingException(const PendingException &) = delete;
    PendingException & operator=(const PendingException &) = delete;

private:
    JNIEnv * const env_;
    const jthrowable pending_;
};

}  // namespace

// Detaches a thread the shim attached, as the thread exits. An engine thread runs many batches,
// so it is attached once and stays attached rather than paying for an attach and a detach every
// time; detaching at exit is what stops the JVM keeping a java.lang.Thread for every engine thread
// that has come and gone.
#ifdef _WIN32

namespace
{

// Windows calls this without the loader lock. A thread_local object's destructor would hold it, as
// everything a DLL runs at a thread's exit does, and a detach under that lock can deadlock: it
// waits for a garbage collection in progress, which may be waiting for a worker thread that cannot
// start before the lock is free.
void WINAPI detachAtThreadExit(void * vm)
{
    static_cast<JavaVM *>(vm)->DetachCurrentThread();
}

void detachWhenThreadExits(JavaVM * vm)
{
    static const DWORD slot = FlsAlloc(detachAtThreadExit);
    FlsSetValue(slot, vm);
}

// chDB names its threads with SetThreadDescription. Windows 10 1607 exports the counterpart only
// from KernelBase.dll, so it is looked up there by name.
bool currentThreadName(char * name, size_t size)
{
    using GetThreadDescriptionFn = HRESULT(WINAPI *)(HANDLE, PWSTR *);
    static const auto get_thread_description = reinterpret_cast<GetThreadDescriptionFn>(
        reinterpret_cast<void *>(GetProcAddress(GetModuleHandleW(L"KernelBase.dll"), "GetThreadDescription")));
    PWSTR wide = nullptr;
    if (get_thread_description == nullptr || FAILED(get_thread_description(GetCurrentThread(), &wide)))
        return false;
    const int written = WideCharToMultiByte(CP_UTF8, 0, wide, -1, name, static_cast<int>(size), nullptr, nullptr);
    LocalFree(wide);
    return written != 0;
}

}  // namespace

#else

extern "C" {

static void detachAtThreadExit(void * vm)
{
    static_cast<JavaVM *>(vm)->DetachCurrentThread();
}

}  // extern "C"

namespace
{

pthread_key_t attachedThreads()
{
    static const pthread_key_t key = []
    {
        pthread_key_t created;
        pthread_key_create(&created, detachAtThreadExit);
        return created;
    }();
    return key;
}

void detachWhenThreadExits(JavaVM * vm)
{
    pthread_setspecific(attachedThreads(), vm);
}

bool currentThreadName(char * name, size_t size)
{
    return pthread_getname_np(pthread_self(), name, size) == 0;
}

}  // namespace

#endif

namespace
{

// The calling thread's JNIEnv, attaching it to the JVM first if it is an engine thread the JVM has
// not seen. As a daemon, so that an engine thread never keeps the JVM from exiting. Null if the JVM
// refuses.
JNIEnv * attachCurrentThread(JavaVM * vm)
{
    JNIEnv * env = nullptr;
    const jint status = vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_8);
    if (status == JNI_OK)
        return env;
    if (status != JNI_EDETACHED)
        return nullptr;
    // Named after the engine thread, so that a thread dump says which of chDB's pools it is from.
    char name[64] = {0};
    if (!currentThreadName(name, sizeof(name)) || name[0] == '\0')
        std::memcpy(name, "chdb-engine", sizeof("chdb-engine"));
    JavaVMAttachArgs args{JNI_VERSION_1_8, name, nullptr};
    if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), &args) != JNI_OK)
        return nullptr;
    detachWhenThreadExits(vm);
    return env;
}

jlong addressOf(const void * pointer)
{
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(pointer));
}

}  // namespace

extern "C" {

// chdb_scalar_function_callback. Lets nothing escape: a C++ exception or a Java one would unwind
// through chDB's frames, so both end up in the error buffer instead.
static int callScalarFunction(
    void * user_data,
    void * argument_schema,
    void * arguments,
    void * result_schema,
    void * result,
    char * error,
    size_t error_size)
{
    const auto * state = static_cast<const ScalarFunctionState *>(user_data);
    try
    {
        JNIEnv * env = attachCurrentThread(state->vm);
        if (env == nullptr)
        {
            writeErrorMessage("the JVM refused to attach this engine thread, so the Java scalar function cannot run on it",
                              error, error_size);
            return 1;
        }
        PendingException pending(env);
        // An attached engine thread never returns to Java, so its local references would pile up
        // across batches without a frame of their own.
        if (env->PushLocalFrame(4) != 0)
        {
            env->ExceptionClear();
            writeErrorMessage("out of memory calling the Java scalar function", error, error_size);
            return 1;
        }
        jobject message = nullptr;
        {
            InsideScalarFunction inside;
            message = env->CallObjectMethod(
                state->callback, state->invoke, addressOf(argument_schema), addressOf(arguments),
                addressOf(result_schema), addressOf(result));
        }
        int status = 0;
        if (env->ExceptionCheck())
        {
            // invoke catches every Throwable, so this is one thrown while it was turning a failure
            // into a message -- an OutOfMemoryError, say. There is no message left to report.
            env->ExceptionClear();
            writeErrorMessage("the Java scalar function failed, and so did reporting why", error, error_size);
            status = 1;
        }
        else if (message != nullptr)
        {
            auto bytes = static_cast<jbyteArray>(message);
            std::string text(static_cast<size_t>(env->GetArrayLength(bytes)), '\0');
            if (!text.empty())
                env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(text.size()), reinterpret_cast<jbyte *>(&text[0]));
            writeErrorMessage(text, error, error_size);
            status = 1;
        }
        env->PopLocalFrame(nullptr);
        return status;
    }
    catch (const std::exception & e)
    {
        writeErrorMessage(std::string("the Java scalar function could not be called: ") + e.what(), error, error_size);
        return 1;
    }
    catch (...)
    {
        writeErrorMessage("the Java scalar function could not be called", error, error_size);
        return 1;
    }
}

// destroy of chdb_scalar_function_options. chDB calls it once, after the function is dropped and
// nothing uses it, on whichever thread let go of it last -- possibly inside another chDB call,
// which is why ScalarFunctionCallback.destroyed must not call chDB either.
static void destroyScalarFunction(void * user_data)
{
    auto * state = static_cast<ScalarFunctionState *>(user_data);
    if (JNIEnv * env = attachCurrentThread(state->vm))
    {
        PendingException pending(env);
        env->CallVoidMethod(state->callback, state->destroyed);
        // destroyed() catches whatever releasing the function's resources throws, so there is
        // nothing here to report, and nobody to report it to.
        env->ExceptionClear();
        env->DeleteGlobalRef(state->callback);
    }
    // Without a JNIEnv the global reference cannot be deleted. It stays: a leak of one object,
    // where anything else would be a crash.
    delete state;
}

}  // extern "C"

namespace
{

// org.chdb.internal.ArrowColumn: the class, its constructor and its fields.
struct ArrowColumnClass
{
    jclass column = nullptr;      // global reference
    jclass byte_array = nullptr;  // global reference to byte[]
    jmethodID constructor = nullptr;
    jfieldID format = nullptr;
    jfieldID nullable = nullptr;
    jfieldID length = nullptr;
    jfieldID offset = nullptr;
    jfieldID null_count = nullptr;
    jfieldID buffers = nullptr;
    jfieldID children = nullptr;
};

// Looked up once and kept for the life of the process, like the handle registry: callbacks can
// still be running on engine threads while the JVM exits. Null, with the JNI error pending, when a
// lookup fails -- which means the shim and the driver JAR come from different releases.
const ArrowColumnClass * arrowColumnClass(JNIEnv * env)
{
    static std::atomic<const ArrowColumnClass *> cached{nullptr};
    // A leaf: held only around the lookups below, never with another of the shim's locks.
    static std::mutex mutex;

    if (const ArrowColumnClass * known = cached.load(std::memory_order_acquire))
        return known;
    std::lock_guard<std::mutex> lock(mutex);
    if (const ArrowColumnClass * known = cached.load(std::memory_order_relaxed))
        return known;

    jclass column = env->FindClass("org/chdb/internal/ArrowColumn");
    if (column == nullptr)
        return nullptr;
    jclass byte_array = env->FindClass("[B");
    if (byte_array == nullptr)
        return nullptr;
    auto found = std::make_unique<ArrowColumnClass>();
    found->constructor = env->GetMethodID(
        column, "<init>", "(Ljava/lang/String;Ljava/lang/String;ZIII[[B[Lorg/chdb/internal/ArrowColumn;)V");
    found->format = env->GetFieldID(column, "format", "Ljava/lang/String;");
    found->nullable = env->GetFieldID(column, "nullable", "Z");
    found->length = env->GetFieldID(column, "length", "I");
    found->offset = env->GetFieldID(column, "offset", "I");
    found->null_count = env->GetFieldID(column, "nullCount", "I");
    found->buffers = env->GetFieldID(column, "buffers", "[[B");
    found->children = env->GetFieldID(column, "children", "[Lorg/chdb/internal/ArrowColumn;");
    if (env->ExceptionCheck())
        return nullptr;
    found->column = static_cast<jclass>(env->NewGlobalRef(column));
    found->byte_array = static_cast<jclass>(env->NewGlobalRef(byte_array));
    env->DeleteLocalRef(column);
    env->DeleteLocalRef(byte_array);
    if (found->column == nullptr || found->byte_array == nullptr)
    {
        throwOutOfMemory(env, "out of memory looking up org.chdb.internal.ArrowColumn");
        return nullptr;
    }
    const ArrowColumnClass * published = found.release();
    cached.store(published, std::memory_order_release);
    return published;
}

// How deep copies follow children. An argument type is a few levels deep; this only keeps a
// pathological one from exhausting an engine thread's stack.
constexpr int kMaxArrowDepth = 32;

// Copies one array and its children onto the Java heap as an ArrowColumn. Null with an exception
// pending on failure.
jobject copyArrowColumn(
    JNIEnv * env, const ArrowColumnClass & classes, const ArrowSchema & schema, const ArrowArray & array, int depth)
{
    std::vector<ArrowBufferExtent> extents;
    std::string error;
    if (depth > kMaxArrowDepth)
        error = "the Arrow array is nested deeper than " + std::to_string(kMaxArrowDepth) + " levels";
    else if (!arrowBufferExtents(schema, array, extents, error))
    {
    }
    else if (schema.n_children != array.n_children
             || (schema.n_children > 0 && (schema.children == nullptr || array.children == nullptr)))
        error = "the Arrow schema and array disagree about their children";
    else if (array.length > INT32_MAX || array.offset > INT32_MAX - array.length)
        error = "an Arrow array of " + std::to_string(array.length) + " rows is too large to copy into Java";
    if (!error.empty())
    {
        throwNative(env, error);
        return nullptr;
    }

    jobjectArray buffers = env->NewObjectArray(static_cast<jsize>(extents.size()), classes.byte_array, nullptr);
    if (buffers == nullptr)
        return nullptr;
    for (size_t i = 0; i < extents.size(); ++i)
    {
        if (extents[i].data == nullptr)
            continue;  // absent: no nulls, or zero bytes
        if (extents[i].size > static_cast<size_t>(INT32_MAX))
        {
            throwNative(env, "an Arrow buffer of " + std::to_string(extents[i].size) + " bytes is too large to copy into Java");
            return nullptr;
        }
        const auto size = static_cast<jsize>(extents[i].size);
        jbyteArray bytes = env->NewByteArray(size);
        if (bytes == nullptr)
            return nullptr;
        env->SetByteArrayRegion(bytes, 0, size, static_cast<const jbyte *>(extents[i].data));
        env->SetObjectArrayElement(buffers, static_cast<jsize>(i), bytes);
        env->DeleteLocalRef(bytes);
    }

    jobjectArray children = env->NewObjectArray(static_cast<jsize>(schema.n_children), classes.column, nullptr);
    if (children == nullptr)
        return nullptr;
    for (int64_t i = 0; i < schema.n_children; ++i)
    {
        jobject child = copyArrowColumn(env, classes, *schema.children[i], *array.children[i], depth + 1);
        if (child == nullptr)
            return nullptr;
        env->SetObjectArrayElement(children, static_cast<jsize>(i), child);
        env->DeleteLocalRef(child);
    }

    jstring format = env->NewStringUTF(schema.format);
    if (format == nullptr)
        return nullptr;
    const std::string extension_name = arrowExtensionName(schema.metadata);
    jstring extension = nullptr;
    if (!extension_name.empty())
    {
        extension = env->NewStringUTF(extension_name.c_str());
        if (extension == nullptr)
            return nullptr;
    }
    jobject column = env->NewObject(
        classes.column, classes.constructor, format, extension,
        static_cast<jboolean>((schema.flags & ARROW_FLAG_NULLABLE) != 0), static_cast<jint>(array.length),
        static_cast<jint>(array.offset), static_cast<jint>(array.null_count), buffers, children);
    env->DeleteLocalRef(format);
    if (extension != nullptr)
        env->DeleteLocalRef(extension);
    env->DeleteLocalRef(buffers);
    env->DeleteLocalRef(children);
    return column;
}

// Reads an ArrowColumn the Java side built into an ArrowOwnedArray, copying its buffers. False
// with an exception pending on failure.
bool readArrowColumn(JNIEnv * env, const ArrowColumnClass & classes, jobject column, ArrowOwnedArray & out, int depth)
{
    if (column == nullptr || depth > kMaxArrowDepth)
    {
        throwNative(env, column == nullptr ? "an Arrow result column is null" : "an Arrow result is nested too deep");
        return false;
    }
    auto format = static_cast<jstring>(env->GetObjectField(column, classes.format));
    if (format == nullptr)
    {
        throwNative(env, "an Arrow result column has no format");
        return false;
    }
    const char * chars = env->GetStringUTFChars(format, nullptr);
    if (chars == nullptr)
        return false;
    out.format = chars;
    env->ReleaseStringUTFChars(format, chars);
    env->DeleteLocalRef(format);
    out.nullable = env->GetBooleanField(column, classes.nullable) == JNI_TRUE;
    out.length = env->GetIntField(column, classes.length);
    out.offset = env->GetIntField(column, classes.offset);
    out.null_count = env->GetIntField(column, classes.null_count);

    auto buffers = static_cast<jobjectArray>(env->GetObjectField(column, classes.buffers));
    const jsize buffer_count = buffers == nullptr ? 0 : env->GetArrayLength(buffers);
    out.buffers.resize(static_cast<size_t>(buffer_count));
    for (jsize i = 0; i < buffer_count; ++i)
    {
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(buffers, i));
        if (bytes == nullptr)
            continue;  // absent
        const jsize size = env->GetArrayLength(bytes);
        ArrowOwnedArray::Buffer & buffer = out.buffers[static_cast<size_t>(i)];
        buffer.present = true;
        buffer.bytes.resize(static_cast<size_t>(size));
        if (size > 0)
            env->GetByteArrayRegion(bytes, 0, size, reinterpret_cast<jbyte *>(buffer.bytes.data()));
        env->DeleteLocalRef(bytes);
    }
    if (buffers != nullptr)
        env->DeleteLocalRef(buffers);

    auto children = static_cast<jobjectArray>(env->GetObjectField(column, classes.children));
    const jsize child_count = children == nullptr ? 0 : env->GetArrayLength(children);
    out.children.resize(static_cast<size_t>(child_count));
    for (jsize i = 0; i < child_count; ++i)
    {
        jobject child = env->GetObjectArrayElement(children, i);
        const bool read = readArrowColumn(env, classes, child, out.children[static_cast<size_t>(i)], depth + 1);
        if (child != nullptr)
            env->DeleteLocalRef(child);
        if (!read)
            return false;
    }
    if (children != nullptr)
        env->DeleteLocalRef(children);
    return !env->ExceptionCheck();
}

bool hasNul(const std::string & text)
{
    return text.find('\0') != std::string::npos;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_chdb_internal_ChdbNative_scalarFunctionsAvailable(JNIEnv *, jclass)
{
    const OptionalApi & api = optionalApi();
    return api.create_scalar_function != nullptr && api.drop_scalar_function != nullptr ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_createScalarFunction(
    JNIEnv * env,
    jclass,
    jlong connection_id,
    jbyteArray name_bytes,
    jobjectArray argument_type_bytes,
    jbyteArray return_type_bytes,
    jint flags,
    jobject callback)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        // Optional symbol, from v26.11.2-rc.3. The Java side checks scalarFunctionsAvailable()
        // first and says which release has it; this is the backstop.
        const auto create = optionalApi().create_scalar_function;
        if (create == nullptr)
        {
            throwNative(env, "this libchdb does not export chdb_create_scalar_function, which chdb-core v26.11.2-rc.3 added");
            return;
        }
        const uint32_t known = kScalarFunctionVolatile | kScalarFunctionSpecialNullHandling | kScalarFunctionBinaryStrings;
        if (callback == nullptr || (static_cast<uint32_t>(flags) & ~known) != 0)
        {
            throwNative(env, callback == nullptr ? "the scalar function callback is null" : "invalid scalar function flags");
            return;
        }
        auto connection = requireConnection(env, connection_id);
        if (!connection)
            return;

        std::string name;
        std::string return_type;
        std::vector<std::string> argument_types;
        if (!toBytes(env, name_bytes, name) || !toBytes(env, return_type_bytes, return_type)
            || !toBytesVector(env, argument_type_bytes, argument_types))
            return;
        bool valid = !name.empty() && !hasNul(name) && !return_type.empty() && !hasNul(return_type);
        for (const auto & type : argument_types)
            valid = valid && !type.empty() && !hasNul(type);
        if (!valid)
        {
            throwNative(env, "a scalar function name or type is empty or contains a NUL byte");
            return;
        }

        auto state = std::make_unique<ScalarFunctionState>();
        if (env->GetJavaVM(&state->vm) != JNI_OK)
        {
            throwNative(env, "cannot reach the JVM to register a scalar function");
            return;
        }
        jclass base = env->FindClass("org/chdb/internal/ScalarFunctionCallback");
        if (base == nullptr)
            return;
        state->invoke = env->GetMethodID(base, "invoke", "(JJJJ)[B");
        state->destroyed = env->GetMethodID(base, "destroyed", "()V");
        env->DeleteLocalRef(base);
        // Looked up here, on a Java thread, for the reason ScalarFunctionState gives: the
        // callbacks that use it run where FindClass may not see the driver.
        if (state->invoke == nullptr || state->destroyed == nullptr || arrowColumnClass(env) == nullptr)
            return;

        std::vector<const char *> type_pointers;
        type_pointers.reserve(argument_types.size());
        for (const auto & type : argument_types)
            type_pointers.push_back(type.c_str());
        ScalarFunctionOptionsV1 options{};
        options.struct_size = sizeof(options);
        options.argument_types = type_pointers.empty() ? nullptr : type_pointers.data();
        options.argument_count = type_pointers.size();
        options.return_type = return_type.c_str();
        options.flags = static_cast<uint32_t>(flags);
        options.callback = callScalarFunction;
        options.user_data = state.get();
        options.destroy = destroyScalarFunction;

        state->callback = env->NewGlobalRef(callback);
        if (state->callback == nullptr)
        {
            throwOutOfMemory(env, "out of memory registering a scalar function");
            return;
        }
        chdb_result * raw = nullptr;
        bool closed = false;
        {
            std::lock_guard<std::mutex> lock(connection->mutex);
            closed = connection->conn == nullptr;
            if (!closed)
                raw = create(*connection->conn, name.c_str(), &options);
        }
        std::unique_ptr<chdb_result, decltype(&chdb_destroy_query_result)> result(raw, &chdb_destroy_query_result);
        const std::string error
            = closed ? std::string("the connection was closed before the function could be registered") : resultError(result.get());
        if (!error.empty())
        {
            // A failed registration transfers nothing: the state is still the shim's to free.
            env->DeleteGlobalRef(state->callback);
            throwNative(env, error);
            return;
        }
        // chDB owns it now, and hands it back through destroyScalarFunction.
        state.release();
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory registering a scalar function");
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("scalar function registration failed: ") + e.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_dropScalarFunction(JNIEnv * env, jclass, jbyteArray name_bytes)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return;
        const auto drop = optionalApi().drop_scalar_function;
        if (drop == nullptr)
        {
            throwNative(env, "this libchdb does not export chdb_drop_scalar_function, which chdb-core v26.11.2-rc.3 added");
            return;
        }
        std::string name;
        if (!toBytes(env, name_bytes, name))
            return;
        if (name.empty() || hasNul(name))
        {
            throwNative(env, "a scalar function name is empty or contains a NUL byte");
            return;
        }
        // No connection: registrations outlive every connection, and chdb.h lets this one be NULL.
        // chDB may destroy the function inside this call, which upcalls Java on this thread.
        std::unique_ptr<chdb_result, decltype(&chdb_destroy_query_result)> result(
            drop(nullptr, name.c_str()), &chdb_destroy_query_result);
        const std::string error = resultError(result.get());
        if (!error.empty())
            throwNative(env, error);
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("dropping the scalar function failed: ") + e.what());
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_chdb_internal_ChdbNative_copyArrowArray(JNIEnv * env, jclass, jlong schema_address, jlong array_address)
{
    try
    {
        if (schema_address == 0 || array_address == 0)
        {
            throwNative(env, "Arrow schema or array address is null");
            return nullptr;
        }
        const ArrowColumnClass * classes = arrowColumnClass(env);
        if (classes == nullptr)
            return nullptr;
        const auto * schema = reinterpret_cast<const ArrowSchema *>(static_cast<uintptr_t>(schema_address));
        const auto * array = reinterpret_cast<const ArrowArray *>(static_cast<uintptr_t>(array_address));
        if (schema->release == nullptr || array->release == nullptr)
        {
            throwNative(env, "the Arrow array was already released");
            return nullptr;
        }
        return copyArrowColumn(env, *classes, *schema, *array, 0);
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory copying an Arrow array");
        return nullptr;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("copying the Arrow array failed: ") + e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_chdb_internal_ChdbNative_exportArrowArray(
    JNIEnv * env, jclass, jobject column, jlong schema_address, jlong array_address)
{
    try
    {
        if (schema_address == 0 || array_address == 0)
        {
            throwNative(env, "Arrow schema or array address is null");
            return;
        }
        const ArrowColumnClass * classes = arrowColumnClass(env);
        if (classes == nullptr)
            return;
        auto * schema = reinterpret_cast<ArrowSchema *>(static_cast<uintptr_t>(schema_address));
        auto * array = reinterpret_cast<ArrowArray *>(static_cast<uintptr_t>(array_address));
        if (schema->release != nullptr || array->release != nullptr)
        {
            throwNative(env, "the Arrow result was already filled");
            return;
        }
        ArrowOwnedArray owned;
        if (!readArrowColumn(env, *classes, column, owned, 0))
            return;
        std::string error;
        if (!exportArrowArray(std::move(owned), schema, array, error))
            throwNative(env, error);
    }
    catch (const std::bad_alloc &)
    {
        throwOutOfMemory(env, "out of memory exporting an Arrow array");
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("exporting the Arrow array failed: ") + e.what());
    }
}

// ====================================================================== diagnostics

extern "C" JNIEXPORT jlong JNICALL
Java_org_chdb_internal_ChdbNative_openHandleCount(JNIEnv *, jclass, jint kind)
{
    return static_cast<jlong>(HandleRegistry::instance().openCount(static_cast<int32_t>(kind)));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_chdb_internal_ChdbNative_shutdown(JNIEnv * env, jclass)
{
    try
    {
        if (refuseInsideScalarFunction(env))
            return 1;
        // Optional symbol, like the classifier. 2 means "this engine has no chdb_shutdown",
        // which is not a failure: skipping it is as safe as it always was for a process
        // that simply exits.
        const auto shutdown_fn = optionalApi().shutdown;
        if (shutdown_fn == nullptr)
            return 2;
        return shutdown_fn() == CHDBSuccess ? 0 : 1;
    }
    catch (const std::exception & e)
    {
        throwNative(env, std::string("chdb_shutdown failed: ") + e.what());
        return 1;
    }
}
