// The half of scalar function support that needs neither a JVM nor the engine: reading the
// layout of an argument array, building result arrays, and filling the callback's error buffer.
//
// The Arrow C Data Interface carries no buffer lengths -- a consumer is expected to know the
// layout of the type it reads. The shim copies argument buffers into Java arrays, so it has to
// know them: copying past the end of the producer's allocation is a crash in the engine's memory,
// not an exception. And a result has to stay valid after the callback returns, until chDB calls
// its release, so it is built here in memory the garbage collector cannot move or free.
//
// Kept apart from chdb_jni.cpp so that chdb_jni_test can run it under ASan, which cannot be
// preloaded into a JVM holding the released engine (see test/chdb_jni_test.cpp).

#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "arrow_c_abi.h"

namespace chdb_jni
{

// One buffer of an array: its address, and how many bytes of it the array's slots cover. data is
// null for a buffer the producer left out, which C Data allows for a validity bitmap when there
// are no nulls and for any buffer of zero bytes.
struct ArrowBufferExtent
{
    const void * data = nullptr;
    size_t size = 0;
};

// The extent of every buffer of array -- not of its children -- in the order C Data lays them out
// for schema's format. False, with the reason in error, for a layout this does not read: a
// dictionary, a union, a view, run-end encoding, or a format it does not recognise.
bool arrowBufferExtents(
    const ArrowSchema & schema, const ArrowArray & array, std::vector<ArrowBufferExtent> & extents, std::string & error);

// The value of ARROW:extension:name in a C Data metadata blob, or empty if there is none.
std::string arrowExtensionName(const char * metadata);

// An array the shim builds and hands over, before it is exported.
struct ArrowOwnedArray
{
    struct Buffer
    {
        // An absent buffer is exported as a null pointer.
        bool present = false;
        std::vector<uint8_t> bytes;
    };

    std::string format;
    bool nullable = false;
    int64_t length = 0;
    int64_t null_count = 0;
    int64_t offset = 0;
    std::vector<Buffer> buffers;
    std::vector<ArrowOwnedArray> children;
};

// How many buffers C Data gives an array of this format, or -1 for a format the shim does not
// export.
int arrowBufferCount(const std::string & format);

// Moves array into the zeroed schema and out structs. Each gets a release callback that frees
// what it holds, so the receiver owns all of it afterwards. Children are named the way Arrow names
// them: "item" in a list, "entries" in a map, "key" and "value" in its entries, and a struct's
// fields by position from "1".
//
// False, with the reason in error and both structs left zeroed, for an array the format cannot
// describe: an unknown format, the wrong number of buffers or children, or a negative count.
bool exportArrowArray(ArrowOwnedArray && array, ArrowSchema * schema, ArrowArray * out, std::string & error);

// Copies message into buffer, NUL-terminated, cut at a UTF-8 character boundary when it is longer
// than size - 1 bytes. Writes nothing when size is 0.
void writeErrorMessage(const std::string & message, char * buffer, size_t size);

}  // namespace chdb_jni
