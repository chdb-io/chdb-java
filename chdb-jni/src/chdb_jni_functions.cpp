#include "chdb_jni_functions.h"

#include <cstring>
#include <limits>
#include <memory>
#include <utility>

namespace chdb_jni
{

namespace
{

// Reads the whole of text as a decimal number. Strict on purpose: a format such as "w:a" must be
// refused rather than read as a width of 0, or as whatever atoi makes of it, because the width
// decides how many bytes are copied out of the producer's buffer.
bool parseDigits(const std::string & text, size_t & value)
{
    if (text.empty() || text.size() > 9)
        return false;
    value = 0;
    for (const char c : text)
    {
        if (c < '0' || c > '9')
            return false;
        value = value * 10 + static_cast<size_t>(c - '0');
    }
    return true;
}

// A width or a precision: a decimal number above zero, or 0 when text is not one.
size_t parsePositive(const std::string & text)
{
    size_t value = 0;
    return parseDigits(text, value) ? value : 0;
}

bool isTimeUnit(char c)
{
    return c == 's' || c == 'm' || c == 'u' || c == 'n';
}

// Bytes per slot of a fixed-width format, or 0 if format is not one.
size_t fixedWidth(const std::string & format)
{
    if (format.size() == 1)
    {
        switch (format[0])
        {
            case 'c':  // int8
            case 'C':  // uint8
                return 1;
            case 's':  // int16
            case 'S':  // uint16
            case 'e':  // float16
                return 2;
            case 'i':  // int32
            case 'I':  // uint32
            case 'f':  // float32
                return 4;
            case 'l':  // int64
            case 'L':  // uint64
            case 'g':  // float64
                return 8;
            default:
                return 0;
        }
    }
    // Dates, times and intervals: date32 and time32 are four bytes, date64 and time64 eight,
    // interval[days, ms] two int32s, interval[month, day, ns] two int32s and an int64.
    if (format == "tdD" || format == "tts" || format == "ttm" || format == "tiM")
        return 4;
    if (format == "tdm" || format == "ttu" || format == "ttn" || format == "tiD")
        return 8;
    if (format == "tin")
        return 16;
    // timestamp "ts<unit>:<timezone>" and duration "tD<unit>", both int64.
    if (format.size() >= 4 && format.compare(0, 2, "ts") == 0 && isTimeUnit(format[2]) && format[3] == ':')
        return 8;
    if (format.size() == 3 && format.compare(0, 2, "tD") == 0 && isTimeUnit(format[2]))
        return 8;
    // decimal "d:precision,scale[,bitwidth]", 128 bits unless the width is named.
    if (format.compare(0, 2, "d:") == 0)
    {
        const size_t first = format.find(',', 2);
        if (first == std::string::npos || parsePositive(format.substr(2, first - 2)) == 0)
            return 0;
        const size_t second = format.find(',', first + 1);
        const std::string scale = format.substr(first + 1, second == std::string::npos ? std::string::npos : second - first - 1);
        // A negative scale is legal Arrow, so only its digits are checked.
        size_t digits = 0;
        if (!parseDigits(!scale.empty() && scale[0] == '-' ? scale.substr(1) : scale, digits))
            return 0;
        if (second == std::string::npos)
            return 16;
        const size_t bits = parsePositive(format.substr(second + 1));
        return bits == 32 || bits == 64 || bits == 128 || bits == 256 ? bits / 8 : 0;
    }
    // fixed-size binary "w:<bytes>".
    if (format.compare(0, 2, "w:") == 0)
        return parsePositive(format.substr(2));
    return 0;
}

size_t bitmapBytes(uint64_t slots)
{
    return static_cast<size_t>((slots + 7) / 8);
}

// The value of an offsets buffer at index, which the caller has checked is inside it.
template <typename Offset>
int64_t offsetAt(const void * offsets, uint64_t index)
{
    Offset value;
    std::memcpy(&value, static_cast<const uint8_t *>(offsets) + index * sizeof(Offset), sizeof(Offset));
    return static_cast<int64_t>(value);
}

bool isList(const std::string & format)
{
    return format == "+l" || format == "+L" || format.compare(0, 3, "+w:") == 0;
}

// How many children C Data gives an array of this format: -1 for any number, which only a struct
// has.
int childCount(const std::string & format)
{
    if (format == "+s")
        return -1;
    return isList(format) || format == "+m" ? 1 : 0;
}

// ArrowSchema::private_data of an exported array.
struct ExportedSchema
{
    std::string format;
    std::string name;
    std::vector<ArrowSchema> children;
    std::vector<ArrowSchema *> child_pointers;

    ExportedSchema() = default;
    ExportedSchema(const ExportedSchema &) = delete;
    ExportedSchema & operator=(const ExportedSchema &) = delete;

    ~ExportedSchema()
    {
        // A child the consumer moved out has release == nullptr; the rest are still ours.
        for (ArrowSchema & child : children)
            if (child.release != nullptr)
                child.release(&child);
    }
};

// ArrowArray::private_data of an exported array.
struct ExportedArray
{
    std::vector<ArrowOwnedArray::Buffer> buffers;
    std::vector<const void *> buffer_pointers;
    std::vector<ArrowArray> children;
    std::vector<ArrowArray *> child_pointers;

