// Sanitizer harness for the shim's standalone logic.
//
// Why this exists rather than running the JDBC suite under ASan: ASan replaces malloc for the
// whole process, and the released libchdb has its own allocator. Preloading ASan into a JVM
// that loads a release engine crashes -- inside libchdb with the JIT disabled, inside C2 with
// it enabled. Covering the engine's allocations needs a sanitizer build of chdb-core, which
// upstream does not publish (work plan section 5.11 anticipates exactly that).
//
// So ASan is pointed at the parts of the shim that can be exercised without either a JVM or
// the engine, which is where its pointer arithmetic and lifetime logic live:
//
//   - The handle registry, which is the mechanism that turns a use-after-close into an
//     exception instead of a dereference.
//   - The signal guard's snapshot and restore.
//   - The scalar function data path: how many bytes of each argument buffer are copied, and
//     result arrays that chDB frees through their release callbacks.
//
// UBSan covers the whole JDBC suite separately, in a real JVM against the real engine, because
// it does not intercept allocation and so coexists with both.
//
// No test framework, on purpose: this links two translation units and a header, and adding a
// dependency to run twenty assertions would be the larger cost.

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "chdb_jni_functions.h"
#include "chdb_jni_handles.h"
#include "chdb_jni_signals.h"

using namespace chdb_jni;

namespace
{

int failures = 0;
int checks = 0;

void check(bool condition, const std::string & what)
{
    ++checks;
    if (!condition)
    {
        ++failures;
        std::printf("FAIL  %s\n", what.c_str());
    }
}

void checkEqual(int64_t actual, int64_t expected, const std::string & what)
{
    ++checks;
    if (actual != expected)
    {
        ++failures;
        std::printf("FAIL  %s: got %lld, expected %lld\n", what.c_str(),
                    static_cast<long long>(actual), static_cast<long long>(expected));
    }
}

// ---------------------------------------------------------------- handle registry

struct TestHandle : HandleBase
{
    explicit TestHandle(HandleKind kind, std::atomic<int> * destroyed_counter)
        : HandleBase(kind), destroyed(destroyed_counter)
    {
    }

    ~TestHandle() override
    {
        if (destroyed != nullptr)
            destroyed->fetch_add(1);
    }

