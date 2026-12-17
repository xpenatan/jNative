#pragma once
#include "jn_common.hpp"
#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <new>
#if defined(_MSC_VER)
#include <intrin.h>
#endif

namespace jnative {
class Heap;

// Managed addresses never move. Arenas belong to the heap, so their pages can
// outlive the thread which allocated them. Only the owner or a stopped-world
// collector mutates page lists; foreign deletion goes through a remote queue.
class ManagedArena {
    friend class Heap;
    friend void* managed_allocate(std::size_t bytes);
    friend void* managed_allocate(std::size_t bytes, ManagedArena* arena);
    friend std::size_t managed_allocation_size(const void* value) noexcept;
    // Match the platform's ordinary-new alignment, including MSVC's 16-byte
    // guarantee despite its 8-byte max_align_t.
#if defined(__STDCPP_DEFAULT_NEW_ALIGNMENT__)
    static constexpr std::size_t alignment = __STDCPP_DEFAULT_NEW_ALIGNMENT__;
#elif defined(_MSC_VER) && defined(_WIN64)
    static constexpr std::size_t alignment = 16;
#else
    static constexpr std::size_t alignment = alignof(std::max_align_t);
#endif
    static constexpr std::size_t align_size(std::size_t bytes) {
        return (bytes + alignment - 1) / alignment * alignment;
    }
    struct Page;
    struct Block {
        std::uintptr_t page_flags;
        explicit Block(Page* page) : page_flags(page ? reinterpret_cast<std::uintptr_t>(page) : 0) {}
        Page* page() const noexcept {
            const auto address = page_flags & ~std::uintptr_t(3);
            return address ? reinterpret_cast<Page*>(address) : nullptr;
        }
        bool owned() const noexcept { return (page_flags & 1) != 0; }
        bool standard_delete() const noexcept { return (page_flags & 2) != 0; }
        // A free-list link occupies dead payload, never a live object header.
        struct FreeLink { Block* next; };
        Block*& next() noexcept { return static_cast<FreeLink*>(static_cast<void*>(this + 1))->next; }
        void link(Block* value) noexcept { ::new (static_cast<void*>(this + 1)) FreeLink{value}; }
    };
    struct alignas(alignment) Page {
        ManagedArena* arena;
        Page* previous;
        Page* next;
        Page* available_previous;
        Page* available_next;
        Block* free;
        std::size_t bin;
        std::size_t stride;
        std::size_t holes;
        std::size_t capacity;
        std::size_t live;
        std::size_t bytes;
        // Pending remote frees remain live until drained by the owner.
        std::size_t used() const noexcept { return live + holes; }
    };
    static constexpr std::size_t small_limit = 512;
    static constexpr std::size_t page_bytes = 16384;
    static constexpr std::size_t small_bins = small_limit / 16 + 1;
    // Reuse individual large blocks up to the default allocation working set.
    static constexpr std::size_t pooled_limit = 4 * 1024 * 1024 - sizeof(void*);
    static constexpr std::size_t regular_bins = small_bins + 2 * 13;
    // One cache line for both headers fits more 512- and 1024-byte
    // payloads per 16 KiB page. Larger pages scale with the stride,
    // so shrinking those slots does not increase the page capacity.
    static constexpr std::size_t compact_bins = 2;
    static constexpr std::size_t bin_count = regular_bins + compact_bins;
    Page* available_[bin_count]{};
    Page* pages_ = nullptr;
    std::atomic<Block*> remote_{nullptr};
    std::atomic<std::size_t> reserved_{0};
    Heap* owner_;
    void add_available(Page* page) noexcept;
    void remove_available(Page* page) noexcept;
    void release_local(Block* block) noexcept;
    void drain_remote() noexcept;
    JNATIVE_NOINLINE Page* acquire_page(std::size_t bin, std::size_t stride);
    // Pooled requests above 512 bytes need a ceiling power of two
    // between 2^10 and 2^22. The input to the bit scan is never zero.
    static unsigned page_shift(std::size_t required) {
        const auto last = static_cast<unsigned>(required - 1);
#if defined(__clang__) || defined(__GNUC__)
        return std::numeric_limits<unsigned>::digits - __builtin_clz(last);
#elif defined(_MSC_VER)
        unsigned long index;
        _BitScanReverse(&index, last);
        return static_cast<unsigned>(index + 1);
#else
        unsigned shift = 10;
        while ((1u << shift) <= last) ++shift;
        return shift;
#endif
    }
    static constexpr std::size_t small_bin(std::size_t bytes) {
        return ((bytes < sizeof(Block*) ? sizeof(Block*) : bytes) + sizeof(Block) - 1) / 16;
    }
    JNATIVE_FORCEINLINE void* allocate(std::size_t bytes) {
        auto bin = small_bin(bytes);
        auto stride = align_size((bin + 1) * 16);
        if (bytes > small_limit) {
            const auto required = bytes + sizeof(Block);
            const auto shift = page_shift(required);
            const auto index = shift - 10;
            bin = small_bins + 2 * index;
            stride = std::size_t(1) << shift;
            const auto compact = stride / 2 + 64;
            const auto intermediate = stride / 2 + stride / 8;
            if (index < compact_bins && required <= compact) {
                bin = regular_bins + index;
                stride = compact;
            } else if (required <= intermediate) stride = intermediate;
            else ++bin;
        }
        Page* page = available_[bin];
        if (!page) page = acquire_page(bin, stride);
        return take_slot(page, stride) + 1;
    }
    JNATIVE_FORCEINLINE Block* take_slot(Page* page, std::size_t stride) noexcept {
        Block* block;
        const auto live = page->live++;
        if (page->free) {
            block = page->free;
            page->free = block->next();
            --page->holes;
        } else {
            // Without holes, the live count is also the next slot index.
            auto storage = reinterpret_cast<unsigned char*>(page) + sizeof(Page)
                    + (alignment - sizeof(Block)) + live * stride;
            block = ::new (storage) Block{page};
        }
        if (live + 1 == page->capacity) remove_available(page);
        return block;
    }
    // A generated shell cannot throw or reach a safepoint before its Java
    // constructor. Reuse either kind of available slot without page growth.
    JNATIVE_FORCEINLINE void* try_reserve_shell(std::size_t bytes) noexcept {
        auto* page = available_[small_bin(bytes)];
        if (!page) return nullptr;
        auto* block = take_slot(page, small_allocation_size(bytes));
        block->page_flags |= 3;
        return block + 1;
    }
public:
    static constexpr bool is_small_size(std::size_t bytes) { return bytes <= small_limit; }
    static constexpr std::size_t small_allocation_size(std::size_t bytes) {
        return align_size((small_bin(bytes) + 1) * 16);
    }
    // Protected by the heap lock, not consulted by the allocation fast path.
    bool attached = false;
    explicit ManagedArena(Heap* owner) : owner_(owner) {}
    ~ManagedArena();
    ManagedArena(const ManagedArena&) = delete;
    ManagedArena& operator=(const ManagedArena&) = delete;
    static void deallocate(void* value) noexcept;
    // Directly sweep standard arrays up to the base page size. Keep
    // larger arrays on queues to avoid scanning widely spaced headers.
    static JNATIVE_FORCEINLINE std::size_t adopt(void* value, Heap* heap, bool standard_delete = false) noexcept {
        auto block = static_cast<Block*>(value) - 1;
        auto page = block->page();
        if (!page || page->arena->owner_ != heap) return 0;
        if (page->bin >= small_bins && (!standard_delete || page->stride > page_bytes)) return 0;
        block->page_flags |= standard_delete ? 3 : 1;
        return page->stride;
    }
    // The ordinary small-object factory already knows the allocation's arena
    // and size class. Construction has succeeded; ownership can now be set
    // without recovering the page, arena and heap from the allocation header.
    static JNATIVE_FORCEINLINE void adopt_pooled(void* value, bool standard_delete) noexcept {
        (static_cast<Block*>(value) - 1)->page_flags |= standard_delete ? 3 : 1;
    }
    std::pair<std::size_t, std::size_t> sweep(std::uint8_t mark) noexcept;
    void clear_marks() noexcept;
    void trim(std::size_t keep_bytes) noexcept;
    std::size_t reserved_bytes() const noexcept { return reserved_.load(std::memory_order_relaxed); }
};

void* managed_allocate(std::size_t bytes);
// The caller has already validated managed execution. Do not rediscover TLS
// while constructing a shell; the same arena stays attached across a safepoint.
JNATIVE_FORCEINLINE void* managed_allocate(std::size_t bytes, ManagedArena* arena) {
    return arena && bytes <= ManagedArena::pooled_limit ? arena->allocate(bytes) : managed_allocate(bytes);
}
// Variable-size arrays share bin selection and page handling out of line.
// Constant-size shell factories keep the specialized path above.
JNATIVE_NOINLINE void* managed_allocate_dynamic(std::size_t bytes, ManagedArena* arena);
void managed_deallocate(void* value) noexcept;
// Actual managed storage including allocator headers and size-class rounding.
std::size_t managed_allocation_size(const void* value) noexcept;

}
