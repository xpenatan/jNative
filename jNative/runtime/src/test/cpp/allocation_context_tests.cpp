#include "jn_runtime.hpp"
#include "jn_abi.hpp"
#include <iostream>
#include <string>
#include <thread>
#include <type_traits>

namespace {
using namespace jnative;
static_assert(std::is_trivially_destructible<OwnedField<Object*>>::value
        && std::is_trivially_destructible<OrdinaryField<Object*>>::value
        && std::is_trivially_destructible<ManagedField<Object*>>::value,
        "Plain generated field slots must not require cleanup");
void require(bool condition, const char* message) { if (!condition) throw std::runtime_error(message); }
struct Cell final : Object { int value = 41; };
struct PlainCell final : Object {
    OwnedField<Object*> next;
    PlainCell() noexcept { set_plain_type_id(1); }
    void trace(Tracer& tracer) override { tracer.visit(next.get()); }
};
struct LeafCell final : Object {
    int value = 0;
    LeafCell() noexcept { set_plain_leaf_type_id(2); }
};
struct Failed final : Object { Failed() { throw std::runtime_error("constructor failure"); } };
struct FailingTrace final : Object {
    Object* child;
    bool fail = true;
    explicit FailingTrace(Object* child) : child(child) {}
    void trace(Tracer& tracer) override {
        tracer.visit(child);
        if (fail) throw std::bad_alloc();
    }
};
struct Cleanup final : Object {
    std::atomic<int>& destroyed;
    std::unique_ptr<int> native_resource{new int(73)};
    explicit Cleanup(std::atomic<int>& destroyed, bool leaf = false) : destroyed(destroyed) {
        if (leaf) set_leaf_type_id(3);
    }
    ~Cleanup() override { destroyed.fetch_add(1, std::memory_order_relaxed); }
};
int custom_frees = 0;
struct ExtraStorage final : Object {
    static void* operator new(std::size_t bytes) {
        return managed_allocate(bytes + 2048);
    }
    static void operator delete(void* value) noexcept { ++custom_frees; managed_deallocate(value); }
    explicit ExtraStorage(bool fail = false) {
        if (fail) throw std::runtime_error("custom allocation constructor failure");
    }
};
struct InheritedExtraStorage final : Object {
    using Object::operator new;
    static void* operator new(std::size_t bytes) { return managed_allocate(bytes + 2048); }
    static void operator delete(void* value) noexcept { ++custom_frees; managed_deallocate(value); }
};
struct CustomDelete final : Object {
    static void operator delete(void* value, ManagedArena*) noexcept { managed_deallocate(value); }
    static void operator delete(void* value) noexcept { ++custom_frees; managed_deallocate(value); }
};
struct SizedDelete final : Object {
    static void operator delete(void* value, ManagedArena*) noexcept { managed_deallocate(value); }
    static void operator delete(void* value, std::size_t) noexcept { ++custom_frees; managed_deallocate(value); }
};

void shells(Heap& heap) {
    heap.collection_threshold(1);
    LocalRoot<Cell> first(allocate<Cell>());
    auto collections = heap.statistics().second;
    {
        LocalRoot<Cell> second(allocate<Cell>());
        require(heap.statistics().first == 2 && heap.statistics().second == collections + 1,
                "Allocation ignored the attached heap or exact collection threshold");
        heap.collect();
        require(first->value == 41 && second->value == 41, "Collection lost a rooted shell");
    }
    heap.collect();
    require(heap.statistics().first == 1 && first->value == 41, "Shell roots were not respected");

    int bounded = 0, full = 0;
    auto factory = make_factory_callback<Cell>([&](int value) -> Object* {
        ++full;
        Cell* result = allocate_shell<Cell>();
        result->value = value;
        return result;
    }, [&](Cell* instance, int value) {
        ++bounded;
        instance->value = value;
    });
    Object* result = nullptr;
    require(factory.try_invoke(&result, 13), "Available slot missed the bounded constructor");
    LocalRoot<Cell> direct(static_cast<Cell*>(result));
    require(direct.get() && direct->value == 13 && bounded == 1 && !full,
            "Available shell did not use its bounded initializer exactly once");
    collections = heap.statistics().second;
    require(!factory.try_invoke(&result, 17) && result == direct.get()
            && bounded == 1 && !full && heap.statistics().second == collections,
            "A failed shell reservation invoked Java or collected");
    LocalRoot<Cell> fallback(static_cast<Cell*>(factory(17)));
    require(fallback->value == 17 && direct->value == 13 && full == 1 && bounded == 1
            && heap.statistics().second == collections + 1,
            "The full factory failed to collect and initialize once");
}

void arrays(Heap& heap) {
    heap.collection_threshold(1);
    LocalRoot<Cell> value(allocate<Cell>());
    LocalRoot<PrimitiveArray<std::int32_t>> numbers(PrimitiveArray<std::int32_t>::create(17, "[I"));
    LocalRoot<ReferenceArray> references(ReferenceArray::create(17, "[Ljava/lang/Object;", 0));
    for (int i = 0; i < 17; ++i) {
        require(numbers->elements[i].get() == 0 && references->elements[i].get() == nullptr,
                "Array allocation did not preserve zero initialization");
    }
    numbers->elements[16].set(73);
    references->elements[16].set(value.get());
    value.set(nullptr);
    heap.collect();
    require(heap.statistics().first == 3 && numbers->elements[16].get() == 73
            && static_cast<Cell*>(references->elements[16].get())->value == 41,
            "Array allocation used a different heap or lost a managed reference");
}

void failures(Heap& heap) {
    bool rejected = false;
    { Heap other;
      try { other.collect(); } catch (const std::logic_error&) { rejected = true; } }
    require(rejected, "Collection accepted a heap without the calling mutator");
    rejected = false;
    try { Heap::instance().enter_native(ThreadState::in_native); }
    catch (const std::logic_error&) { rejected = true; }
    require(rejected, "Native transition accepted an unrelated heap");
    {
        NativeRegion waiting(ThreadState::blocked_managed);
        rejected = false;
        try { Heap::instance().leave_native(); }
        catch (const std::logic_error&) { rejected = true; }
        require(rejected, "Managed reentry accepted an unrelated heap");
        {
            ManagedEntry callback;
            require(&managed_heap() == &heap, "Callback reentered the wrong heap");
            heap.collect();
        }
        require(current_thread()->state == ThreadState::blocked_managed, "Callback lost the blocked state");
        {
            ManagedAccess access;
            require(&managed_heap() == &heap, "Storage access reentered the wrong heap");
        }
        require(current_thread()->state == ThreadState::blocked_managed, "Storage access lost the blocked state");
    }
    rejected = false;
    { NativeRegion native;
      try { allocate<Cell>(); } catch (const std::logic_error&) { rejected = true; } }
    require(rejected && heap.statistics().first == 0, "Native-region allocation was published");
    rejected = false;
    try { allocate<Failed>(); } catch (const std::runtime_error&) { rejected = true; }
    require(rejected && heap.statistics().first == 0, "Failed construction was published");
    {
        LocalRoot<ExtraStorage> custom(allocate<ExtraStorage>());
        require(managed_allocation_size(custom.get()) >= sizeof(ExtraStorage) + 2048,
                "Small-object factory bypassed a custom native allocator");
        require(current_thread()->queued_bytes.load() == managed_allocation_size(custom.get()),
                "Small-object factory miscounted a custom native allocation");
    }
    heap.collect();
    rejected = false;
    try { allocate<ExtraStorage>(true); } catch (const std::runtime_error&) { rejected = true; }
    require(rejected && heap.statistics().first == 0 && custom_frees == 2,
            "Failed custom construction leaked storage or published an object");
    {
        LocalRoot<InheritedExtraStorage> custom(allocate<InheritedExtraStorage>());
        require(managed_allocation_size(custom.get()) >= sizeof(InheritedExtraStorage) + 2048,
                "Inherited placement new bypassed ordinary custom allocation");
    }
    heap.collect();
    allocate<CustomDelete>();
    allocate<SizedDelete>();
    heap.collect();
    require(custom_frees == 5, "Arena sweep bypassed a custom native deallocator");
    LocalRoot<Cell> value(allocate<Cell>());
    heap.collect();
    require(value->value == 41, "Allocation did not recover after failure");
}

void pressure(Heap& heap) {
    for (std::size_t threshold : {1, 7, 63, 64, 65, 129, 4097}) {
        heap.collect();
        heap.collection_threshold(threshold);
        const auto collections = heap.statistics().second;
        for (std::size_t i = 1; i <= threshold * 3 + 1; ++i) {
            allocate<Cell>();
            require(heap.statistics().second == collections + (i - 1) / threshold,
                    "Batched pressure changed the single-mutator collection interval");
        }
    }
    heap.collect();
    heap.collection_threshold(129);
    std::thread worker([&] {
        ThreadContext context;
        heap.attach(&context);
        for (int i = 0; i < 71; ++i) allocate<Cell>();
        heap.detach(&context);
    });
    { NativeRegion waiting; worker.join(); }
    require(heap.statistics().first == 71, "Thread detach lost queued objects");
    const auto collections = heap.statistics().second;
    for (int i = 0; i < 58; ++i) allocate<Cell>();
    require(heap.statistics().second == collections, "Detached pressure collected too early");
    allocate<Cell>();
    require(heap.statistics().second == collections + 1 && heap.statistics().first == 1,
            "Thread detach lost the partial allocation batch");

    bool reattached_pressure = false;
    std::thread reattacher([&] {
        Heap isolated;
        ThreadContext first, second;
        isolated.attach(&first);
        isolated.collection_threshold(65);
        for (int i = 0; i < 48; ++i) allocate<Cell>();
        isolated.detach(&first);
        isolated.attach(&second);
        for (int i = 0; i < 17; ++i) allocate<Cell>();
        const auto full = isolated.statistics();
        allocate<Cell>();
        const auto collected = isolated.statistics();
        reattached_pressure = full.first == 65 && full.second == 0
                && collected.first == 1 && collected.second == 1;
        isolated.detach(&second);
    });
    { NativeRegion waiting; reattacher.join(); }
    require(reattached_pressure, "Reattached mutator ignored pressure from a previous attachment");

    // A worker arriving after a whole allocation batch must see the
    // published prefix, even when the owner has not collected or detached.
    bool visible = false;
    std::thread owner([&] {
        Heap isolated;
        ThreadContext first;
        isolated.attach(&first);
        isolated.collection_threshold(65);
        allocate_shell<Cell>();
        {
            LocalRoot<Cell> kept(try_allocate_shell<Cell>(&first));
            for (int i = 2; i < 64; ++i) allocate_shell<Cell>();
            std::thread joining([&] {
                ThreadContext second;
                isolated.attach(&second);
                allocate_shell<Cell>();
                const auto full = isolated.statistics();
                allocate_shell<Cell>();
                const auto collected = isolated.statistics();
                visible = full.first == 65 && full.second == 0
                        && collected.first == 2 && collected.second == 1;
                isolated.detach(&second);
            });
            { NativeRegion waiting; joining.join(); }
            visible = visible && kept.get() && kept->value == 41 && !try_allocate_shell<Cell>(&first);
        }
        isolated.detach(&first);
    });
    { NativeRegion waiting; owner.join(); }
    require(visible, "A joining mutator missed the earlier shell allocation batch or its live root");
}

void concurrent_pressure(Heap& heap) {
    heap.collection_threshold(129);
    std::atomic<int> ready{0};
    std::atomic<bool> resume{false}, intact{true};
    auto waiting_mutator = [&] {
        ThreadContext context;
        heap.attach(&context);
        {
            LocalRoot<Cell> last;
            for (int i = 0; i < 63; ++i) last.set(allocate<Cell>());
            {
                NativeRegion waiting;
                ready.fetch_add(1);
                while (!resume.load()) std::this_thread::yield();
            }
            if (last->value != 41) intact.store(false);
        }
        heap.detach(&context);
    };
    std::thread first(waiting_mutator), second(waiting_mutator);
    while (ready.load() != 2) safepoint();
    const auto collections = heap.statistics().second;
    for (int i = 0; i < 129; ++i) allocate<Cell>();
    bool correct = heap.statistics().first == 255 && heap.statistics().second == collections;
    allocate<Cell>();
    correct = correct && heap.statistics().first == 3 && heap.statistics().second == collections + 1;
    resume.store(true);
    { NativeRegion waiting; first.join(); second.join(); }
    require(correct && intact.load(), "Concurrent partial batches lost roots or exceeded the pressure bound");
}

void safepoint_progress(Heap& heap) {
    std::atomic<bool> ready{false}, done{false};
    std::atomic<int> resumed{0};
    std::thread worker([&] {
        ThreadContext context;
        heap.attach(&context);
        ready.store(true);
        while (!done.load()) {
            if (heap.collection_pending()) {
                heap.poll();
                ++resumed;
            }
        }
        heap.detach(&context);
    });
    while (!ready.load()) std::this_thread::yield();
    bool progressed = true;
    for (int cycle = 0; cycle < 512; ++cycle) {
        heap.collect();
        // The current wakeup may be pending, but all earlier ones must have returned.
        if (resumed.load() < cycle) progressed = false;
    }
    done.store(true);
    { NativeRegion waiting; worker.join(); }
    require(progressed, "Repeated collection starved a managed thread at a safepoint");
}

void automatic_pressure(Heap& heap) {
    // A survivor budget not divisible by 64 exercises the partial final batch.
    LocalRoot<ReferenceArray> retained(ReferenceArray::create(1030, "[Ljava/lang/Object;", 0));
    for (int i = 0; i < retained->length; ++i) retained->elements[i].set(allocate<Cell>());
    const std::size_t budget = 4 * 1031;
    for (int pass = 0; pass < 2; ++pass) {
        heap.collect();
        const auto collections = heap.statistics().second;
        for (std::size_t i = 0; i < budget; ++i) allocate<Cell>();
        require(heap.statistics().second == collections, "Automatic pressure collected before its budget");
        for (int i = 0; i < 64; ++i) allocate<Cell>();
        require(heap.statistics().second == collections + 1,
                "Automatic object pressure was lost or exceeded one partial batch");
        require(static_cast<Cell*>(retained->elements[1029].get())->value == 41,
                "Automatic collection lost a retained graph");
    }
    heap.collect();
    const auto collections = heap.statistics().second;
    for (int i = 0; i < 4064; ++i) allocate<Cell>();
    std::thread worker([&] {
        ThreadContext context;
        heap.attach(&context);
        for (int i = 0; i < 100; ++i) allocate<Cell>();
        heap.detach(&context);
    });
    { NativeRegion waiting; worker.join(); }
    // Either the worker or this next allocation may collect. A partially
    // reported worker must not erase pressure or lose the main thread's graph.
    allocate<Cell>();
    const auto statistics = heap.statistics();
    require(statistics.second == collections + 1 && statistics.first >= 1031 && statistics.first <= 1095
            && static_cast<Cell*>(retained->elements[1029].get())->value == 41,
            "Thread detach lost automatic collection pressure or retained objects");
}

void byte_pressure(Heap& heap) {
    // A few large arrays must cause collection before the object-count limit.
    // Keep an older array and a reference-only child live through repeated sweeps.
    LocalRoot<Cell> value(allocate<Cell>());
    LocalRoot<ReferenceArray> retained(ReferenceArray::create(65536, "[Ljava/lang/Object;", 0));
    retained->elements[65535].set(value.get());
    value.set(nullptr);
    const auto collections = heap.statistics().second;
    for (int pass = 0; pass < 40; ++pass) {
        LocalRoot<ReferenceArray> array(ReferenceArray::create(65536, "[Ljava/lang/Object;", 0));
        for (int i = 0; i < 65536; ++i) {
            require(array->elements[i].get() == nullptr, "Reused reference storage was not initialized");
            array->elements[i].set(retained.get());
        }
    }
    require(heap.statistics().second > collections && heap.statistics().first < 20,
            "Large discarded arrays bypassed byte-based collection pressure");
    heap.collect();
    require(heap.statistics().first == 2
            && static_cast<Cell*>(retained->elements[65535].get())->value == 41,
            "Byte-based collection lost an older array or its child");
    // An explicit interval remains an object-count control even for large arrays.
    heap.collection_threshold(4097);
    const auto explicit_collections = heap.statistics().second;
    for (int i = 0; i < 12; ++i) PrimitiveArray<std::int64_t>::create(65536, "[J");
    require(heap.statistics().second == explicit_collections, "Byte pressure overrode an explicit GC interval");
}

void byte_detach(Heap& heap) {
    constexpr std::size_t limit = 4 * 1024 * 1024;
    std::size_t detached_bytes = 0;
    std::uint64_t retained = 0;
    std::thread worker([&] {
        ThreadContext context;
        heap.attach(&context);
        for (int i = 0; i < 7; ++i) {
            LocalRoot<ReferenceArray> array(ReferenceArray::create(32768, "[Ljava/lang/Object;", 0));
            detached_bytes += managed_allocation_size(array.get());
            if (i == 0) retained = heap.retain(array.get());
        }
        heap.detach(&context);
    });
    { NativeRegion waiting; worker.join(); }
    require(heap.statistics().first == 7 && heap.statistics().second == 0,
            "Detached thread lost its large allocations");
    // Measure actual size classes. Neither thread should trigger the first
    // collection on its own, and the threshold is checked before allocation.
    std::size_t total = detached_bytes;
    while (total < limit) {
        auto array = PrimitiveArray<std::int64_t>::create(32768, "[J");
        const auto bytes = managed_allocation_size(array);
        require(bytes >= 32768 * sizeof(std::int64_t), "Array size excludes its payload");
        total += bytes;
    }
    require(total - detached_bytes < limit && heap.statistics().second == 0,
            "Byte collection did not wait for combined pressure");
    allocate<Cell>();
    const bool correct = heap.statistics().second == 1
            && static_cast<ReferenceArray*>(heap.resolve(retained))->length == 32768;
    heap.release(retained);
    require(correct,
            "Thread detach lost byte pressure or its exported array");
}

void byte_survivors(Heap& heap) {
    LocalRoot<PrimitiveArray<std::uint8_t>> retained(PrimitiveArray<std::uint8_t>::create(8 * 1024 * 1024, "[B"));
    retained->elements[0].set(19);
    allocate<Cell>(); // Collect, then pace the next collection against live bytes.
    const auto collections = heap.statistics().second;
    require(collections == 1, "Large surviving array did not trigger byte pressure");
    for (int i = 0; i < 20; ++i) PrimitiveArray<std::int32_t>::create(32768, "[I");
    require(heap.statistics().second == collections && retained->elements[0].get() == 19,
            "Live bytes caused excessive collections or lost the surviving array");
}

void cache_budget(Heap& heap) {
    std::atomic<int> ready{0};
    std::atomic<bool> resume{false};
    ManagedArena* arenas[2]{};
    auto work = [&](int index) {
        ThreadContext context;
        heap.attach(&context);
        for (int i = 0; i < 160; ++i) ReferenceArray::create(4096, "[Ljava/lang/Object;", 0);
        arenas[index] = context.arena;
        {
            NativeRegion waiting;
            ready.fetch_add(1);
            while (!resume.load()) std::this_thread::yield();
        }
        heap.detach(&context);
    };
    std::thread first(work, 0), second(work, 1);
    while (ready.load() != 2) safepoint();
    heap.collect();
    const auto reserved = arenas[0]->reserved_bytes() + arenas[1]->reserved_bytes()
            + current_thread()->arena->reserved_bytes();
    const bool correct = heap.statistics().first == 0 && reserved <= 8 * 1024 * 1024;
    resume.store(true);
    { NativeRegion waiting; first.join(); second.join(); }
    require(correct, "Empty-page cache multiplied its budget by the thread count");
    require(arenas[0]->reserved_bytes() == 0 && arenas[1]->reserved_bytes() == 0,
            "Detached medium-array arenas retained empty pages");
}
void arena_ownership(Heap& heap) {
    heap.collection_threshold(100000);
    // Exercise both an interior hole and a dead suffix with real monitors.
    // A plain shell can still trace a leaf and must release its monitor.
    {
        auto first = allocate_shell<PlainCell>();
        const auto hole = reinterpret_cast<std::uintptr_t>(first);
        std::weak_ptr<Monitor> interior = first->monitor();
        LocalRoot<PlainCell> kept(allocate_shell<PlainCell>());
        auto child = allocate_shell<LeafCell>();
        child->value = 19;
        kept->next.set(child);
        std::weak_ptr<Monitor> live = child->monitor();
        std::weak_ptr<Monitor> tail = allocate_shell<LeafCell>()->monitor();
        heap.collect();
        require(interior.expired() && tail.expired() && !live.expired(),
                "Shell sweep did not respect monitor lifetimes");
        require(heap.statistics().first == 2 && static_cast<LeafCell*>(kept->next.get())->value == 19,
                "Plain shell lost a reachable leaf");
        auto reused = try_allocate_shell<PlainCell>(current_thread());
        require(reused && reinterpret_cast<std::uintptr_t>(reused) == hole && !reused->next.get(),
                "A recycled shell did not reuse and initialize the interior hole");
        std::weak_ptr<Monitor> recycled = reused->monitor();
        kept->next.set(nullptr);
        heap.collect();
        require(live.expired() && recycled.expired() && heap.statistics().first == 1,
                "Dropped leaf or recycled shell retained its monitor");
        require(!allocate_shell<PlainCell>()->next.get() && allocate_shell<LeafCell>()->value == 0,
                "Recycled shell storage was not initialized");
    }
    heap.collect();
    // A sweep can encounter several runs of ordinary shells interleaved
    // with native cleanup, on full pages and on a partially filled page.
    {
        LocalRoot<PlainCell> prefix(allocate_shell<PlainCell>());
        std::atomic<int> destroyed{0};
        for (int pass = 1; pass <= 2; ++pass) {
            for (int i = 0; i < 37; ++i) {
                allocate<Cleanup>(destroyed, true);
                for (int j = 0; j < 43; ++j)
                    allocate_shell<PlainCell>()->next.set(prefix.get());
            }
            heap.collect();
            require(destroyed.load() == pass * 37 && heap.statistics().first == 1,
                    "Mixed pages lost native cleanup or retained dead shells");
            require(!prefix->next.get(), "Reused a live shell while reclaiming a mixed page");
        }
    }
    heap.collect();
    // This isolated heap fits this batch in one page. A complete sweep
    // should restart contiguous allocation without stale ownership bits.
    std::uintptr_t slots[32];
    for (auto& slot : slots) slot = reinterpret_cast<std::uintptr_t>(allocate<Cell>());
    heap.collect();
    for (auto slot : slots) {
        auto cell = allocate<Cell>();
        require(reinterpret_cast<std::uintptr_t>(cell) == slot && cell->value == 41,
                "Empty page failed to restart at its first slot");
    }
    heap.collect();
    // A surviving prefix prevents a whole-page reset. The dead suffix must
    // still be allocated in address order without reusing the survivor.
    {
        LocalRoot<Cell> prefix(allocate<Cell>());
        prefix->value = 73;
        for (auto& slot : slots) slot = reinterpret_cast<std::uintptr_t>(allocate<Cell>());
        heap.collect();
        for (auto slot : slots) {
            auto cell = allocate<Cell>();
            require(reinterpret_cast<std::uintptr_t>(cell) == slot && cell->value == 41,
                    "Small object suffix was not reclaimed in allocation order");
        }
        require(prefix->value == 73 && heap.statistics().first == 33, "Reclaimed a live prefix");
    }
    heap.collect();
    // Leave a hole open across a second sweep which shortens the tail.
    // Once that hole is filled, fresh slots must start after the survivor.
    {
        const auto low = reinterpret_cast<std::uintptr_t>(allocate<Cell>());
        const auto high = reinterpret_cast<std::uintptr_t>(allocate<Cell>());
        LocalRoot<Cell> middle(allocate<Cell>());
        middle->value = 53;
        LocalRoot<Cell> last(allocate<Cell>());
        const auto tail = reinterpret_cast<std::uintptr_t>(last.get());
        heap.collect();
        LocalRoot<Cell> first(allocate_shell<Cell>());
        const auto reused = reinterpret_cast<std::uintptr_t>(first.get());
        require(reused == low || reused == high, "Lost the first free-list slot");
        first->value = 67;
        last.set(nullptr);
        heap.collect();
        auto second = allocate_shell<Cell>();
        auto fresh = allocate_shell<Cell>();
        require(reinterpret_cast<std::uintptr_t>(second) == (reused == low ? high : low)
                && reinterpret_cast<std::uintptr_t>(fresh) == tail
                && middle->value == 53 && first->value == 67 && heap.statistics().first == 4,
                "Mixed hole and tail reuse lost a survivor or the next fresh slot");
    }
    heap.collect();
    // Allocation alone does not transfer native ownership to the collector.
    auto raw = new Cell();
    allocate<Cell>();
    heap.collect();
    require(raw->value == 41 && heap.statistics().first == 0,
            "Arena sweep collected an unadopted native object");
    heap.adopt(raw);
    {
        LocalRoot<Cell> retained(raw);
        for (int i = 0; i < 3000; ++i) allocate<Cell>();
        heap.collect();
        require(retained->value == 41 && heap.statistics().first == 1,
                "Arena slots lost explicit adoption or a retained object");
        require(current_thread()->allocation_queue.empty(), "Pooled ownership still used a pointer queue");
    }
    heap.collect();
    auto replacement = new Cell();
    heap.collect();
    require(replacement->value == 41 && heap.statistics().first == 0,
            "A reused native block retained a stale GC ownership tag");
    delete replacement;
    // Pooled arrays can share partially occupied pages with raw storage.
    // Reusing a dead slot must reconstruct its payload at Java zero.
    {
        using IntArray = PrimitiveArray<std::int32_t>;
        auto raw_storage = managed_allocate(IntArray::allocation_size(256));
        LocalRoot<IntArray> kept(IntArray::create(256, "[I"));
        kept->elements[255].set(91);
        for (int i = 0; i < 34; ++i) {
            auto dead = IntArray::create(256, "[I");
            dead->elements[255].set(47);
            ReferenceArray::create(1024, "[Ljava/lang/Object;", 0);
        }
        require(current_thread()->allocation_queue.empty(), "Medium arrays needed a pointer queue");
        IntArray::create(4096, "[I");
        require(current_thread()->allocation_queue.size() == 1, "Large array missing from the pointer queue");
        heap.collect();
        require(heap.statistics().first == 1 && kept->elements[255].get() == 91,
                "Partial array page lost a live slot");
        for (int i = 0; i < 34; ++i)
            require(IntArray::create(256, "[I")->elements[255].get() == 0, "Array slot was not cleared");
        managed_deallocate(raw_storage);
    }
    heap.collect();
    {
        LocalRoot<Cell> child(allocate<Cell>());
        LocalRoot<FailingTrace> parent(allocate<FailingTrace>(child.get()));
        child.set(nullptr);
        bool rejected = false;
        try { heap.collect(); } catch (const std::bad_alloc&) { rejected = true; }
        require(rejected && !parent->marked && !parent->child->marked,
                "Failed marking left arena-owned objects marked");
        parent->fail = false;
        heap.collect();
        require(heap.statistics().first == 2 && static_cast<Cell*>(parent->child)->value == 41,
                "Collection after failed marking lost an arena-owned edge");
        // Exercise repeated all-live cycles, including duplicate roots, then
        // drop an edge without allocating. A stale mark must not keep it live.
        LocalRoot<FailingTrace> duplicate(parent.get());
        for (int i = 0; i < 5; ++i) heap.collect();
        require(heap.statistics().first == 2, "Repeated roots double-counted an object");
        Cell external;
        LocalRoot<Cell> borrowed(&external);
        parent->child = nullptr;
        heap.collect();
        require(heap.statistics().first == 1, "External root or previous mark retained an unreachable child");
        heap.collect();
        parent->fail = true;
        rejected = false;
        try { heap.collect(); } catch (const std::bad_alloc&) { rejected = true; }
        require(rejected && !parent->marked, "Failed mark after an all-live cycle was not cleared");
        parent->fail = false;
        heap.collect();
        require(heap.statistics().first == 1, "Collection did not recover after alternating marks");
    }
    heap.collect();
    // Enumeration must retain virtual/native cleanup, both during a collection
    // and when an arena with adopted objects outlives its allocating thread.
    std::atomic<int> destroyed{0};
    {
        LocalRoot<Cleanup> retained(allocate<Cleanup>(destroyed));
        for (int i = 0; i < 1000; ++i) allocate<Cleanup>(destroyed);
        heap.collect();
        require(destroyed.load() == 1000 && *retained->native_resource == 73,
                "Arena sweep skipped derived cleanup or destroyed a rooted object");
    }
    heap.collect();
    require(destroyed.load() == 1001, "Arena sweep destroyed a native resource twice");
    std::thread worker([&] {
        Heap temporary;
        ThreadContext context;
        temporary.attach(&context);
        allocate<Cleanup>(destroyed);
        temporary.detach(&context);
    });
    { NativeRegion waiting; worker.join(); }
    require(destroyed.load() == 1002, "Heap teardown skipped an adopted arena object");
}
}