    std::atomic<int> * destroyed;
};

void testHandleRegistry()
{
    auto & registry = HandleRegistry::instance();
    const int64_t connections_before = registry.openCount(kKindConnection);

    std::atomic<int> destroyed{0};
    const int64_t id = registry.insert(std::make_shared<TestHandle>(kKindConnection, &destroyed));

    check(id > 0, "ids are positive");
    checkEqual(registry.openCount(kKindConnection), connections_before + 1, "count after insert");
    check(registry.get(id, kKindConnection) != nullptr, "a live id resolves");

    // The kind is part of the identity: a result id must not resolve as a connection, or a
    // handle would be reinterpreted as the wrong type.
    check(registry.get(id, kKindResult) == nullptr, "wrong kind does not resolve");
    check(registry.get(id, kKindRowBinary) == nullptr, "wrong kind does not resolve (stream)");

    // Ids never seen, and ids that cannot exist.
    check(registry.get(id + 1000000, kKindConnection) == nullptr, "unknown id does not resolve");
    check(registry.get(0, kKindConnection) == nullptr, "id 0 does not resolve");
    check(registry.get(-1, kKindConnection) == nullptr, "negative id does not resolve");
    check(registry.get(INT64_MAX, kKindConnection) == nullptr, "INT64_MAX does not resolve");

    // Removing returns the handle once and only once. That is what makes close idempotent
    // without a second lookup, and what keeps a double close from double-freeing.
    auto removed = registry.remove(id, kKindConnection);
    check(removed != nullptr, "remove returns the handle");
    check(registry.remove(id, kKindConnection) == nullptr, "second remove returns nothing");
    check(registry.get(id, kKindConnection) == nullptr, "a removed id does not resolve");
    checkEqual(registry.openCount(kKindConnection), connections_before, "count after remove");

    // The shared_ptr the caller still holds keeps it alive, which is what lets an in-flight
    // call finish while another thread closes the same handle.
    checkEqual(destroyed.load(), 0, "still alive while a reference is held");
    removed.reset();
    checkEqual(destroyed.load(), 1, "destroyed when the last reference goes");

    // Ids are not reused, so a stale id can never resolve to a later handle. Without this a
    // use-after-close would eventually read a live object of the right shape.
    std::vector<int64_t> ids;
    for (int i = 0; i < 64; ++i)
        ids.push_back(registry.insert(std::make_shared<TestHandle>(kKindResult, nullptr)));
    for (int64_t used : ids)
        registry.remove(used, kKindResult);
    const int64_t after = registry.insert(std::make_shared<TestHandle>(kKindResult, nullptr));
    for (int64_t used : ids)
        check(after != used, "ids are not reused");
    registry.remove(after, kKindResult);

    checkEqual(registry.openCount(kKindResult), 0, "result count back to zero");
}

void testHandleRegistryConcurrency()
{
    auto & registry = HandleRegistry::instance();
    constexpr int kThreads = 8;
    constexpr int kPerThread = 500;

    std::atomic<int> resolved{0};
    std::atomic<int> missed{0};
    std::vector<std::thread> threads;

    // Insert, look up and remove from several threads at once. ASan and TSan aside, the
    // property being checked is that no thread ever sees another's handle as its own and the
    // count returns to zero.
    for (int t = 0; t < kThreads; ++t)
    {
        threads.emplace_back([&registry, &resolved, &missed] {
            for (int i = 0; i < kPerThread; ++i)
            {
                const int64_t id
                    = registry.insert(std::make_shared<TestHandle>(kKindRowBinary, nullptr));
                auto found = registry.get(id, kKindRowBinary);
                if (found)
                    ++resolved;
                else
                    ++missed;
                registry.remove(id, kKindRowBinary);
                // A removed id must stay gone even while other threads are inserting.
                if (registry.get(id, kKindRowBinary) != nullptr)
                    ++missed;
            }
        });
    }
    for (auto & thread : threads)
        thread.join();

    checkEqual(resolved.load(), kThreads * kPerThread, "every handle resolved on its own thread");
    checkEqual(missed.load(), 0, "no handle was missed or resurrected");
    checkEqual(registry.openCount(kKindRowBinary), 0, "stream count back to zero");
}

// ---------------------------------------------------------------- signal guard

void testSignalGuard()
{
    check(!guardedSignals().empty(), "the guarded set is not empty");

    // Every signal upstream's chdb_reset_signal_handlers() touches has to be guarded, or the
    // shim would restore only part of what chDB clobbers.
    const int upstream[] = {SIGABRT, SIGSEGV, SIGILL, SIGBUS, SIGSYS, SIGFPE, SIGTSTP, SIGTRAP};
    for (int signum : upstream)
    {
        bool guarded = false;
        for (int candidate : guardedSignals())
            if (candidate == signum)
                guarded = true;
        check(guarded, std::string("guards ") + signalName(signum));
        check(std::strcmp(signalName(signum), "SIG?") != 0,
              std::string("names signal ") + std::to_string(signum));
    }

    check(!describeSignalDispositions().empty(), "dispositions describe as non-empty");

    // Install a handler, let the guard clobber it the way chDB would, and check it comes back.
    struct sigaction installed;
    std::memset(&installed, 0, sizeof(installed));
    installed.sa_handler = [](int) {};
    sigemptyset(&installed.sa_mask);
    installed.sa_flags = 0;

    struct sigaction original;
    std::memset(&original, 0, sizeof(original));
    // SIGUSR2 rather than a crash signal: this harness has no JVM to keep alive, but breaking
    // the test process's own SIGSEGV handling would make a failure unreadable.
    sigaction(SIGUSR2, &installed, &original);

    {
        SignalGuard guard;
        struct sigaction defaulted;
        std::memset(&defaulted, 0, sizeof(defaulted));
        defaulted.sa_handler = SIG_DFL;
        sigemptyset(&defaulted.sa_mask);
        defaulted.sa_flags = 0;
        sigaction(SIGUSR2, &defaulted, nullptr);

        const std::vector<int> restored = guard.restore();
        bool reported = false;
        for (int signum : restored)
            if (signum == SIGUSR2)
                reported = true;
        check(reported, "the guard reports the signal it restored");

        struct sigaction now;
        std::memset(&now, 0, sizeof(now));
        sigaction(SIGUSR2, nullptr, &now);
        check(now.sa_handler == installed.sa_handler, "the handler was put back");

        // Idempotent: a second restore has nothing to do, which is why the destructor calling
        // it again is harmless.
        check(guard.restore().empty(), "restore is idempotent");
    }

    // A guard that changes nothing must report nothing.
    {
        SignalGuard guard;
        check(guard.restore().empty(), "an untouched guard restores nothing");
    }

    // Re-installing the same disposition must not count as a change.
    //
    // The case this pins is a Linux one. glibc sets SA_RESTORER on every sigaction() it
    // performs, so a signal sitting at SIG_DFL with no flags reads back with SA_RESTORER after
    // anything -- chDB's reset included -- sets it to SIG_DFL again. Restoring the original
    // goes through glibc too and sets the flag again, so a guard that compared it would report
    // the signal as clobbered forever while the disposition never actually changed.
    //
    // On macOS there is no such flag and this passes trivially, which is exactly why it took
    // CI on Linux to find the bug.
    {
        struct sigaction defaulted;
        std::memset(&defaulted, 0, sizeof(defaulted));
        defaulted.sa_handler = SIG_DFL;
        sigemptyset(&defaulted.sa_mask);
        defaulted.sa_flags = 0;
        sigaction(SIGUSR2, &defaulted, nullptr);

        SignalGuard guard;
        // Exactly what chdb_reset_signal_handlers() does: set SIG_DFL over SIG_DFL.
        sigaction(SIGUSR2, &defaulted, nullptr);
        const std::vector<int> restored = guard.restore();
        for (int signum : restored)
            check(signum != SIGUSR2,
                  "re-installing SIG_DFL over SIG_DFL must not read as a change"
                  " (libc-set flags such as SA_RESTORER are not part of the disposition)");
        check(restored.empty(), "no signal should have needed restoring");
    }

    // And the description must agree with the comparison, or a caller diffing it across a chDB
    // call would see a difference the guard says is not there.
    {
        struct sigaction defaulted;
        std::memset(&defaulted, 0, sizeof(defaulted));
        defaulted.sa_handler = SIG_DFL;
        sigemptyset(&defaulted.sa_mask);
        defaulted.sa_flags = 0;
        sigaction(SIGUSR2, &defaulted, nullptr);

        const std::string before = describeSignalDispositions();
        sigaction(SIGUSR2, &defaulted, nullptr);
        check(describeSignalDispositions() == before,
              "the disposition report must not change when nothing behavioural did");
    }

    sigaction(SIGUSR2, &original, nullptr);
}


// ---------------------------------------------------------------- scalar function data

// An argument array as a producer lays it out, for arrowBufferExtents to measure. Nothing here
// is released: the extents only read the structs.
struct TestArray
{
    ArrowSchema schema{};
    ArrowArray array{};
    std::vector<const void *> buffers;

