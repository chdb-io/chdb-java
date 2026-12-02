// Arrow C Data Interface struct definitions.
//
// Transcribed from the Apache Arrow specification (arrow/c/abi.h, Apache-2.0): the two structs
// of the C Data Interface and its flags, which are the whole ABI a scalar function's callback
// speaks -- chdb.h passes them as the opaque chdb_arrow_schema and chdb_arrow_array handles.
// Vendored on purpose, as the shim's first Arrow path did: it keeps the shim free of any Arrow
// C++ or Arrow Java dependency (work plan section 3.2).
//
// Do not extend this file with helpers. It is a transcription of a frozen ABI.

#pragma once

#include <cstdint>

extern "C" {

#ifndef ARROW_C_DATA_INTERFACE
#define ARROW_C_DATA_INTERFACE

#define ARROW_FLAG_DICTIONARY_ORDERED 1
#define ARROW_FLAG_NULLABLE 2
#define ARROW_FLAG_MAP_KEYS_SORTED 4

struct ArrowSchema
{
    // Array type description
    const char * format;
    const char * name;
    const char * metadata;
    int64_t flags;
    int64_t n_children;
    struct ArrowSchema ** children;
    struct ArrowSchema * dictionary;

    // Release callback
    void (*release)(struct ArrowSchema *);
    // Opaque producer-specific data
    void * private_data;
};

struct ArrowArray
{
    // Array data description
    int64_t length;
    int64_t null_count;
    int64_t offset;
    int64_t n_buffers;
    int64_t n_children;
    const void ** buffers;
    struct ArrowArray ** children;
    struct ArrowArray * dictionary;

    // Release callback
    void (*release)(struct ArrowArray *);
    // Opaque producer-specific data
    void * private_data;
};

#endif  // ARROW_C_DATA_INTERFACE

}  // extern "C"