int main(int argc, char** argv) {
    try {
        if (argc != 2) throw std::invalid_argument("Expected one isolated contract");
        bool rejected = false;
        try { allocate<Cell>(); } catch (const std::logic_error&) { rejected = true; }
        require(rejected, "Unattached allocation was accepted");
        // A distinct heap detects accidental use of the process singleton.
        Heap heap;
        ThreadContext thread;
        heap.attach(&thread);
        const std::string contract = argv[1];
        if (contract == "shells") shells(heap);
        else if (contract == "arrays") arrays(heap);
        else if (contract == "failures") failures(heap);
        else if (contract == "pressure") pressure(heap);
        else if (contract == "concurrent-pressure") concurrent_pressure(heap);
        else if (contract == "safepoint-progress") safepoint_progress(heap);
        else if (contract == "automatic-pressure") automatic_pressure(heap);
        else if (contract == "byte-pressure") byte_pressure(heap);
        else if (contract == "byte-detach") byte_detach(heap);
        else if (contract == "byte-survivors") byte_survivors(heap);
        else if (contract == "cache-budget") {
            // Exercise both orderings of a mutator entering native code and
            // the other requesting collection under allocation pressure.
            for (int pass = 0; pass < 32; ++pass) cache_budget(heap);
        }
        else if (contract == "arena-ownership") arena_ownership(heap);
        else throw std::invalid_argument("Unknown isolated contract");
        heap.collect();
        require(heap.statistics().first == 0, "Isolated contract leaked managed objects");
        heap.detach(&thread);
        std::cout << contract << "-ok\n";
        return 0;
    } catch (const std::exception& error) { std::cerr << error.what() << '\n'; return 1; }
}