    TestArray(const char * format, int64_t length, int64_t offset, std::vector<const void *> with)
        : buffers(std::move(with))
    {
        schema.format = format;
        array.length = length;
        array.offset = offset;
        array.n_buffers = static_cast<int64_t>(buffers.size());
        array.buffers = buffers.empty() ? nullptr : buffers.data();
    }
};

std::vector<ArrowBufferExtent> extentsOf(const TestArray & test, std::string & error)
{
    std::vector<ArrowBufferExtent> extents;
    error.clear();
    if (!arrowBufferExtents(test.schema, test.array, extents, error))
        extents.clear();
    return extents;
}

void testArrowBufferExtents()
{
    std::string error;
    const uint8_t bits[4] = {0xff, 0xff, 0xff, 0xff};
    const int64_t longs[8] = {0};

    // Fixed width: offset plus length slots of the value's size, the bitmap rounded up to bytes.
    {
        TestArray test("l", 5, 2, {bits, longs});
        auto extents = extentsOf(test, error);
        checkEqual(static_cast<int64_t>(extents.size()), 2, "int64 has two buffers");
        if (extents.size() == 2)
        {
            checkEqual(static_cast<int64_t>(extents[0].size), 1, "bitmap of 7 slots is one byte");
            checkEqual(static_cast<int64_t>(extents[1].size), 7 * 8, "7 slots of 8 bytes");
        }
    }
    // An absent validity bitmap is reported as absent, not sized.
    {
        TestArray test("i", 3, 0, {nullptr, longs});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[0].data == nullptr && extents[0].size == 0, "absent bitmap");
    }
    // The widths the format grammar spells out rather than names.
    const std::pair<const char *, int64_t> widths[] = {
        {"tdD", 4}, {"tsn:UTC", 8}, {"tss:", 8}, {"d:18,4", 16}, {"d:76,20,256", 32}, {"d:9,-2", 16}, {"w:16", 16}, {"w:3", 3}};
    for (const auto & width : widths)
    {
        TestArray test(width.first, 1, 0, {nullptr, longs});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[1].size == static_cast<size_t>(width.second),
              std::string("width of ") + width.first);
    }
    // Variable width: the data extent is where the last slot's offset ends.
    {
        const int32_t offsets[] = {0, 3, 3, 10};
        const char data[] = "abcdefghij";
        TestArray test("u", 2, 1, {nullptr, offsets, data});
        auto extents = extentsOf(test, error);
        check(extents.size() == 3, "utf8 has three buffers");
        if (extents.size() == 3)
        {
            checkEqual(static_cast<int64_t>(extents[1].size), 4 * 4, "offsets for offset + length + 1 slots");
            checkEqual(static_cast<int64_t>(extents[2].size), 10, "data up to the last offset");
        }
    }
    {
        const int64_t offsets[] = {0, 2};
        TestArray test("Z", 1, 0, {nullptr, offsets, "xy"});
        auto extents = extentsOf(test, error);
        check(extents.size() == 3 && extents[1].size == 16 && extents[2].size == 2, "large binary");
    }
    // A list measures its offsets, not its child, which has a length of its own.
    {
        const int32_t offsets[] = {0, 2, 5};
        TestArray test("+l", 2, 0, {nullptr, offsets});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[1].size == 12, "list offsets");
    }
    {
        TestArray test("+s", 9, 0, {bits});
        auto extents = extentsOf(test, error);
        check(extents.size() == 1 && extents[0].size == 2, "struct bitmap of 9 slots is two bytes");
    }
    {
        TestArray test("b", 9, 0, {nullptr, bits});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[1].size == 2, "bool values are a bitmap too");
    }
    // Zero rows of strings may come with no offsets at all.
    {
        TestArray test("u", 0, 0, {nullptr, nullptr, nullptr});
        auto extents = extentsOf(test, error);
        check(extents.size() == 3 && extents[2].size == 0, "an empty string array without offsets");
    }

    // What is refused, rather than measured wrongly.
    const char * refused[] = {"+ud:0,1", "vu", "+r", "w:a", "w:", "d:a,2", "d:10,2,100", "?"};
    for (const char * format : refused)
    {
        TestArray test(format, 1, 0, {nullptr, longs});
        check(extentsOf(test, error).empty() && !error.empty(), std::string("refuses ") + format);
    }
    {
        TestArray test("l", 1, 0, {nullptr, longs, longs});
        check(extentsOf(test, error).empty() && !error.empty(), "refuses a buffer count the format does not have");
    }
    {
        TestArray test("u", 2, 0, {nullptr, nullptr, nullptr});
        check(extentsOf(test, error).empty() && !error.empty(), "refuses rows of strings without offsets");
    }
    {
        ArrowSchema dictionary{};
        TestArray test("i", 1, 0, {nullptr, longs});
        test.schema.dictionary = &dictionary;
        check(extentsOf(test, error).empty() && !error.empty(), "refuses a dictionary");
    }
    {
        TestArray test("l", -1, 0, {nullptr, longs});
        check(extentsOf(test, error).empty() && !error.empty(), "refuses a negative length");
    }
}