    ExportedArray() = default;
    ExportedArray(const ExportedArray &) = delete;
    ExportedArray & operator=(const ExportedArray &) = delete;

    ~ExportedArray()
    {
        for (ArrowArray & child : children)
            if (child.release != nullptr)
                child.release(&child);
    }
};

extern "C" {

static void releaseExportedSchema(ArrowSchema * schema)
{
    delete static_cast<ExportedSchema *>(schema->private_data);
    schema->release = nullptr;
}

static void releaseExportedArray(ArrowArray * array)
{
    delete static_cast<ExportedArray *>(array->private_data);
    array->release = nullptr;
}

}  // extern "C"

bool validate(const ArrowOwnedArray & array, std::string & error)
{
    const int buffers = arrowBufferCount(array.format);
    if (buffers < 0)
    {
        error = "cannot export Arrow format '" + array.format + "'";
        return false;
    }
    if (array.buffers.size() != static_cast<size_t>(buffers))
    {
        error = "Arrow format '" + array.format + "' has " + std::to_string(buffers) + " buffers, not "
            + std::to_string(array.buffers.size());
        return false;
    }
    const int children = childCount(array.format);
    if (children >= 0 && array.children.size() != static_cast<size_t>(children))
    {
        error = "Arrow format '" + array.format + "' has " + std::to_string(children) + " children, not "
            + std::to_string(array.children.size());
        return false;
    }
    if (array.format == "+m" && (array.children[0].format != "+s" || array.children[0].children.size() != 2))
    {
        error = "an Arrow map's child must be a struct of a key and a value";
        return false;
    }
    if (array.length < 0 || array.offset < 0 || array.null_count < 0 || array.null_count > array.length)
    {
        error = "Arrow array with length " + std::to_string(array.length) + ", offset " + std::to_string(array.offset)
            + " and null count " + std::to_string(array.null_count);
        return false;
    }
    for (const ArrowOwnedArray & child : array.children)
        if (!validate(child, error))
            return false;
    return true;
}

// Builds schema and out for an array validate() accepted. Assigns to the two structs only once
// everything they will point at exists, so an allocation failure part way leaves them as they
// were and frees whatever was built -- including children already filled, which their parent's
// private data releases as it is destroyed.
void fill(ArrowOwnedArray & array, const std::string & name, bool map_entries, ArrowSchema * schema, ArrowArray * out)
{
    auto schema_data = std::make_unique<ExportedSchema>();
    auto array_data = std::make_unique<ExportedArray>();
    schema_data->format = array.format;
    schema_data->name = name;

    const size_t children = array.children.size();
    schema_data->children.assign(children, ArrowSchema{});
    array_data->children.assign(children, ArrowArray{});
    for (size_t i = 0; i < children; ++i)
    {
        std::string child_name;
        if (isList(array.format))
            child_name = "item";
        else if (array.format == "+m")
            child_name = "entries";
        else if (map_entries)
            child_name = i == 0 ? "key" : "value";
        else
            child_name = std::to_string(i + 1);
        fill(array.children[i], child_name, array.format == "+m", &schema_data->children[i], &array_data->children[i]);
    }
    for (ArrowSchema & child : schema_data->children)
        schema_data->child_pointers.push_back(&child);
    for (ArrowArray & child : array_data->children)
        array_data->child_pointers.push_back(&child);

    array_data->buffers = std::move(array.buffers);
    for (const ArrowOwnedArray::Buffer & buffer : array_data->buffers)
        array_data->buffer_pointers.push_back(buffer.present ? buffer.bytes.data() : nullptr);

    // Nothing below allocates.
    schema->format = schema_data->format.c_str();
    schema->name = schema_data->name.c_str();
    schema->metadata = nullptr;
    schema->flags = array.nullable ? ARROW_FLAG_NULLABLE : 0;
    schema->n_children = static_cast<int64_t>(children);
    schema->children = children == 0 ? nullptr : schema_data->child_pointers.data();
    schema->dictionary = nullptr;
    schema->release = releaseExportedSchema;
    schema->private_data = schema_data.release();

    out->length = array.length;
    out->null_count = array.null_count;
    out->offset = array.offset;
    out->n_buffers = static_cast<int64_t>(array_data->buffer_pointers.size());
    out->n_children = static_cast<int64_t>(children);
    out->buffers = array_data->buffer_pointers.empty() ? nullptr : array_data->buffer_pointers.data();
    out->children = children == 0 ? nullptr : array_data->child_pointers.data();
    out->dictionary = nullptr;
    out->release = releaseExportedArray;
    out->private_data = array_data.release();
}

}  // namespace

bool arrowBufferExtents(
    const ArrowSchema & schema, const ArrowArray & array, std::vector<ArrowBufferExtent> & extents, std::string & error)
{
    extents.clear();
    if (schema.format == nullptr)
    {
        error = "the Arrow schema has no format";
        return false;
    }
    const std::string format = schema.format;
    if (schema.dictionary != nullptr || array.dictionary != nullptr)
    {
        error = "dictionary-encoded Arrow arrays are not supported";
        return false;
    }
    // A length or offset past this would overflow the arithmetic below; no batch comes near it.
    constexpr int64_t kMaxSlots = int64_t{1} << 40;
    if (array.length < 0 || array.offset < 0 || array.length > kMaxSlots || array.offset > kMaxSlots)
    {
        error = "Arrow array with length " + std::to_string(array.length) + " and offset " + std::to_string(array.offset);
        return false;
    }
    const int expected = arrowBufferCount(format);
    if (expected < 0)
    {
        error = "Arrow format '" + format + "' is not supported";
        return false;
    }
    if (array.n_buffers != expected || (expected > 0 && array.buffers == nullptr))
    {
        error = "Arrow format '" + format + "' needs " + std::to_string(expected) + " buffers, the array has "
            + std::to_string(array.n_buffers);
        return false;
    }

    const uint64_t slots = static_cast<uint64_t>(array.offset) + static_cast<uint64_t>(array.length);
    auto bitmap = [&](int index) { extents.push_back({array.buffers[index], array.buffers[index] ? bitmapBytes(slots) : 0}); };
    auto bytes = [&](int index, size_t size) { extents.push_back({array.buffers[index], array.buffers[index] ? size : 0}); };
    // Variable-length values: offsets of type Offset, then the data the last of them points past.
    auto variable = [&](size_t offset_bytes, bool with_data) -> bool
    {
        bitmap(0);
        const void * offsets = array.buffers[1];
        if (offsets == nullptr)
        {
            if (slots != 0)
            {
                error = "Arrow array of format '" + format + "' has no offsets buffer";
                return false;
            }
            bytes(1, 0);
            if (with_data)
                bytes(2, 0);
            return true;
        }
        bytes(1, (slots + 1) * offset_bytes);
        if (with_data)
        {
            const int64_t end = offset_bytes == 4 ? offsetAt<int32_t>(offsets, slots) : offsetAt<int64_t>(offsets, slots);
            if (end < 0)
            {
                error = "Arrow array of format '" + format + "' ends at offset " + std::to_string(end);
                return false;
            }
            bytes(2, static_cast<size_t>(end));
        }
        return true;
    };

    if (format == "n")
        return true;
    if (format == "b")
    {
        bitmap(0);
        bitmap(1);
        return true;
    }
    if (const size_t width = fixedWidth(format))
    {
        bitmap(0);
        bytes(1, slots * width);
        return true;
    }
    if (format == "u" || format == "z")
        return variable(4, true);
    if (format == "U" || format == "Z")
        return variable(8, true);
    if (format == "+l" || format == "+m")
        return variable(4, false);
    if (format == "+L")
        return variable(8, false);
    // fixed-size list and struct: a validity bitmap only.
    bitmap(0);
    return true;
}

std::string arrowExtensionName(const char * metadata)
{
    if (metadata == nullptr)
        return std::string();
    // int32 count, then for each entry: int32 key length, the key, int32 value length, the value.
    auto readInt = [](const char *& at)
    {
        int32_t value;
        std::memcpy(&value, at, sizeof(value));
        at += sizeof(value);
        return value;
    };
    static const std::string kExtensionName = "ARROW:extension:name";
    const char * at = metadata;
    const int32_t count = readInt(at);
    for (int32_t i = 0; i < count; ++i)
    {
        const int32_t key_length = readInt(at);
        if (key_length < 0)
            return std::string();
        const char * key = at;
        at += key_length;
        const int32_t value_length = readInt(at);
        if (value_length < 0)
            return std::string();
        const char * value = at;
        at += value_length;
        if (kExtensionName.compare(0, std::string::npos, key, static_cast<size_t>(key_length)) == 0)
            return std::string(value, static_cast<size_t>(value_length));
    }
    return std::string();
}

int arrowBufferCount(const std::string & format)
{
    if (format == "n")
        return 0;
    if (format == "b" || fixedWidth(format) != 0)
        return 2;
    if (format == "u" || format == "z" || format == "U" || format == "Z")
        return 3;
    if (format == "+l" || format == "+L" || format == "+m")
        return 2;
    if (format == "+s" || (format.compare(0, 3, "+w:") == 0 && parsePositive(format.substr(3)) != 0))
        return 1;
    return -1;
}

bool exportArrowArray(ArrowOwnedArray && array, ArrowSchema * schema, ArrowArray * out, std::string & error)
{
    if (!validate(array, error))
        return false;
    fill(array, std::string(), false, schema, out);
    return true;
}

void writeErrorMessage(const std::string & message, char * buffer, size_t size)
{
    if (buffer == nullptr || size == 0)
        return;
    size_t length = message.size() < size - 1 ? message.size() : size - 1;
    // Cutting before a continuation byte (10xxxxxx) would split a character: step back to the
    // byte that starts it, so what chDB reports is still valid UTF-8.
    if (length < message.size())
        while (length > 0 && (static_cast<unsigned char>(message[length]) & 0xC0) == 0x80)
            --length;
    std::memcpy(buffer, message.data(), length);
    buffer[length] = '\0';
}

}  // namespace chdb_jni
