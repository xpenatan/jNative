#pragma once
#include "jn_runtime.hpp"

namespace jnative {
// Direct storage is stable while any buffer view is rooted, including during a
// native import. Position, limit and byte order belong to each individual view.
struct ByteBuffer final : Object {
    std::shared_ptr<std::vector<std::uint8_t>> storage;
    const std::int32_t offset, capacity;
    OrdinaryField<std::int32_t> position, limit, mark;
    OrdinaryField<std::uint8_t> little_endian;
    const bool read_only;
    bool direct = true;
    char element = 'B';
    OrdinaryField<Object*> heap_array;
    explicit ByteBuffer(std::int32_t count, bool direct = true);
    ByteBuffer(std::shared_ptr<std::vector<std::uint8_t>> data, std::int32_t start, std::int32_t count, bool immutable);
    const char* type_name() const override;
    void trace(Tracer& tracer) override { tracer.visit(heap_array.get()); }
    int element_size() const { return element == 'B' ? 1 : element == 'S' ? 2 : element == 'F' || element == 'I' ? 4 : 8; }
};
inline ByteBuffer* as_byte_buffer(Object* object) {
    if (require_non_null(object)->runtime_kind != RuntimeKind::buffer)
        raise("java/lang/ClassCastException");
    return static_cast<ByteBuffer*>(object);
}
Object* buffer_allocate(std::int32_t capacity);
Object* buffer_allocate_heap(std::int32_t capacity);
Object* buffer_wrap(Object* bytes, std::int32_t offset, std::int32_t length);
Object* buffer_array(Object*);
Object* buffer_typed_view(Object*, char element);
Object* buffer_copy(Object* target, Object* source);
inline Object* buffer_position(Object* object, std::int32_t value) {
    auto* buffer = as_byte_buffer(object);
    if (value < 0 || value > buffer->limit.get()) raise("java/lang/IllegalArgumentException", "Invalid buffer position");
    buffer->position.set(value);
    if (buffer->mark.get() > value) buffer->mark.set(-1);
    return buffer;
}
Object* buffer_limit(Object*, std::int32_t);
Object* buffer_clear(Object*);
inline Object* buffer_flip(Object* object) {
    auto* buffer = as_byte_buffer(object);
    buffer->limit.set(buffer->position.get());
    buffer->position.set(0);
    buffer->mark.set(-1);
    return buffer;
}
Object* buffer_rewind(Object*);
Object* buffer_mark(Object*);
Object* buffer_reset(Object*);
Object* buffer_view(Object*, bool slice, bool read_only);
std::uint64_t buffer_read(Object*, std::int32_t index, int bytes, bool relative);
Object* buffer_write(Object*, std::int32_t index, std::uint64_t value, int bytes, bool relative);
Object* buffer_bulk(Object*, Object* bytes, std::int32_t offset, std::int32_t count, bool write);
std::uint8_t* byte_buffer_data(Object*, std::int32_t count, bool write);
Object* byte_order(bool little_endian);
Object* native_byte_order();
Object* byte_order_string(Object*);
Object* buffer_order(Object*, Object* order);

namespace buffer_detail {
inline bool host_little_endian() {
    const std::uint16_t value = 1;
    return *reinterpret_cast<const unsigned char*>(&value) != 0;
}

// A failed probe must not throw. The ordinary loop performs the successful
// prefix and reports the first Java exception in its original order.
template<char Kind, bool Write>
inline ByteBuffer* direct_view(Object* receiver) {
    static_assert(Kind == 'B' || Kind == 'F', "Only byte and float views support indexed spans");
    if (!receiver || receiver->runtime_kind != RuntimeKind::buffer) return nullptr;
    auto* buffer = static_cast<ByteBuffer*>(receiver);
    if (!buffer->direct || buffer->element != Kind || buffer->heap_array.get()
            || (Write && buffer->read_only)
            || (Kind == 'F' && (buffer->little_endian.get() != 0) != host_little_endian()))
        return nullptr;
    return buffer;
}

template<char Kind, bool Write>
inline std::uint8_t* indexed_data(Object* receiver, std::int32_t first, std::int32_t end) {
    if (first < 0 || first >= end) return nullptr;
    auto* buffer = direct_view<Kind, Write>(receiver);
    if (!buffer || end > buffer->limit.get()) return nullptr;
    return buffer->storage->data() + buffer->offset;
}

inline std::int32_t load_byte(const std::uint8_t* data, std::int32_t index) {
    return (data[index] ^ 128) - 128;
}
inline void store_byte(std::uint8_t* data, std::int32_t index, std::int32_t value) {
    data[index] = static_cast<std::uint8_t>(value);
}
// Even a direct float view can begin at an odd byte offset.
inline float load_float(const std::uint8_t* data, std::int32_t index) {
    float value;
    std::memcpy(&value, data + index * sizeof(float), sizeof(float));
    return value;
}
inline void store_float(std::uint8_t* data, std::int32_t index, float value) {
    std::memcpy(data + index * sizeof(float), &value, sizeof(float));
}

// A single-entry loop can keep the cursor local until the view is observable
// again. Commit only completed accesses, including when another operation in
// the loop throws. Moving forward never invalidates an existing mark.
template<char Kind, bool Write>
class RelativeSpan {
    ByteBuffer* buffer_ = nullptr;
    std::uint8_t* data_ = nullptr;
    std::int32_t position_ = 0;
public:
    RelativeSpan(Object* receiver, std::int32_t first, std::int32_t end) {
        if (first < 0 || first >= end) return;
        auto* buffer = direct_view<Kind, Write>(receiver);
        if (!buffer) return;
        const auto position = buffer->position.get();
        if (position < 0 || position > buffer->limit.get() - (end - first)) return;
        buffer_ = buffer;
        data_ = buffer->storage->data() + buffer->offset;
        position_ = position;
    }
    RelativeSpan(const RelativeSpan&) = delete;
    RelativeSpan& operator=(const RelativeSpan&) = delete;
    explicit operator bool() const { return buffer_ != nullptr; }
    ~RelativeSpan() {
        if (buffer_) buffer_->position.set(position_);
    }
    float load_float() { return buffer_detail::load_float(data_, position_++); }
    void store_float(float value) { buffer_detail::store_float(data_, position_++, value); }
    std::int32_t load_byte() { return buffer_detail::load_byte(data_, position_++); }
    void store_byte(std::int32_t value) { buffer_detail::store_byte(data_, position_++, value); }
    std::uint8_t* take_floats(std::int32_t count) {
        static_assert(Kind == 'F', "A float transfer requires a float view");
        auto* first = data_ + position_ * sizeof(float);
        position_ += count;
        return first;
    }
};

// Four independent vectors per trip. No scratch array, alignment
// requirement or speculative read beyond the end of a short view.
template<class Lane>
inline std::int32_t float_vectors(std::int32_t count, Lane lane) {
    std::int32_t i = 0;
    for (; i <= count - 16; i += 16) {
        lane(i);
        lane(i + 4);
        lane(i + 8);
        lane(i + 12);
    }
    for (; i <= count - 4; i += 4) lane(i);
    return i;
}

// Add independent elements of a native-order direct view to a disjoint
// float array. Preserve the order of additions to each array element.
inline void accumulate_floats(float* target, const std::uint8_t* source, std::int32_t count) {
    std::int32_t i = 0;
#if defined(__x86_64__) || defined(_M_X64)
    i = float_vectors(count, [&](std::int32_t i) {
        __m128 values;
        std::memcpy(&values, source + i * sizeof(float), sizeof(values));
        _mm_storeu_ps(target + i, _mm_add_ps(_mm_loadu_ps(target + i), values));
    });
#elif defined(__ARM_NEON)
    i = float_vectors(count, [&](std::int32_t i) {
        float32x4_t values;
        std::memcpy(&values, source + i * sizeof(float), sizeof(values));
        vst1q_f32(target + i, vaddq_f32(vld1q_f32(target + i), values));
    });
#endif
    for (; i < count; ++i) target[i] += load_float(source, i);
}

// Add a loop-invariant offset on the way from the array to the direct view.
inline void store_offset_floats(std::uint8_t* target, const float* source, float offset, std::int32_t count) {
    std::int32_t i = 0;
#if defined(__x86_64__) || defined(_M_X64)
    const __m128 delta = _mm_set1_ps(offset);
    i = float_vectors(count, [&](std::int32_t i) {
        const __m128 values = _mm_add_ps(_mm_loadu_ps(source + i), delta);
        std::memcpy(target + i * sizeof(float), &values, sizeof(values));
    });
#elif defined(__ARM_NEON)
    const float32x4_t delta = vdupq_n_f32(offset);
    i = float_vectors(count, [&](std::int32_t i) {
        const float32x4_t values = vaddq_f32(vld1q_f32(source + i), delta);
        std::memcpy(target + i * sizeof(float), &values, sizeof(values));
    });
#endif
    for (; i < count; ++i) store_float(target, i, source[i] + offset);
}

template<class T> T reverse_bytes(T value) {
    T result = 0;
    for (std::size_t byte = 0; byte < sizeof(T); ++byte) {
        result = static_cast<T>((result << 8) | (value & 0xff));
        value >>= 8;
    }
    return result;
}
template<class T> std::uint64_t read_direct_scalar(const std::uint8_t* data, bool little) {
    T value;
    std::memcpy(&value, data, sizeof(value));
    if (sizeof(T) > 1 && little != host_little_endian()) value = reverse_bytes(value);
    return value;
}
template<class T> void write_direct_scalar(std::uint8_t* data, std::uint64_t bits, bool little) {
    T value = static_cast<T>(bits);
    if (sizeof(T) > 1 && little != host_little_endian()) value = reverse_bytes(value);
    // Buffer slices can be unaligned. Do not reinterpret byte storage as T*.
    std::memcpy(data, &value, sizeof(value));
}
template<class T, char Kind, bool Relative, bool Write>
std::int32_t scalar_index(ByteBuffer* buffer, std::int32_t index) {
    constexpr int stride = Kind == 'B' ? 1 : Kind == 'S' ? 2 : Kind == 'I' || Kind == 'F' ? 4 : 8;
    constexpr int count = sizeof(T) / stride;
    static_assert(count > 0 && sizeof(T) % stride == 0, "Invalid buffer scalar width");
    if (Write && buffer->read_only) raise("java/nio/ReadOnlyBufferException");
    if (Relative) index = buffer->position.get();
    if (index < 0 || index > buffer->limit.get() - count)
        raise(Relative ? (Write ? "java/nio/BufferOverflowException" : "java/nio/BufferUnderflowException")
                : "java/lang/IndexOutOfBoundsException");
    if (Relative) buffer->position.set(index + count);
    return buffer->offset + index * stride;
}
}

// The bytecode supplies the element kind, value width and addressing mode.
// Specializing these constants removes runtime division and width dispatch.
// Heap storage keeps the ordered atomic-byte path used by the general helper.
template<class T, char Kind, bool Relative>
std::uint64_t buffer_read_scalar(Object* object, std::int32_t index) {
    auto buffer = as_byte_buffer(object);
    if (buffer->element != Kind || buffer->heap_array.get())
        return buffer_read(object, index, sizeof(T), Relative);
    index = buffer_detail::scalar_index<T, Kind, Relative, false>(buffer, index);
    return buffer_detail::read_direct_scalar<T>(buffer->storage->data() + index,
            buffer->little_endian.get() != 0);
}
template<class T, char Kind, bool Relative>
Object* buffer_write_scalar(Object* object, std::int32_t index, std::uint64_t value) {
    auto buffer = as_byte_buffer(object);
    if (buffer->element != Kind || buffer->heap_array.get())
        return buffer_write(object, index, value, sizeof(T), Relative);
    index = buffer_detail::scalar_index<T, Kind, Relative, true>(buffer, index);
    buffer_detail::write_direct_scalar<T>(buffer->storage->data() + index, value,
            buffer->little_endian.get() != 0);
    return buffer;
}
}