void testArrowExtensionName()
{
    // int32 count, then key and value, each an int32 length and its bytes.
    std::string metadata;
    auto put = [&metadata](const std::string & text)
    {
        const int32_t length = static_cast<int32_t>(text.size());
        metadata.append(reinterpret_cast<const char *>(&length), sizeof(length));
        metadata += text;
    };
    const int32_t count = 2;
    metadata.append(reinterpret_cast<const char *>(&count), sizeof(count));
    put("PARQUET:logical_type");
    put("UUID");
    put("ARROW:extension:name");
    put("arrow.uuid");
    check(arrowExtensionName(metadata.data()) == "arrow.uuid", "reads the extension name");
    check(arrowExtensionName(nullptr).empty(), "no metadata, no extension");

    // Only the whole key counts: neither a longer key that starts with it nor a shorter one.
    std::string near;
    auto putNear = [&near](const std::string & text)
    {
        const int32_t length = static_cast<int32_t>(text.size());
        near.append(reinterpret_cast<const char *>(&length), sizeof(length));
        near += text;
    };
    near.append(reinterpret_cast<const char *>(&count), sizeof(count));
    putNear("ARROW:extension:names");
    putNear("x");
    putNear("ARROW:extension:nam");
    putNear("y");
    check(arrowExtensionName(near.data()).empty(), "a key is matched whole");

    const int32_t none = 0;
    check(arrowExtensionName(reinterpret_cast<const char *>(&none)).empty(), "metadata with no entries");
}

ArrowOwnedArray ownedInt64(std::vector<int64_t> values)
{
    ArrowOwnedArray array;
    array.format = "l";
    array.length = static_cast<int64_t>(values.size());
    array.buffers.resize(2);
    array.buffers[1].present = true;
    array.buffers[1].bytes.resize(values.size() * sizeof(int64_t));
    // An empty vector's data() may be null, and memcpy from null is undefined even for no bytes.
    if (!values.empty())
        std::memcpy(array.buffers[1].bytes.data(), values.data(), array.buffers[1].bytes.size());
    return array;
}

void testExportArrowArray()
{
    std::string error;

    // A flat array: the receiver reads it, then releases it, which frees everything (ASan and
    // LSan are the assertion for the latter).
    {
        ArrowSchema schema{};
        ArrowArray array{};
        check(exportArrowArray(ownedInt64({7, -8, 9}), &schema, &array, error), "exports int64");
        check(std::strcmp(schema.format, "l") == 0 && array.length == 3 && array.n_buffers == 2, "int64 shape");
        check(array.buffers[0] == nullptr, "no validity bitmap was given, none is exported");
        int64_t second = 0;
        std::memcpy(&second, static_cast<const uint8_t *>(array.buffers[1]) + sizeof(int64_t), sizeof(second));
        checkEqual(second, -8, "the values are the ones given");
        schema.release(&schema);
        array.release(&array);
        check(schema.release == nullptr && array.release == nullptr, "release marks the structs released");
    }

    // A map: children named the way Arrow names them, and a child the receiver moved out is
    // left to the receiver when the parent is released.
    {
        ArrowOwnedArray entries;
        entries.format = "+s";
        entries.length = 2;
        entries.buffers.resize(1);
        ArrowOwnedArray keys = ownedInt64({1, 2});
        ArrowOwnedArray values = ownedInt64({10, 20});
        values.nullable = true;
        entries.children.push_back(std::move(keys));
        entries.children.push_back(std::move(values));
        ArrowOwnedArray map;
        map.format = "+m";
        map.length = 1;
        map.buffers.resize(2);
        map.buffers[1].present = true;
        map.buffers[1].bytes.resize(2 * sizeof(int32_t));
        const int32_t offsets[] = {0, 2};
        std::memcpy(map.buffers[1].bytes.data(), offsets, sizeof(offsets));
        map.children.push_back(std::move(entries));

        ArrowSchema schema{};
        ArrowArray array{};
        check(exportArrowArray(std::move(map), &schema, &array, error), "exports a map");
        check(schema.n_children == 1 && std::strcmp(schema.children[0]->name, "entries") == 0, "entries is named");
        check(std::strcmp(schema.children[0]->children[0]->name, "key") == 0
                  && std::strcmp(schema.children[0]->children[1]->name, "value") == 0,
              "key and value are named");
        check((schema.children[0]->children[0]->flags & ARROW_FLAG_NULLABLE) == 0
                  && (schema.children[0]->children[1]->flags & ARROW_FLAG_NULLABLE) != 0,
              "nullability is what was given");

        // Move the entries out, as C Data allows, and release them separately.
        ArrowArray moved = *array.children[0];
        array.children[0]->release = nullptr;
        array.release(&array);
        check(moved.release != nullptr, "the moved child is still alive");
        moved.release(&moved);
        schema.release(&schema);
    }

    // Structs are named by position.
    {
        ArrowOwnedArray tuple;
        tuple.format = "+s";
        tuple.length = 1;
        tuple.buffers.resize(1);
        tuple.children.push_back(ownedInt64({1}));
        tuple.children.push_back(ownedInt64({2}));
        ArrowSchema schema{};
        ArrowArray array{};
        check(exportArrowArray(std::move(tuple), &schema, &array, error), "exports a struct");
        check(std::strcmp(schema.children[0]->name, "1") == 0 && std::strcmp(schema.children[1]->name, "2") == 0,
              "struct fields are named by position");
        schema.release(&schema);
        array.release(&array);
    }

    // What cannot be described is refused, and leaves the structs as they were.
    auto refused = [&error](ArrowOwnedArray owned, const char * what)
    {
        ArrowSchema schema{};
        ArrowArray array{};
        const bool exported = exportArrowArray(std::move(owned), &schema, &array, error);
        check(!exported && !error.empty() && schema.release == nullptr && array.release == nullptr,
              std::string("refuses ") + what);
    };
    {
        ArrowOwnedArray wrong = ownedInt64({1});
        wrong.buffers.resize(3);
        refused(std::move(wrong), "a buffer count the format does not have");
    }
    {
        ArrowOwnedArray wrong = ownedInt64({1});
        wrong.format = "+ud:0";
        refused(std::move(wrong), "a format it does not export");
    }
    {
        ArrowOwnedArray wrong = ownedInt64({1});
        wrong.null_count = 2;
        refused(std::move(wrong), "more nulls than rows");
    }
    {
        ArrowOwnedArray wrong;
        wrong.format = "+l";
        wrong.length = 0;
        wrong.buffers.resize(2);
        refused(std::move(wrong), "a list without its child");
    }
}

void testWriteErrorMessage()
{
    char buffer[8];
    writeErrorMessage("short", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "short") == 0, "a message that fits is copied whole");

    writeErrorMessage("much too long", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "much to") == 0, "a long one is cut to size - 1 bytes");

    // Cut at 7 bytes, "aaaaaa\xc3\xa9!" would end in the first half of the e-acute.
    std::memset(buffer, 'x', sizeof(buffer));
    writeErrorMessage("aaaaaa\xc3\xa9!", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "aaaaaa") == 0, "the cut does not split a UTF-8 character");

    // The same at the other character widths: three bytes (the euro sign) and four (an emoji).
    writeErrorMessage("abcdef\xe2\x82\xac", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "abcdef") == 0, "a three-byte character is not split");
    writeErrorMessage("abcde\xf0\x9f\x98\x80", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "abcde") == 0, "a four-byte character is not split");
    writeErrorMessage("abc\xf0\x9f\x98\x80", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "abc\xf0\x9f\x98\x80") == 0, "a character that fits is kept whole");

    // Exactly size - 1 bytes fit; one more is cut.
    writeErrorMessage("1234567", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "1234567") == 0, "size - 1 bytes fit");
    writeErrorMessage("12345678", buffer, sizeof(buffer));
    check(std::strcmp(buffer, "1234567") == 0, "size bytes do not");

    char two[2] = {'x', 'x'};
    writeErrorMessage("\xc3\xa9", two, sizeof(two));
    check(two[0] == '\0', "no room for a whole character leaves the message empty, not half of one");

    char one[1] = {'x'};
    writeErrorMessage("anything", one, sizeof(one));
    check(one[0] == '\0', "a one-byte buffer gets the terminator");
    writeErrorMessage("anything", nullptr, 0);
}

void testArrowLayoutEdges()
{
    std::string error;
    const uint8_t bits[4] = {0xff, 0xff, 0xff, 0xff};
    const int64_t longs[8] = {0};

    // The rest of the fixed widths: half floats, times, dates in milliseconds, durations, intervals,
    // a timestamp without a zone, and decimals whose width is named.
    const std::pair<const char *, int64_t> widths[] = {
        {"e", 2}, {"tts", 4}, {"ttm", 4}, {"ttu", 8}, {"ttn", 8}, {"tdm", 8}, {"tDs", 8}, {"tDn", 8},
        {"tiM", 4}, {"tiD", 8}, {"tin", 16}, {"tsu:", 8}, {"d:9,2,32", 4}, {"d:18,2,64", 8}, {"d:38,10,128", 16}};
    for (const auto & width : widths)
    {
        TestArray test(width.first, 2, 1, {nullptr, longs});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[1].size == static_cast<size_t>(3 * width.second),
              std::string("offset plus length slots of ") + width.first);
    }
    // A bitmap of exactly eight slots is one byte, not two.
    {
        TestArray test("b", 8, 0, {bits, bits});
        auto extents = extentsOf(test, error);
        check(extents.size() == 2 && extents[0].size == 1 && extents[1].size == 1, "eight bits are one byte");
    }
    // The null type has no buffers at all.
    {
        TestArray test("n", 5, 0, {});
        check(extentsOf(test, error).empty() && error.empty(), "a null array has no buffers");
    }
    // 64-bit offsets, for a large list and, with an offset, for large text.
    {
        const int64_t offsets[] = {0, 1, 4, 6};
        TestArray list("+L", 2, 1, {nullptr, offsets});
        auto extents = extentsOf(list, error);
        check(extents.size() == 2 && extents[1].size == 4 * 8, "large list offsets");
        TestArray text("U", 2, 1, {nullptr, offsets, "abcdef"});
        extents = extentsOf(text, error);
        check(extents.size() == 3 && extents[1].size == 4 * 8 && extents[2].size == 6, "large text ends at its last offset");
    }
    // A fixed-size list has a bitmap and no offsets; its child carries the values.
    {
        TestArray test("+w:3", 4, 0, {bits});
        auto extents = extentsOf(test, error);
        check(extents.size() == 1 && extents[0].size == 1, "fixed-size list");
    }
    const char * refused[] = {"+w:0", "w:0", "d:0,2", "tsx:UTC", "ts", "tDx", "tiX", "d:10"};
    for (const char * format : refused)
    {
        TestArray test(format, 1, 0, {nullptr, longs});
        check(extentsOf(test, error).empty() && !error.empty(), std::string("refuses ") + format);
    }
    {
        TestArray test("l", int64_t{1} << 41, 0, {nullptr, longs});
        check(extentsOf(test, error).empty() && !error.empty(), "refuses a length no batch has");
    }

    // Exports. A batch of no rows: an empty data buffer may be exported as a null pointer, which
    // C Data allows for a buffer of zero bytes, and still releases cleanly.
    {
        ArrowOwnedArray empty;
        empty.format = "u";
        empty.buffers.resize(3);
        empty.buffers[1].present = true;
        empty.buffers[1].bytes.assign(sizeof(int32_t), 0);
        empty.buffers[2].present = true;
        ArrowSchema schema{};
        ArrowArray array{};
        check(exportArrowArray(std::move(empty), &schema, &array, error), "exports no rows of text");
        check(array.length == 0 && array.n_buffers == 3 && array.buffers[1] != nullptr, "the one offset is there");
        schema.release(&schema);
        array.release(&array);
    }
    // A list of tuples: "item", then the fields by position; and a fixed-size list's child.
    {
        ArrowOwnedArray tuple;
        tuple.format = "+s";
        tuple.length = 2;
        tuple.buffers.resize(1);
        tuple.children.push_back(ownedInt64({1, 2}));
        tuple.children.push_back(ownedInt64({3, 4}));
        ArrowOwnedArray list;
        list.format = "+l";
        list.length = 1;
        list.buffers.resize(2);
        list.buffers[1].present = true;
        const int32_t offsets[] = {0, 2};
        list.buffers[1].bytes.assign(reinterpret_cast<const uint8_t *>(offsets), reinterpret_cast<const uint8_t *>(offsets) + sizeof(offsets));
        list.children.push_back(std::move(tuple));
        ArrowSchema schema{};
        ArrowArray array{};
        check(exportArrowArray(std::move(list), &schema, &array, error), "exports a list of tuples");
        const ArrowSchema * item = schema.children[0];
        check(std::strcmp(item->name, "item") == 0 && item->n_children == 2 && std::strcmp(item->children[1]->name, "2") == 0,
              "nested children are named at every level");
        check(array.children[0]->children[1]->length == 2, "a nested child keeps its length");
        schema.release(&schema);
        array.release(&array);

        ArrowOwnedArray fixed;
        fixed.format = "+w:2";
        fixed.length = 2;
        fixed.offset = 1;
        fixed.buffers.resize(1);
        fixed.children.push_back(ownedInt64({1, 2, 3, 4, 5, 6}));
        check(exportArrowArray(std::move(fixed), &schema, &array, error), "exports a fixed-size list");
        check(array.n_buffers == 1 && array.offset == 1 && std::strcmp(schema.children[0]->name, "item") == 0,
              "a fixed-size list keeps its offset and names its child");
        schema.release(&schema);
        array.release(&array);

        ArrowOwnedArray nothing;
        nothing.format = "+s";
        nothing.length = 3;
        nothing.buffers.resize(1);
        check(exportArrowArray(std::move(nothing), &schema, &array, error), "exports a struct of no fields");
        check(schema.n_children == 0 && schema.children == nullptr && array.length == 3, "no fields, three rows");
        schema.release(&schema);
        array.release(&array);
    }
    // What is refused leaves both structs as they were.
    auto refusedExport = [&error](ArrowOwnedArray owned, const char * what)
    {
        ArrowSchema schema{};
        ArrowArray array{};
        const bool exported = exportArrowArray(std::move(owned), &schema, &array, error);
        check(!exported && !error.empty() && schema.release == nullptr && array.release == nullptr,
              std::string("refuses ") + what);
    };
    {
        ArrowOwnedArray negative = ownedInt64({1});
        negative.offset = -1;
        refusedExport(std::move(negative), "a negative offset");
    }
    {
        ArrowOwnedArray map;
        map.format = "+m";
        map.buffers.resize(2);
        map.children.push_back(ownedInt64({}));
        refusedExport(std::move(map), "a map whose child is not a struct");
    }
    {
        ArrowOwnedArray entries;
        entries.format = "+s";
        entries.buffers.resize(1);
        entries.children.push_back(ownedInt64({}));
        ArrowOwnedArray map;
        map.format = "+m";
        map.buffers.resize(2);
        map.children.push_back(std::move(entries));
        refusedExport(std::move(map), "a map whose entries are not a key and a value");
    }
}

}  // namespace

int main()
{
    std::printf("chdb_java_jni sanitizer harness\n\n");

    testHandleRegistry();
    testHandleRegistryConcurrency();
    testSignalGuard();
    testArrowBufferExtents();
    testArrowExtensionName();
    testExportArrowArray();
    testWriteErrorMessage();
    testArrowLayoutEdges();

    std::printf("\n%d checks, %d failures\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
