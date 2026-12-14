#include "jn_runtime.hpp"
#include "jn_arrays.hpp"
#include "jn_array_algorithms.hpp"
#include "jn_abi.h"
#include "jn_abi.hpp"
#include "jn_native_storage.hpp"
#include <thread>
#include <iostream>
#include <string>
#include <cfenv>
#if defined(__SSE2__) || defined(_M_X64)
#include <xmmintrin.h>
#endif

namespace {
void require(bool ok, const char* message) { if (!ok) throw std::runtime_error(message); }
void bounded_native_errors() {
    require(jnative::invoke_bounded_native([] { return 37; }) == 37, "Scalar native result changed");
    require(jnative::invoke_bounded_native([](std::int32_t first, std::int64_t second) {
        return first + second;
    }, std::int32_t(-1), std::int64_t(38)) == 37, "Scalar native argument conversion changed");
    bool called = false;
    jnative::invoke_bounded_native([&] { called = true; });
    require(called, "Void native call was skipped");
    for (int kind = 0; kind < 3; ++kind) {
        bool caught = false;
        try {
            jnative::invoke_bounded_native([&]() -> int {
                if (kind == 0) jnative::raise("java/lang/IllegalArgumentException");
                if (kind == 1) throw std::bad_alloc();
                throw std::runtime_error("scalar native failure");
            });
        } catch (const jnative::Thrown& error) {
            const char* expected = kind == 0 ? "java/lang/IllegalArgumentException"
                    : kind == 1 ? "java/lang/OutOfMemoryError" : "java/lang/RuntimeException";
            caught = std::string(error.object()->type_name()) == expected;
        }
        require(caught, "Scalar native exception conversion changed");
    }
}
struct Node final : jnative::Object {
    jnative::ManagedField<Node*> next;
    jnative::ManagedField<std::int32_t> value;
    void trace(jnative::Tracer& tracer) override { tracer.visit(next.get()); }
};
struct InitializationProbe final : jnative::Object {
    std::atomic<bool>& destroyed;
    explicit InitializationProbe(std::atomic<bool>& destroyed) : destroyed(destroyed) {}
    ~InitializationProbe() { destroyed.store(true, std::memory_order_release); }
};
void native_import_errors() {
    jnative::LocalRoot<jnative::Throwable> failure(
        jnative::allocate<jnative::Throwable>("java/lang/IllegalStateException"));
    failure->message.set(jnative::allocate<jnative::String>(u"native callback"));
    jnative::BorrowedHandle borrowed(failure.get());
    jnative::NativeCallError outer;
    {
        jnative::NativeCallError inner;
        require(jn_set_exception(borrowed.id()) == JN_OK, "Nested callback exception was rejected");
        bool caught = false;
        try { inner.check(); }
        catch (const jnative::Thrown& error) { caught = error.object() == failure.get(); }
        require(caught && jn_error_status() == JN_OK, "Nested callback lost exception identity or error cleanup");
    }
    outer.check();
    require(jn_set_exception(borrowed.id()) == JN_OK, "Outer callback exception was rejected");
    {
        jnative::NativeRegion native;
        std::thread foreign([] { jn_clear_error(); });
        foreign.join();
    }
    bool caught = false;
    try { outer.check(); }
    catch (const jnative::Thrown& error) { caught = error.object() == failure.get(); }
    require(caught, "Another thread changed a captured native error slot");
    jnative::NativeCallError reference;
    jn_handle result = 0;
    const uint8_t bytes[] = {'r', 'e', 's', 'u', 'l', 't'};
    require(jn_string_from_utf8(bytes, sizeof(bytes), &result) == JN_OK, "Native result creation failed");
    require(jn_set_exception(borrowed.id()) == JN_OK, "Reference callback exception was rejected");
    caught = false;
    try { reference.import_reference(result, "java/lang/String", {}); }
    catch (const jnative::Thrown& error) { caught = error.object() == failure.get(); }
    require(caught && jn_release(result) == JN_INVALID_ARGUMENT, "Failed reference import leaked its owned result");
    require(jn_set_exception(borrowed.id()) == JN_OK, "Stale error setup failed");
    jnative::NativeCallError next;
    next.check();
    require(jn_error_status() == JN_OK && jn_take_exception() == 0, "Next import retained a stale exception");
}
void native_storage() {
    auto& heap = jnative::Heap::instance();
    heap.collection_threshold(1);
    jn_handle expired = 0;
    {
        jnative::BorrowedHandle integers(jnative::new_array("[I", 16));
        jnative::BorrowedHandle floats(jnative::new_array("[F", 4));
        jnative::BorrowedHandle text(jnative::allocate<jnative::String>(u"native \u03a9 \U0001f680"));
        jnative::BorrowedHandle buffer(jnative::buffer_allocate(32));
        jnative::buffer_position(heap.resolve(buffer.id()), 3);
        jnative::BorrowedHandle view(jnative::buffer_view(heap.resolve(buffer.id()), true, false));
        jnative::BorrowedHandle read_only(jnative::buffer_view(heap.resolve(view.id()), false, true));
        jnative::BorrowedHandle heap_buffer(jnative::buffer_allocate_heap(8));
        jnative::BorrowedHandle empty(jnative::buffer_allocate(0));
        expired = integers.id();
        bool correct = true;
        std::atomic<int> collections{0};
        {
            jnative::NativeRegion native;
            std::thread collector([&] {
                jnative::ThreadAttachment attached;
                for (int i = 0; i < 200; ++i) {
                    heap.collect();
                    ++collections;
                }
            });
            jnative::NativeArrayStorage<std::int32_t> values(integers.id());
            jnative::NativeArrayStorage<float> floating(floats.id());
            std::int32_t source[16], destination[16];
            float float_source[] = {-0.0f, std::numeric_limits<float>::denorm_min(),
                std::numeric_limits<float>::infinity(), std::numeric_limits<float>::quiet_NaN()};
            float float_destination[4];
            for (int pass = 0; pass < 4000; ++pass) {
                for (int i = 0; i < 16; ++i) source[i] = pass + i;
                values.copy_from(source, 0, 16);
                values.copy_to(destination, 0, 16);
                correct &= std::memcmp(source, destination, sizeof(source)) == 0;
                floating.copy_from(float_source, 0, 4);
                floating.copy_to(float_destination, 0, 4);
                correct &= std::memcmp(float_source, float_destination, sizeof(float_source)) == 0;
                correct &= jnative::native_string_storage(text.id()) == u"native \u03a9 \U0001f680";
                auto data = jnative::native_buffer_storage(view.id(), 8, true);
                data[0] = static_cast<std::uint8_t>(pass);
                correct &= jnative::native_buffer_storage(read_only.id(), 8, false)[0] == data[0];
                correct &= jnative::current_thread()->state == jnative::ThreadState::in_native;
            }
            collector.join();
            require(jnative::native_buffer_storage(empty.id(), 0, false) == nullptr,
                    "Empty native buffer pointer changed");
            values.copy_to(nullptr, 16, 0);
            values.copy_from(nullptr, 16, 0);
            try { values.copy_to(destination, 0, INT32_MAX); require(false, "Oversized native array read"); }
            catch (const std::invalid_argument&) {}
            try { values.copy_from(source, -1, 1); require(false, "Negative native array write"); }
            catch (const std::invalid_argument&) {}
            try { values.copy_from(nullptr, 0, 1); require(false, "Null native array source"); }
            catch (const std::invalid_argument&) {}
            try { jnative::NativeArrayStorage<float> wrong(integers.id()); require(false, "Incorrect native array type"); }
            catch (const std::invalid_argument&) {}
            try { jnative::native_string_storage(integers.id()); require(false, "Incorrect native string type"); }
            catch (const std::invalid_argument&) {}
            try { jnative::native_buffer_storage(read_only.id(), 1, true); require(false, "Native read-only buffer write"); }
            catch (const std::invalid_argument&) {}
            try { jnative::native_buffer_storage(view.id(), 30, false); require(false, "Native buffer overread"); }
            catch (const std::invalid_argument&) {}
            try { jnative::native_buffer_storage(heap_buffer.id(), 1, false); require(false, "Native heap buffer accepted"); }
            catch (const std::invalid_argument&) {}
        }
        require(correct && collections == 200, "Native storage did not survive concurrent collection");
    }
    try { jnative::NativeArrayStorage<std::int32_t> stale(expired); require(false, "Expired native storage token"); }
    catch (const std::logic_error&) {}
    heap.collect();
    require(heap.statistics().first == 0, "Native storage retained expired objects");
}
void recursive_initialization() {
    auto& heap = jnative::Heap::instance();
    std::atomic<bool> destroyed{false}, collecting{false};
    jnative::ClassInitialization initialization;
    initialization.run([&] {
        // A bounded same-class helper may hold a reference in an ordinary C++
        // local. Recursive initialization must not introduce a hidden safepoint.
        auto* value = jnative::allocate<InitializationProbe>(destroyed);
        std::thread worker([&] {
            jnative::ThreadAttachment attached;
            collecting.store(true, std::memory_order_release);
            heap.collect();
        });
        while (!collecting.load(std::memory_order_acquire)) std::this_thread::yield();
        for (int i = 0; i < 10000; ++i)
            initialization.run([] { throw std::logic_error("Recursive initializer executed twice"); });
        const bool survived = !destroyed.load(std::memory_order_acquire);
        jnative::LocalRoot<> retained(survived ? value : nullptr);
        { jnative::NativeRegion waiting; worker.join(); }
        require(survived, "Recursive initialization collected a bounded helper's reference");
        require(!initialization.completed(), "Recursive initialization published completion early");
    });
    require(initialization.completed(), "Initialization did not publish completion");
    heap.collect();
    require(destroyed.load(std::memory_order_acquire), "Initialization probe remained rooted");
}
void floating_environments() {
    jnative::platform::FloatingState original{};
    jnative::platform::save_floating(original);
    const int modes[] = { FE_DOWNWARD, FE_UPWARD, FE_TOWARDZERO };
    for (int mode : modes) {
        std::fesetenv(FE_DFL_ENV);
        std::fesetround(mode);
        std::feraiseexcept(FE_INVALID | FE_INEXACT);
#if defined(__SSE2__) || defined(_M_X64)
        const unsigned native_control = _mm_getcsr() | (1u << 15) | (1u << 6);
        _mm_setcsr(native_control);
#endif
        {
            jnative::FloatingEnvironment java;
            require(std::fegetround() == FE_TONEAREST, "Java entry inherited native rounding");
            require(std::fetestexcept(FE_ALL_EXCEPT) == 0, "Java entry inherited native exceptions");
#if defined(__SSE2__) || defined(_M_X64)
            require((_mm_getcsr() & ((1u << 15) | (1u << 6) | (3u << 13))) == 0,
                    "Java entry inherited flush-to-zero or SIMD rounding");
#endif
            std::fesetround(FE_DOWNWARD);
            {
                jnative::FloatingEnvironment nested;
                require(std::fegetround() == FE_TONEAREST, "Nested entry inherited rounding");
                std::feraiseexcept(FE_OVERFLOW);
            }
            require(std::fegetround() == FE_DOWNWARD, "Nested exit changed native rounding");
            require(std::fetestexcept(FE_ALL_EXCEPT) == 0, "Nested exit leaked floating exceptions");
        }
        require(std::fegetround() == mode, "Java exit changed native rounding");
        require((std::fetestexcept(FE_ALL_EXCEPT) & (FE_INVALID | FE_INEXACT))
                        == (FE_INVALID | FE_INEXACT), "Java exit lost native exceptions");
#if defined(__SSE2__) || defined(_M_X64)
        require(_mm_getcsr() == native_control, "Java exit changed native SIMD environment");
#endif
    }
    jnative::platform::restore_floating(original);
}
void managed_storage_access() {
    auto& heap = jnative::Heap::instance();
    jnative::LocalRoot<Node> root(jnative::allocate<Node>());
    jnative::BorrowedHandle borrowed(root.get());
    {
        jnative::NativeRegion native;
        std::fesetround(FE_DOWNWARD);
        {
            jnative::ManagedAccess access;
            require(jnative::current_thread()->state == jnative::ThreadState::running_managed,
                    "Storage access did not enter managed execution");
            auto value = static_cast<Node*>(heap.resolve(borrowed.id()));
            value->value.set(27);
            heap.collect();
            require(value->value.get() == 27, "Storage access lost its borrowed root");
            require(std::fegetround() == FE_DOWNWARD, "Storage access changed native rounding");
            {
                jnative::ManagedEntry callback;
                require(std::fegetround() == FE_TONEAREST, "Nested Java callback inherited native rounding");
            }
            require(std::fegetround() == FE_DOWNWARD, "Java callback did not restore native rounding");
        }
        require(jnative::current_thread()->state == jnative::ThreadState::in_native,
                "Storage access did not restore the native state");
        require(std::fegetround() == FE_DOWNWARD, "Storage access exit changed native rounding");
    }
    require(std::fegetround() == FE_TONEAREST, "Import exit did not restore Java rounding");
}
void generated_import_environments() {
    jnative::platform::FloatingState original{};
    jnative::platform::save_floating(original);
    std::fesetround(FE_DOWNWARD);
    std::feraiseexcept(FE_INVALID | FE_INEXACT);
#if defined(__SSE2__) || defined(_M_X64)
    const unsigned caller_control = _mm_getcsr() | (1u << 15) | (1u << 6);
    _mm_setcsr(caller_control);
#endif
    {
        jnative::ManagedEntry entry;
        {
            jnative::JavaNativeRegion native;
            require(jnative::current_thread()->state == jnative::ThreadState::in_native,
                    "Generated import did not cooperate with collection");
            std::fesetround(FE_UPWARD);
            std::feraiseexcept(FE_OVERFLOW);
#if defined(__SSE2__) || defined(_M_X64)
            _mm_setcsr(_mm_getcsr() | (1u << 15) | (1u << 6));
#endif
            {
                jnative::ManagedEntry callback;
                require(std::fegetround() == FE_TONEAREST, "Callback inherited import rounding");
                jnative::Heap::instance().collect();
                {
                    jnative::JavaLeafNativeRegion leaf;
                    std::fesetround(FE_TOWARDZERO);
                }
                require(std::fegetround() == FE_TONEAREST, "Leaf import changed Java rounding");
            }
            require(std::fegetround() == FE_UPWARD, "Callback lost native rounding");
            require((std::fetestexcept(FE_ALL_EXCEPT) & FE_OVERFLOW) != 0,
                    "Callback lost native exception flags");
        }
        require(jnative::current_thread()->state == jnative::ThreadState::running_managed,
                "Generated import did not reenter managed execution");
        require(std::fegetround() == FE_TONEAREST, "Generated import changed Java rounding");
        require(std::fetestexcept(FE_ALL_EXCEPT) == 0, "Generated import leaked native exceptions");
#if defined(__SSE2__) || defined(_M_X64)
        require((_mm_getcsr() & ((1u << 15) | (1u << 6) | (3u << 13))) == 0,
                "Generated import leaked SIMD controls");
#endif
    }
    require(std::fegetround() == FE_DOWNWARD, "Managed exit lost caller rounding");
    require((std::fetestexcept(FE_ALL_EXCEPT) & (FE_INVALID | FE_INEXACT)) == (FE_INVALID | FE_INEXACT),
            "Managed exit lost caller exception flags");
#if defined(__SSE2__) || defined(_M_X64)
    require(_mm_getcsr() == caller_control, "Managed exit lost caller SIMD controls");
#endif
    jnative::platform::restore_floating(original);
}
void roots_and_cycles() {
    auto& heap = jnative::Heap::instance();
    heap.collection_threshold(4);
    {
        jnative::LocalRoot<Node> first(jnative::allocate<Node>());
        jnative::LocalRoot<Node> second(jnative::allocate<Node>());
        first->next.set(second.get());
        second->next.set(first.get());
        first->value.set(42);
        heap.collect();
        require(heap.statistics().first == 2, "Rooted cycle was lost");
        require(second->next.get()->value.get() == 42, "Managed edge was lost");
        {
            jnative::GlobalHandle<Node> handle(first.get());
            first.set(nullptr);
            second.set(nullptr);
            heap.collect();
            require(heap.statistics().first == 2, "Native handle was not traced");
            require(handle.get()->value.get() == 42, "Native handle changed identity");
        }
    }
    heap.collect();
    require(heap.statistics().first == 0, "Unreachable cycle was not reclaimed");
}
void multiple_mutators() {
    auto& heap = jnative::Heap::instance();
    heap.collection_threshold(7);
    std::atomic<int> completed{0};
    auto work = [&] {
        jnative::ThreadAttachment thread;
        jnative::LocalRoot<Node> root(jnative::allocate<Node>());
        for (int i = 0; i < 2000; ++i) {
            jnative::LocalRoot<Node> next(jnative::allocate<Node>());
            next->value.set(i);
            root->next.set(next.get());
            if (i % 11 == 0) heap.collect();
            require(root->next.get()->value.get() == i, "Mutator root corrupted");
            jnative::safepoint();
        }
        ++completed;
    };
    std::thread first(work), second(work);
    {
        jnative::NativeRegion waiting(jnative::ThreadState::blocked_managed);
        first.join();
        second.join();
    }
    require(completed == 2, "Workers did not finish");
    heap.collect();
    require(heap.statistics().first == 0, "Thread detach retained roots");
}
void collection_failure_recovery() {
    using namespace jnative;
    auto& heap = Heap::instance();
    heap.collect();
    heap.collection_threshold(100000);
    struct FailingTrace : Object {
        Object* child = nullptr;
        bool fail = false;
        void trace(Tracer& tracer) override {
            tracer.visit(child);
            if (fail) throw std::bad_alloc();
        }
    };
    {
        LocalRoot<FailingTrace> root(allocate<FailingTrace>());
        heap.collect(); // Put the parent in the old list, its next child in a queue.
        root->child = allocate<Node>();
        allocate<Node>();
        root->fail = true;
        bool caught = false;
        try { heap.collect(); } catch (const std::bad_alloc&) { caught = true; }
        require(caught && !root->marked && !root->child->marked && heap.statistics().first == 3,
                "Failed collection lost ownership or left stale marks");
        root->fail = false;
        heap.collect();
        require(heap.statistics().first == 2 && !root->marked && !root->child->marked,
                "Collection could not recover after failed marking");
    }
    heap.collect();
    require(heap.statistics().first == 0, "Recovered collection leaked survivors");
}
void allocation_queues() {
    auto& heap = jnative::Heap::instance();
    heap.collect();
    heap.collection_threshold(100000);
    {
        jnative::LocalRoot<Node> local(jnative::allocate<Node>());
        local->value.set(31);
        require(heap.statistics().first == 1, "Statistics missed an unflushed allocation");
        jnative::GlobalHandle<Node> exported;
        std::atomic<bool> ready{false}, resume{false};
        std::exception_ptr failure;
        std::thread worker([&] {
            try {
                jnative::ThreadAttachment attached;
                jnative::LocalRoot<Node> parent(jnative::allocate<Node>());
                parent->next.set(jnative::allocate<Node>());
                parent->next.get()->value.set(47);
                jnative::allocate<Node>();
                exported = jnative::GlobalHandle<Node>(parent.get());
                {
                    jnative::NativeRegion waiting;
                    ready.store(true, std::memory_order_release);
                    while (!resume.load(std::memory_order_acquire)) std::this_thread::yield();
                }
                parent->next.set(jnative::allocate<Node>());
                parent->next.get()->value.set(59);
            } catch (...) {
                failure = std::current_exception();
                ready.store(true, std::memory_order_release);
            }
        });
        while (!ready.load(std::memory_order_acquire)) jnative::safepoint();
        bool correct = heap.statistics().first == 4;
        heap.collect();
        correct = correct && heap.statistics().first == 3 && local->value.get() == 31
                && exported.get() && exported.get()->next.get()->value.get() == 47;
        resume.store(true, std::memory_order_release);
        {
            jnative::NativeRegion waiting;
            worker.join();
        }
        if (failure) std::rethrow_exception(failure);
        require(correct, "Collection lost queued objects or retained queued garbage");
        require(heap.statistics().first == 4, "Detach lost its pending allocation queue");
        heap.collect();
        require(heap.statistics().first == 3 && exported.get()->next.get()->value.get() == 59,
                "An object published before detach was not retained");
    }
    heap.collect();
    require(heap.statistics().first == 0, "Allocation queues leaked released objects");
    heap.collection_threshold(1);
    auto collections = heap.statistics().second;
    {
        jnative::LocalRoot<Node> first(jnative::allocate<Node>());
        jnative::LocalRoot<Node> second(jnative::allocate<Node>());
        require(heap.statistics().second == collections + 1,
                "Allocation queues bypassed the requested collection interval");
    }
    heap.collect();
}
void monitor_publication() {
    auto& heap = jnative::Heap::instance();
    jnative::LocalRoot<Node> object(jnative::allocate<Node>());
    std::shared_ptr<jnative::Monitor> peers[8];
    std::thread workers[8];
    for (std::size_t i = 0; i < 8; ++i) {
        auto pointer = object.get();
        workers[i] = std::thread([&, i, pointer] {
            jnative::ThreadAttachment attached;
            peers[i] = pointer->monitor();
            for (int pass = 0; pass < 100; ++pass) {
                jnative::MonitorGuard guard(pointer);
                pointer->value.set(pointer->value.get() + 1);
            }
        });
    }
    {
        jnative::NativeRegion waiting;
        for (auto& worker : workers) worker.join();
    }
    require(object->value.get() == 800, "Concurrent monitor initialization lost exclusion");
    for (const auto& peer : peers)
        require(peer == peers[0], "Concurrent callers observed different monitors");
    std::weak_ptr<jnative::Monitor> weak = peers[0];
    object.set(nullptr);
    heap.collect();
    require(!weak.expired(), "Object collection invalidated retained monitor callbacks");
    for (auto& peer : peers) peer.reset();
    require(weak.expired(), "Monitor publication leaked its shared owner");
}
void exception_roots() {
    auto& heap = jnative::Heap::instance();
    try {
        jnative::LocalRoot<jnative::Throwable> error(jnative::allocate<jnative::Throwable>("java/lang/IllegalArgumentException"));
        error->message.set(jnative::allocate<jnative::String>(u"exception root"));
        throw jnative::Thrown(error.get());
    } catch (const jnative::Thrown& error) {
        heap.collect();
        auto object = dynamic_cast<jnative::Throwable*>(error.object());
        require(jnative::as_string(object->message.get())->value == u"exception root", "Exception was not rooted across unwinding");
    }
    heap.collect();
    require(heap.statistics().first == 0, "Caught exception retained an expired handle");
}
void borrowed_handles() {
    auto& heap = jnative::Heap::instance();
    heap.collection_threshold(1);
    jn_handle expired = 0, retained = 0;
    {
        jnative::LocalRoot<Node> value(jnative::allocate<Node>());
        value->value.set(12345);
        {
            jnative::BorrowedHandle borrowed(value.get());
            expired = borrowed.id();
            value.set(nullptr);
            require(jn_release(expired) == JN_INVALID_ARGUMENT, "Borrowed handle accepted owned release");
            std::atomic<bool> correct{false};
            std::thread reader([&] {
                jnative::ThreadAttachment attached;
                jnative::LocalRoot<Node> root(static_cast<Node*>(heap.resolve(expired)));
                heap.collect();
                correct = root->value.get() == 12345 && jn_retain(expired, &retained) == JN_OK;
            });
            { jnative::NativeRegion waiting; reader.join(); }
            require(correct, "Borrowed handle failed across threads and collection");
            require(retained && retained != expired, "Retain reused a borrowed token");
        }
        heap.collect();
        require(static_cast<Node*>(heap.resolve(retained))->value.get() == 12345,
                "Retained import argument expired with its call");
        jn_handle invalid = 0;
        require(jn_retain(expired, &invalid) == JN_INVALID_ARGUMENT, "Expired borrowed token retained");
        for (int reuse = 0; reuse < 2000; ++reuse) {
            jnative::BorrowedHandle replacement(heap.resolve(retained));
            require(replacement.id() != expired, "Borrowed token aliased slot reuse");
            require(heap.resolve(replacement.id()) == heap.resolve(retained), "Borrowed identity changed");
        }
        {
            std::vector<std::unique_ptr<jnative::BorrowedHandle>> nested;
            for (int depth = 0; depth < 200; ++depth)
                nested.push_back(jnative::make_owned<jnative::BorrowedHandle>(heap.resolve(retained)));
            heap.collect();
            for (const auto& item : nested)
                require(static_cast<Node*>(heap.resolve(item->id()))->value.get() == 12345,
                        "Nested borrowed block lost its root");
            while (!nested.empty()) nested.pop_back();
        }
        require(jn_release(retained) == JN_OK, "Retained borrowed token could not be released");
        jnative::BorrowedHandle null(nullptr);
        require(null.id() == 0, "Null borrowed handle was allocated");
    }
    // Thread-owned blocks can be recycled after detach, without recycling tokens.
    std::atomic<bool> correct{true};
    for (int pass = 0; pass < 12; ++pass) {
        std::thread worker([&] {
            jnative::ThreadAttachment attached;
            jnative::BorrowedHandle value(jnative::allocate<Node>());
            heap.collect();
            if (!heap.resolve(value.id())) correct = false;
            jn_handle invalid = 0;
            if (jn_retain(expired, &invalid) != JN_INVALID_ARGUMENT) correct = false;
            expired = value.id();
        });
        { jnative::NativeRegion waiting; worker.join(); }
    }
    require(correct, "Detached thread's borrowed token aliased a replacement");
    heap.collect();
    require(heap.statistics().first == 0, "Borrowed slots retained expired roots");
}
void borrowed_reuse_race() {
    auto& heap = jnative::Heap::instance();
    jnative::LocalRoot<Node> original(jnative::allocate<Node>());
    jnative::LocalRoot<Node> replacement(jnative::allocate<Node>());
    std::atomic<bool> ready{false}, stop{false}, correct{true};
    std::thread observer;
    {
        jnative::BorrowedHandle borrowed(original.get());
        const auto token = borrowed.id();
        auto expected = original.get();
        observer = std::thread([&, token, expected] {
            jnative::ThreadAttachment attached;
            jnative::NativeRegion native;
            ready.store(true, std::memory_order_release);
            while (!stop.load(std::memory_order_acquire)) {
                try {
                    if (heap.resolve(token) != expected) correct.store(false);
                } catch (const std::logic_error&) {
                    // Expiration is allowed; resolving a replacement is not.
                }
            }
        });
        while (!ready.load(std::memory_order_acquire)) jnative::thread_yield();
    }
    for (int pass = 0; pass < 20000; ++pass) {
        jnative::BorrowedHandle reused(replacement.get());
        if (pass % 200 == 0) heap.collect();
    }
    stop.store(true, std::memory_order_release);
    { jnative::NativeRegion waiting; observer.join(); }
    require(correct, "A stale borrowed token resolved to a replacement object");
}
void monitor_contention() {
    auto& heap = jnative::Heap::instance();
    heap.collection_threshold(1);
    std::atomic<int> count{0};
    std::atomic<jnative::Object*> identity{nullptr};
    std::atomic<bool> inconsistent{false};
    auto work = [&] {
        jnative::ThreadAttachment attached;
        for (int i = 0; i < 300; ++i) {
            jnative::LocalRoot<> object(jnative::class_object("runtime.MonitorContention"));
            auto expected = static_cast<jnative::Object*>(nullptr);
            identity.compare_exchange_strong(expected, object.get());
            if (identity.load() != object.get()) inconsistent = true;
            jnative::MonitorGuard lock(object.get());
            int before = count.load();
            if (i % 5 == 0) heap.collect();
            jnative::thread_yield();
            count.store(before + 1);
        }
    };
    std::thread a(work), b(work);
    { jnative::NativeRegion blocked; a.join(); b.join(); }
    require(!inconsistent, "Class monitor identity changed");
    require(count == 600, "Monitor allowed overlapping owners");
}
void monitor_fast_path() {
    auto& heap = jnative::Heap::instance();
    auto thread = jnative::current_thread();
    const auto previous_roots = thread->held_monitors.size();
    jnative::LocalRoot<Node> object(jnative::allocate<Node>());
    object->value.set(127);
#if defined(JNATIVE_PLATFORM_TRY_LOCK)
    // Nonblocking Java synchronization does not cross a foreign-code boundary.
    jnative::platform::FloatingState original;
    jnative::platform::save_floating(original);
    std::fesetround(FE_UPWARD);
    std::feraiseexcept(FE_INVALID | FE_INEXACT);
    const auto exceptions = std::fetestexcept(FE_ALL_EXCEPT);
    jnative::monitor_enter(object.get());
    jnative::monitor_enter(object.get());
    jnative::monitor_exit(object.get());
    jnative::monitor_exit(object.get());
    bool preserved = std::fegetround() == FE_UPWARD
            && std::fetestexcept(FE_ALL_EXCEPT) == exceptions;
    jnative::platform::restore_floating(original);
    require(preserved, "Uncontended monitor changed the floating environment");
#endif
    std::atomic<bool> done{false};
    std::atomic<int> collections{0};
    std::thread collector([&] {
        jnative::ThreadAttachment attached;
        for (int pass = 0; pass < 40; ++pass) {
            heap.collect();
            collections.fetch_add(1);
        }
        done.store(true, std::memory_order_release);
    });
    bool correct = true;
    const auto deadline = jnative::platform::monotonic_nanos() + 30000000000LL;
    // No safepoint, yield, allocation or native transition in this loop apart
    // from the monitor operations themselves. A fast path must still park.
    while (!done.load(std::memory_order_acquire)
            && jnative::platform::monotonic_nanos() < deadline) {
        jnative::monitor_enter(object.get());
        jnative::monitor_enter(object.get());
        correct = correct && thread->held_monitors.size() == previous_roots + 2
                && object->value.get() == 127;
        jnative::monitor_exit(object.get());
        jnative::monitor_exit(object.get());
        correct = correct && thread->held_monitors.size() == previous_roots;
    }
    bool progressed = done.load(std::memory_order_acquire) && collections.load() == 40;
    // If a regression starves the collector, unblock it before reporting failure.
    { jnative::NativeRegion waiting; collector.join(); }
    require(progressed, "Uncontended monitor loop prevented collection");
    require(correct, "Recursive monitor root ownership changed");
    require(thread->held_monitors.size() == previous_roots, "Monitor roots leaked");
}
}
void platform_contracts() {
    using namespace jnative::platform;
    const std::u16string unicode = u"\u03a9-\U0001f680";
    require(Path(unicode).u16string() == unicode, "UTF-16 path round trip");
    require(Path(Path(unicode).wstring()).u16string() == unicode, "Native wide path round trip");
    try { Path("\xc0\x80").u16string(); require(false, "Overlong UTF-8 accepted"); }
    catch (const std::range_error&) {}
    try { Path(std::u16string(1, char16_t(0xd800))); require(false, "Unpaired surrogate accepted"); }
    catch (const std::range_error&) {}
    if (windows_paths()) {
        require(!Path("\\other").is_absolute() && !Path("C:relative").is_absolute(), "Drive-relative path classification");
        require((Path("C:\\base") / "c:relative").string() == "C:\\base\\relative", "Same-drive relative join");
        require((Path("C:\\base") / "\\other").string() == "C:\\other", "Root-relative join lost its drive");
        require((Path("C:\\base") / "D:relative").string() == "D:relative", "Different-drive join");
        require(Path("\\..\\other").lexically_normal().string() == "\\other", "Root-relative normalization");
        require((Path("\\\\server\\share\\base") / "\\other").string() == "\\\\server\\share\\other", "UNC root join");
    }
    Path directory("runtime-files-" + std::to_string(monotonic_nanos()));
    create_directories(directory);
    Path file = directory / Path(std::u16string(u"report-\u03a9-\U0001f680.txt"));
    { OutputFile output(file, std::ios::binary); output << "unicode content"; }
    require(exists(file), "Unicode file was not created");
    require(file_size(file) == 15, "File size mismatch");
    { InputFile input(file, std::ios::binary); std::string line; std::getline(input, line); require(line == "unicode content", "Unicode file did not round trip"); }
    require((directory / "unused" / ".." / file.filename()).lexically_normal() == file, "Path normalization mismatch");
    require(absolute(file).is_absolute(), "Expected an absolute path");
    require(directory_entries(directory).size() == 1, "Directory listing mismatch");
    Path empty = directory / "empty", copied = directory / "copied";
    { OutputFile output(empty, std::ios::binary); }
    copy_file(empty, copied);
    require(file_size(copied) == 0, "Empty file copy failed");
    require(remove(empty) && remove(copied), "Empty file cleanup failed");
    require(remove(file) && !remove(file), "File removal mismatch");
    require(remove(directory), "Directory removal mismatch");
    require(wall_millis() > 0 && monotonic_nanos() > 0, "Clock unavailable");
    require(jnative::to_text(1.25) == u"1.25", "Decimal formatting mismatch");
    require(jnative::to_text(-0.0) == u"-0.0", "Negative zero formatting mismatch");
    require(jnative::to_text(std::numeric_limits<double>::denorm_min()) == u"4.9E-324", "Subnormal formatting mismatch");
    require(jnative::to_text(-std::numeric_limits<float>::denorm_min()) == u"-1.4E-45", "Negative float subnormal mismatch");
    require(jnative::to_text(std::numeric_limits<double>::max()) == u"1.7976931348623157E308", "Double maximum mismatch");
}
void root_addresses() {
    using namespace jnative;
    auto& heap = Heap::instance();
    RootValue<String> first(allocate<String>(u"first"));
    RootValue<String> second;
    {
        RootAddressFrame<2> roots({first.address(), second.address()});
        second.set(allocate<String>(u"second"));
        heap.collect();
        require(first.get()->value == u"first" && second.get()->value == u"second", "Cold root registration lost a local");
        first.set(allocate<String>(u"replacement"));
        heap.collect();
        require(first.get()->value == u"replacement", "A registered root address missed an assignment");
        try {
            RootValue<String> nested(allocate<String>(u"nested"));
            RootAddressFrame<1> nested_roots({nested.address()});
            LocalRoot<String> local(allocate<String>(u"local"));
            RootFrame<1> frame;
            frame.slot(0) = allocate<String>(u"frame");
            heap.collect();
            require(nested.get()->value == u"nested" && local->value == u"local", "Nested cold roots were lost");
            raise("java/lang/IllegalStateException");
        } catch (const Thrown&) {
            heap.collect();
            require(second.get()->value == u"second", "Unwinding damaged an outer root address frame");
        }
    }
    require(current_thread()->root_addresses == nullptr, "Cold root frame escaped its scope");
}
template<class T> T primitive_sample(std::int32_t index) {
    return index % 3 == 0 ? std::numeric_limits<T>::min()
        : index % 3 == 1 ? std::numeric_limits<T>::max() : static_cast<T>(index);
}
template<> std::uint8_t primitive_sample<std::uint8_t>(std::int32_t index) {
    return static_cast<std::uint8_t>(index % 2);
}
template<> float primitive_sample<float>(std::int32_t index) {
    const std::uint32_t bits[] = {UINT32_C(0x80000000), UINT32_C(0x7fc00007), 1, UINT32_C(0x7f800000)};
    return jnative::bits_float(jnative::signed32(bits[index % 4]));
}
template<> double primitive_sample<double>(std::int32_t index) {
    const std::uint64_t bits[] = {UINT64_C(0x8000000000000000), UINT64_C(0x7ff8000000000007), 1,
        UINT64_C(0x7ff0000000000000)};
    return jnative::bits_double(jnative::signed64(bits[index % 4]));
}
template<class T> void contiguous_primitive_contracts(const char* descriptor) {
    using namespace jnative;
    using Storage = PrimitiveArray<T>;
    using Field = OrdinaryField<T>;
    struct CompactHeader : Array { std::unique_ptr<Field[]> elements; };
    static_assert(sizeof(ArrayElements<T>) == sizeof(Field*), "Elements wrapper must retain pointer layout");
    static_assert(sizeof(Storage) == sizeof(CompactHeader), "Primitive header must contain only base metadata and elements");
    static_assert(!std::is_copy_constructible<Storage>::value && !std::is_move_constructible<Storage>::value,
        "Primitive trailing storage must not be copied or moved");
    static_assert(!std::is_copy_assignable<Storage>::value && !std::is_move_assignable<Storage>::value,
        "Primitive trailing storage must not be assigned");
    static_assert(!std::is_constructible<Storage, std::int32_t, std::string>::value,
        "Primitive shell construction must reserve its trailing storage");
    require(Storage::allocation_size(0) == Storage::payload_offset(), "Empty primitive allocation has a payload");
    require(Storage::allocation_size(1) == Storage::payload_offset() + sizeof(Field), "Primitive allocation size changed");
    for (std::size_t invalid : {static_cast<std::size_t>(INT32_MAX) + 1, std::numeric_limits<std::size_t>::max()}) {
        bool rejected = false;
        try { Storage::allocation_size(invalid); }
        catch (const std::bad_array_new_length&) { rejected = true; }
        require(rejected, "Unrepresentable primitive count was accepted");
    }
    const std::size_t maximum = (std::numeric_limits<std::size_t>::max() - Storage::payload_offset()) / sizeof(Field);
    if (maximum >= static_cast<std::size_t>(INT32_MAX)) {
        require(Storage::allocation_size(INT32_MAX) == Storage::payload_offset()
            + static_cast<std::size_t>(INT32_MAX) * sizeof(Field), "Maximum Java primitive count overflowed");
    } else {
        bool rejected = false;
        try { Storage::allocation_size(INT32_MAX); }
        catch (const std::bad_array_new_length&) { rejected = true; }
        require(rejected, "Primitive byte-size overflow was accepted");
        require(Storage::allocation_size(maximum) <= std::numeric_limits<std::size_t>::max(), "Last safe size failed");
        rejected = false;
        try { Storage::allocation_size(maximum + 1); }
        catch (const std::bad_array_new_length&) { rejected = true; }
        require(rejected, "First overflowing primitive size was accepted");
    }
    bool negative = false;
    try { new_array(descriptor, -1); }
    catch (const Thrown& error) { negative = std::strcmp(error.object()->type_name(), "java/lang/NegativeArraySizeException") == 0; }
    require(negative, "Negative primitive length exception changed");
    for (std::int32_t count : {0, 1, 33, 257, 4097}) {
        LocalRoot<> root(new_array(descriptor, count));
        auto* array = primitive_array<T>(root.get());
        auto* payload = array->elements.get();
        const Storage* const_array = array;
        require(array->data() == payload && const_array->data() == payload,
            "Computed primitive payload differs from elements storage");
        require(reinterpret_cast<std::uintptr_t>(payload) % alignof(Field) == 0, "Primitive payload is misaligned");
        require(reinterpret_cast<unsigned char*>(payload) == reinterpret_cast<unsigned char*>(array)
            + Storage::payload_offset(), "Primitive payload is not in its shell allocation");
        require(array->length == count && std::strcmp(array->type_name(), descriptor) == 0, "Primitive metadata changed");
        for (std::int32_t i = 0; i < count; ++i) {
            T value = payload[i].get(), zero{};
            require(std::memcmp(&value, &zero, sizeof(T)) == 0, "Primitive storage was not initialized to Java zero");
            payload[i].set(primitive_sample<T>(i));
        }
        PrimitiveArrayView<T> view(root.get());
        require(view.length() == count, "Primitive view length changed");
        for (std::int32_t i = 0; i < count; ++i) {
            const T expected = primitive_sample<T>(i), checked = array_get<T>(root.get(), i), viewed = view.get(i);
            require(std::memcmp(&checked, &expected, sizeof(T)) == 0
                && std::memcmp(&viewed, &expected, sizeof(T)) == 0, "Computed primitive access changed bits");
            const T changed = primitive_sample<T>(i + 1);
            view.set(i, changed);
            const T actual = const_array->data()[i].get();
            require(std::memcmp(&actual, &changed, sizeof(T)) == 0, "Computed primitive view store changed bits");
            array_set<T>(root.get(), i, expected);
            const T restored = payload[i].get();
            require(std::memcmp(&restored, &expected, sizeof(T)) == 0, "Computed primitive checked store changed bits");
        }
        LocalRoot<> cloned(array_clone(root.get()));
        LocalRoot<> extended(array_copy_of(root.get(), count + 3));
        LocalRoot<> shortened(array_copy_of(root.get(), count / 2));
        require(std::strcmp(cloned->type_name(), descriptor) == 0
            && std::strcmp(extended->type_name(), descriptor) == 0
            && std::strcmp(shortened->type_name(), descriptor) == 0, "Primitive clone/copyOf descriptor changed");
        require(cloned.get() != root.get() && array_length(cloned.get()) == count, "Primitive clone identity/length changed");
        require(primitive_array<T>(cloned.get())->elements.get() != payload, "Primitive clone aliases source storage");
        for (std::int32_t i = 0; i < count + 3; ++i) {
            const T expected = i < count ? primitive_sample<T>(i) : T{};
            const T actual = array_get<T>(extended.get(), i);
            require(std::memcmp(&actual, &expected, sizeof(T)) == 0, "Primitive copyOf changed bits or zero padding");
            if (i < count) {
                const T copy = array_get<T>(cloned.get(), i);
                require(std::memcmp(&copy, &expected, sizeof(T)) == 0, "Primitive clone changed bits");
            }
            if (i < count / 2) {
                const T copy = array_get<T>(shortened.get(), i);
                require(std::memcmp(&copy, &expected, sizeof(T)) == 0, "Shortened primitive copy changed bits");
            }
        }
        if (count > 1) {
            array_copy(root.get(), 0, root.get(), 1, count - 1);
            for (std::int32_t i = 1; i < count; ++i) {
                const T expected = primitive_sample<T>(i - 1), actual = payload[i].get();
                require(std::memcmp(&actual, &expected, sizeof(T)) == 0, "Primitive backward overlap changed bits");
            }
            array_copy(root.get(), 1, root.get(), 0, count - 1);
            for (std::int32_t i = 0; i < count - 1; ++i) {
                const T expected = primitive_sample<T>(i), actual = payload[i].get();
                require(std::memcmp(&actual, &expected, sizeof(T)) == 0, "Primitive forward overlap changed bits");
            }
        }
        BorrowedHandle handle(root.get());
        NativeArrayStorage<T> native(handle.id());
        Heap::instance().collect();
        require(payload == primitive_array<T>(root.get())->elements.get(), "GC moved primitive storage");
        require(payload == primitive_array<T>(root.get())->data(), "GC changed computed primitive storage");
        T values[4] = {primitive_sample<T>(0), primitive_sample<T>(1), primitive_sample<T>(2), primitive_sample<T>(3)};
        T result[4]{};
        {
            NativeRegion region;
            native.copy_from(count >= 4 ? values : nullptr, count >= 4 ? 0 : count, count >= 4 ? 4 : 0);
            native.copy_to(count >= 4 ? result : nullptr, count >= 4 ? 0 : count, count >= 4 ? 4 : 0);
        }
        require(count < 4 || std::memcmp(values, result, sizeof(values)) == 0, "Native primitive storage changed bits after GC");
    }
}
void contiguous_array_contracts() {
    contiguous_primitive_contracts<std::uint8_t>("[Z");
    contiguous_primitive_contracts<std::int8_t>("[B");
    contiguous_primitive_contracts<std::uint16_t>("[C");
    contiguous_primitive_contracts<std::int16_t>("[S");
    contiguous_primitive_contracts<std::int32_t>("[I");
    contiguous_primitive_contracts<std::int64_t>("[J");
    contiguous_primitive_contracts<float>("[F");
    contiguous_primitive_contracts<double>("[D");
}

template<class T> void raw_primitive_transfer_contracts(const char* descriptor) {
    using namespace jnative;
    for (bool plain : {false, true}) {
        if (plain && sizeof(T) == 1) continue;
        LocalRoot<> source(plain ? new_confined_array<T>(descriptor, 96) : new_array(descriptor, 96));
        PrimitiveArrayView<T, true> view(source.get());
        for (int i = 0; i < 96; ++i) view.set(i, primitive_sample<T>(i));
        Heap::instance().collect();
        for (int count : {0, 1, 3, 4, 5, 15, 16, 17, 31, 32, 33, 65}) {
            for (int alignment : {0, 1, 3, 7}) {
                std::vector<std::uint8_t> output(96 * sizeof(T) + 16, 0xa5);
                view.copy_to_bytes_unchecked(3, count, output.data() + alignment);
                for (int i = 0; i < count; ++i) {
                    const T expected = view.get(3 + i);
                    require(std::memcmp(output.data() + alignment + i * sizeof(T), &expected, sizeof(T)) == 0,
                            "Raw primitive transfer changed element bits");
                }
                for (std::size_t i = 0; i < output.size(); ++i)
                    if (i < static_cast<std::size_t>(alignment) || i >= alignment + count * sizeof(T))
                        require(output[i] == 0xa5, "Raw primitive transfer wrote outside its span");
            }
        }
        if (plain) {
            auto payload = static_cast<ConfinedPrimitiveArray<T>*>(source.get())->elements.get();
            const T first = payload[0];
            view.copy_to_bytes_unchecked(0, 33, payload + 1);
            for (int i = 1; i <= 33; ++i)
                require(std::memcmp(payload + i, &first, sizeof(T)) == 0,
                        "Overlapping raw transfer changed ordered forward semantics");
        }
    }
    PrimitiveArrayView<T>(nullptr).copy_to_bytes_unchecked(-1, 0, nullptr);
}
template<class Operation> void expect_copy_exception(const char* type, Operation operation) {
    bool caught = false;
    try { operation(); }
    catch (const jnative::Thrown& error) { caught = std::strcmp(error.object()->type_name(), type) == 0; }
    require(caught, "Bounded primitive copy exception changed");
}

template<class T> void primitive_descriptor_contracts(const char* descriptor) {
    using namespace jnative;
    char temporary[] = {'[', descriptor[1], 0};
    LocalRoot<> ordinary(new_array(temporary, 1));
    LocalRoot<> confined(new_confined_array<T>(temporary, 1));
    temporary[1] = '?';
    Heap::instance().collect();
    for (Object* array : {ordinary.get(), confined.get()}) {
        require(std::strcmp(array->type_name(), descriptor) == 0 && instance_of(array, descriptor)
            && instance_of(array, "java/lang/Object"), "Primitive descriptor borrowed caller storage");
        require(check_cast(array, descriptor) == array, "Primitive descriptor cast changed");
    }
    require(ordinary->array_kind == PrimitiveArrayKind<T>::value
        && confined->array_kind == ConfinedPrimitiveArray<T>::kind, "Primitive storage tags changed");
}

void array_descriptor_contracts() {
    using namespace jnative;
    primitive_descriptor_contracts<std::uint8_t>("[Z");
    primitive_descriptor_contracts<std::int8_t>("[B");
    primitive_descriptor_contracts<std::uint16_t>("[C");
    primitive_descriptor_contracts<std::int16_t>("[S");
    primitive_descriptor_contracts<std::int32_t>("[I");
    primitive_descriptor_contracts<std::int64_t>("[J");
    primitive_descriptor_contracts<float>("[F");
    primitive_descriptor_contracts<double>("[D");
    LocalRoot<> strings, nested;
    {
        std::string temporary("[Ljava/lang/String;");
        strings.set(new_array(temporary.c_str(), 2));
        temporary.assign("[[Ljava/lang/String;");
        nested.set(new_array(temporary.c_str(), 1));
    }
    const char* string_name = strings->type_name();
    const char* nested_name = nested->type_name();
    LocalRoot<String> text(allocate<String>(u"owned descriptor"));
    reference_set(strings.get(), 0, text.get());
    reference_set(nested.get(), 0, strings.get());
    Heap::instance().collect();
    require(string_name == strings->type_name() && nested_name == nested->type_name()
        && std::strcmp(string_name, "[Ljava/lang/String;") == 0
        && std::strcmp(nested_name, "[[Ljava/lang/String;") == 0, "Reference descriptor lifetime changed");
    require(instance_of(nested.get(), "[[Ljava/lang/Object;")
        && check_cast(strings.get(), "[Ljava/lang/String;") == strings.get(), "Reference descriptor covariance changed");
    LocalRoot<> cloned(array_clone(strings.get())), extended(array_copy_of(strings.get(), 3));
    require(std::strcmp(cloned->type_name(), string_name) == 0
        && std::strcmp(extended->type_name(), string_name) == 0
        && reference_get(cloned.get(), 0) == text.get() && reference_get(extended.get(), 0) == text.get()
        && reference_get(extended.get(), 2) == nullptr, "Reference clone/copyOf descriptor changed");
    LocalRoot<> objects(new_array("[Ljava/lang/Object;", 2));
    array_copy(strings.get(), 0, objects.get(), 0, 2);
    array_copy(objects.get(), 0, strings.get(), 0, 2);
    expect_copy_exception("java/lang/ArrayStoreException", [&] { reference_set(nested.get(), 0, objects.get()); });

    LocalRoot<> bytes(new_array("[B", 1)), booleans(new_array("[Z", 1));
    LocalRoot<> confined(new_confined_array<std::int8_t>("[B", 1));
    LocalRoot<> empty_confined(new_confined_array<std::int8_t>("[B", 0));
    byte_set(bytes.get(), 0, 0xab);
    BorrowedHandle byte_handle(bytes.get()), boolean_handle(booleans.get());
    BorrowedHandle confined_handle(confined.get()), empty_handle(empty_confined.get());
    jn_owned_buffer buffer{};
    require(jn_bytes_copy(byte_handle.id(), &buffer) == JN_OK && buffer.size == 1 && buffer.data[0] == 0xab,
        "Byte handle descriptor changed");
    jn_buffer_free(&buffer);
    require(jn_bytes_copy(boolean_handle.id(), &buffer) == JN_INVALID_ARGUMENT, "Boolean handle accepted as byte[]");
    require(jn_bytes_copy(confined_handle.id(), &buffer) == JN_NATIVE_FAILURE,
        "Confined byte handle failure status changed");
    require(jn_bytes_copy(empty_handle.id(), &buffer) == JN_OK && buffer.size == 0,
        "Empty confined byte handle behavior changed");
    jn_buffer_free(&buffer);
    jn_clear_error();
}
template<class T> T bounded_copy_sample(std::int32_t index) { return primitive_sample<T>(index); }
template<> float bounded_copy_sample<float>(std::int32_t index) {
    const std::uint32_t bits[] = {0, UINT32_C(0x80000000), UINT32_C(0x7fc00007), UINT32_C(0x7f800007),
        UINT32_C(0xffc00009), 1};
    return jnative::bits_float(jnative::signed32(bits[index % 6]));
}
template<> double bounded_copy_sample<double>(std::int32_t index) {
    const std::uint64_t bits[] = {0, UINT64_C(0x8000000000000000), UINT64_C(0x7ff8000000000007),
        UINT64_C(0x7ff0000000000007), UINT64_C(0xfff8000000000009), 1};
    return jnative::bits_double(jnative::signed64(bits[index % 6]));
}
template<class T, class Bits> void confined_floating_reads(const char* descriptor,
        std::initializer_list<Bits> patterns) {
    using namespace jnative;
    static_assert(sizeof(T) == sizeof(Bits), "Floating payload width mismatch");
    const auto length = static_cast<std::int32_t>(patterns.size());
    LocalRoot<> source(new_confined_array<T>(descriptor, length));
    auto elements = static_cast<ConfinedPrimitiveArray<T>*>(source.get())->elements.get();
    std::int32_t index = 0;
    for (Bits bits : patterns) std::memcpy(elements + index++, &bits, sizeof(T));
    ConfinedArrayView<T> values(source.get());
    Heap::instance().collect();
    index = 0;
    for (Bits expected : patterns) {
        T checked = values.get(index);
        T unchecked = values.get_unchecked(index);
        Bits checked_bits, unchecked_bits;
        std::memcpy(&checked_bits, &checked, sizeof(T));
        std::memcpy(&unchecked_bits, &unchecked, sizeof(T));
        require(checked_bits == expected && unchecked_bits == expected,
                "Confined read changed floating payload bits after collection");
        ++index;
    }
    expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] { values.get(-1); });
    expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] { values.get(length); });
    expect_copy_exception("java/lang/NullPointerException", [&] { ConfinedArrayView<T>(nullptr).get(0); });
}

void confined_floating_read_contracts() {
    confined_floating_reads<float, std::uint32_t>("[F", {0, UINT32_C(0x80000000),
            UINT32_C(0x7fc00007), UINT32_C(0x7f800007), UINT32_C(0xffc00009), 1,
            UINT32_C(0x7f800000), UINT32_C(0xff800000), UINT32_C(0x3f800000)});
    confined_floating_reads<double, std::uint64_t>("[D", {0, UINT64_C(0x8000000000000000),
            UINT64_C(0x7ff8000000000007), UINT64_C(0x7ff0000000000007), UINT64_C(0xfff8000000000009), 1,
            UINT64_C(0x7ff0000000000000), UINT64_C(0xfff0000000000000), UINT64_C(0x3ff0000000000000)});
}

template<class T> void mixed_bounded_copy_contracts(const char* descriptor) {
    using namespace jnative;
    const std::int32_t length = 80;
    for (bool plain_source : {false, true}) {
        for (bool plain_target : {false, true}) {
            LocalRoot<> source(plain_source ? new_confined_array<T>(descriptor, length) : new_array(descriptor, length));
            LocalRoot<> target(plain_target ? new_confined_array<T>(descriptor, length) : new_array(descriptor, length));
            for (std::int32_t count : {0, 1, 20, 32, 64}) {
                for (std::int32_t i = 0; i < length; ++i) {
                    array_set<T>(source.get(), i, bounded_copy_sample<T>(i));
                    array_set<T>(target.get(), i, bounded_copy_sample<T>(i + 1));
                }
                if (count == 20) bounded_primitive_array_copy<T, 20, 3>(source.get(), 3, target.get(), 5);
                else if (count == 32) bounded_primitive_array_copy_inline<T, 32>(source.get(), 3, target.get(), 5);
                else bounded_primitive_array_copy<T>(source.get(), 3, target.get(), 5, count);
                for (std::int32_t i = 0; i < length; ++i) {
                    T expected = bounded_copy_sample<T>(i >= 5 && i < 5 + count ? i - 2 : i + 1);
                    T actual = array_get<T>(target.get(), i);
                    require(std::memcmp(&actual, &expected, sizeof(T)) == 0,
                            "Mixed bounded copy changed bits or destination range");
                }
            }
            expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] {
                bounded_primitive_array_copy<T>(source.get(), -1, target.get(), 0, 0);
            });
            expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] {
                bounded_primitive_array_copy<T, 20>(source.get(), 0, target.get(), length - 19);
            });
            // A wrong template must still use arraycopy's actual Java kind.
            bounded_primitive_array_copy<std::uint8_t>(source.get(), 0, target.get(), 0, 20);
            for (std::int32_t i = 0; i < 20; ++i) {
                T actual = array_get<T>(target.get(), i), expected = bounded_copy_sample<T>(i);
                require(std::memcmp(&actual, &expected, sizeof(T)) == 0,
                        "Mixed bounded copy fallback changed payload bits");
            }
            for (std::int32_t to : {0, 3, 5, 23, 60}) {
                for (std::int32_t i = 0; i < length; ++i) array_set<T>(source.get(), i, bounded_copy_sample<T>(i));
                bounded_primitive_array_copy<T, 20, 3>(source.get(), 3, source.get(), to);
                for (std::int32_t i = 0; i < length; ++i) {
                    T expected = bounded_copy_sample<T>(i >= to && i < to + 20 ? i - to + 3 : i);
                    T actual = array_get<T>(source.get(), i);
                    require(std::memcmp(&actual, &expected, sizeof(T)) == 0,
                            "Fixed source range changed a same-array copy");
                }
            }
        }
    }
}

template<class T, std::int32_t Count> void constant_primitive_copy_contracts(const char* descriptor) {
    using namespace jnative;
    const std::int32_t length = 40;
    LocalRoot<> source(new_array(descriptor, length)), target(new_array(descriptor, length));
    LocalRoot<> expected_source(new_array(descriptor, length)), expected_target(new_array(descriptor, length));
    auto reset = [&] {
        for (std::int32_t i = 0; i < length; ++i) {
            array_set<T>(source.get(), i, bounded_copy_sample<T>(i));
            array_set<T>(expected_source.get(), i, bounded_copy_sample<T>(i));
            array_set<T>(target.get(), i, bounded_copy_sample<T>(i + 1));
            array_set<T>(expected_target.get(), i, bounded_copy_sample<T>(i + 1));
        }
    };
    auto equal = [&](Object* actual_array, Object* expected_array) {
        for (std::int32_t i = 0; i < length; ++i) {
            const T actual = array_get<T>(actual_array, i), expected = array_get<T>(expected_array, i);
            require(std::memcmp(&actual, &expected, sizeof(T)) == 0, "Constant primitive copy changed bits or range");
        }
    };
    reset();
    bounded_primitive_array_copy<T, Count>(source.get(), 3, target.get(), 5);
    array_copy(expected_source.get(), 3, expected_target.get(), 5, Count);
    equal(source.get(), expected_source.get());
    equal(target.get(), expected_target.get());
    for (const auto& offsets : {std::pair<std::int32_t, std::int32_t>(3, 5), {5, 3}, {5, 5},
            {length - Count, length - Count}}) {
        reset();
        bounded_primitive_array_copy<T, Count>(source.get(), offsets.first, source.get(), offsets.second);
        array_copy(expected_source.get(), offsets.first, expected_source.get(), offsets.second, Count);
        equal(source.get(), expected_source.get());
    }
    reset();
    expect_copy_exception("java/lang/NullPointerException", [&] {
        bounded_primitive_array_copy<T, Count>(nullptr, 0, target.get(), 0);
    });
    expect_copy_exception("java/lang/NullPointerException", [&] {
        bounded_primitive_array_copy<T, Count>(source.get(), 0, nullptr, 0);
    });
    for (std::int32_t invalid : {-1, length - Count + 1, INT32_MAX}) {
        expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] {
            bounded_primitive_array_copy<T, Count>(source.get(), invalid, target.get(), 0);
        });
        expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] {
            bounded_primitive_array_copy<T, Count>(source.get(), 0, target.get(), invalid);
        });
    }
    LocalRoot<> wrong_kind(new_array(descriptor[1] == 'I' ? "[J" : "[I", length));
    expect_copy_exception("java/lang/ArrayStoreException", [&] {
        bounded_primitive_array_copy<T, Count>(wrong_kind.get(), 0, target.get(), 0);
    });
    expect_copy_exception("java/lang/ArrayStoreException", [&] {
        bounded_primitive_array_copy<T, Count>(source.get(), 0, wrong_kind.get(), 0);
    });
    expect_copy_exception("java/lang/NullPointerException", [&] {
        bounded_primitive_array_copy<T, Count>(wrong_kind.get(), -1, nullptr, 0);
    });
    equal(target.get(), expected_target.get());
}
template<class T> void bounded_primitive_copy_contracts(const char* descriptor) {
    constant_primitive_copy_contracts<T, 0>(descriptor);
    constant_primitive_copy_contracts<T, 1>(descriptor);
    constant_primitive_copy_contracts<T, 20>(descriptor);
    constant_primitive_copy_contracts<T, 32>(descriptor);
}
void bounded_array_copy_contracts() {
    using namespace jnative;
    bounded_primitive_copy_contracts<std::uint8_t>("[Z");
    bounded_primitive_copy_contracts<std::int8_t>("[B");
    bounded_primitive_copy_contracts<std::uint16_t>("[C");
    bounded_primitive_copy_contracts<std::int16_t>("[S");
    bounded_primitive_copy_contracts<std::int32_t>("[I");
    bounded_primitive_copy_contracts<std::int64_t>("[J");
    bounded_primitive_copy_contracts<float>("[F");
    bounded_primitive_copy_contracts<double>("[D");
    // A mismatched template kind must still dispatch to the general copy.
    LocalRoot<> longs(new_array("[J", 40)), other_longs(new_array("[J", 40));
    for (std::int32_t i = 0; i < 40; ++i) array_set<std::int64_t>(longs.get(), i, i + 1);
    bounded_primitive_array_copy<std::int32_t, 20>(longs.get(), 3, other_longs.get(), 5);
    for (std::int32_t i = 0; i < 40; ++i)
        require(array_get<std::int64_t>(other_longs.get(), i) == (i >= 5 && i < 25 ? i - 1 : 0),
            "Constant primitive fallback changed range");
    LocalRoot<> references(new_array("[Ljava/lang/Object;", 2)), strings(new_array("[Ljava/lang/String;", 2));
    LocalRoot<String> text(allocate<String>(u"copy"));
    reference_set(references.get(), 0, text.get());
    reference_set(references.get(), 1, longs.get());
    expect_copy_exception("java/lang/ArrayStoreException", [&] {
        bounded_primitive_array_copy<std::int32_t, 2>(references.get(), 0, strings.get(), 0);
    });
    require(reference_get(strings.get(), 0) == text.get() && reference_get(strings.get(), 1) == nullptr,
        "Constant primitive fallback changed partial reference copy");
    expect_copy_exception("java/lang/ArrayStoreException", [&] {
        bounded_primitive_array_copy<std::int32_t, 0>(text.get(), 0, text.get(), 0);
    });
    LocalRoot<> empty(new_array("[I", 0));
    bounded_primitive_array_copy<std::int32_t, 0>(empty.get(), 0, empty.get(), 0);
    LocalRoot<> integers(new_array("[I", 65));
    for (std::int32_t i = 0; i < 65; ++i) array_set<std::int32_t>(integers.get(), i, i);
    bounded_primitive_array_copy<std::int32_t>(integers.get(), 0, integers.get(), 1, 64);
    for (std::int32_t i = 1; i < 65; ++i)
        require(array_get<std::int32_t>(integers.get(), i) == i - 1, "Runtime-count backward copy changed");
    bounded_primitive_array_copy<std::int32_t>(integers.get(), 1, integers.get(), 0, 64);
    for (std::int32_t i = 0; i < 64; ++i)
        require(array_get<std::int32_t>(integers.get(), i) == i, "Runtime-count forward copy changed");
    expect_copy_exception("java/lang/ArrayIndexOutOfBoundsException", [&] {
        bounded_primitive_array_copy<std::int32_t>(integers.get(), 0, integers.get(), 0, -1);
    });
}
void array_kernel_contracts() {
    using namespace jnative;
    auto expect_java = [](const char* type, auto operation) {
        bool caught = false;
        try { operation(); }
        catch (const Thrown& error) { caught = std::strcmp(error.object()->type_name(), type) == 0; }
        require(caught, "Array kernel exception type changed");
    };
    LocalRoot<> integers(new_array("[I", 4096));
    for (std::int32_t i = 0; i < 4096; ++i) array_set<std::int32_t>(integers.get(), i, i);
    array_copy_cooperative(integers.get(), 0, integers.get(), 511, 3072);
    for (std::int32_t i = 0; i < 3072; ++i)
        require(array_get<std::int32_t>(integers.get(), 511 + i) == i, "Backward chunked copy corrupted overlap");
    array_copy_cooperative(integers.get(), 511, integers.get(), 0, 3072);
    for (std::int32_t i = 0; i < 3072; ++i)
        require(array_get<std::int32_t>(integers.get(), i) == i, "Forward chunked copy corrupted overlap");
    expect_java("java/lang/ArrayIndexOutOfBoundsException", [&] {
        array_copy_cooperative(integers.get(), 0, integers.get(), 1025, 3072);
    });
    require(array_get<std::int32_t>(integers.get(), 1025) == 1025, "Invalid full copy wrote an early chunk");
    arrays_fill_i(integers.get(), 0, 4096, -77);
    expect_java("java/lang/ArrayIndexOutOfBoundsException", [&] { arrays_fill_i(integers.get(), 0, 4097, 8); });
    require(array_get<std::int32_t>(integers.get(), 0) == -77, "Invalid fill wrote an early chunk");
    expect_java("java/lang/IllegalArgumentException", [&] { arrays_fill_i(integers.get(), 2, 1, 8); });
    expect_java("java/lang/NullPointerException", [&] { arrays_fill_i(nullptr, 2, 1, 8); });
    arrays_fill_i(integers.get(), 4096, 4096, 8);
    LocalRoot<> duplicate(new_array("[I", 4096));
    arrays_fill_i(duplicate.get(), 0, 4096, -77);
    require(arrays_equals(integers.get(), duplicate.get(), 'I'), "Chunked primitive equality failed");
    std::uint32_t expected_hash = 1;
    for (int i = 0; i < 4096; ++i) expected_hash = 31u * expected_hash + std::uint32_t(-77);
    require(arrays_hash(integers.get(), 'I') == signed32(expected_hash), "Array hash overflow changed");
    array_set<std::int32_t>(duplicate.get(), 4095, 8);
    require(!arrays_equals(integers.get(), duplicate.get(), 'I'), "Equality skipped its final chunk");
    require(arrays_equals(nullptr, nullptr, 'I') && !arrays_equals(integers.get(), nullptr, 'I')
            && arrays_hash(nullptr, 'I') == 0, "Null array equality/hash changed");
    LocalRoot<> empty(new_array("[I", 0));
    require(arrays_hash(empty.get(), 'I') == 1, "Empty array hash changed");
    LocalRoot<> confined(new_confined_array<std::int32_t>("[I", 4096));
    try { arrays_fill_i(confined.get(), 0, 1, 3); require(false, "Fill accepted confined storage"); }
    catch (const std::logic_error&) {}
    try { arrays_equals(confined.get(), confined.get(), 'I'); require(false, "Equality accepted confined storage"); }
    catch (const std::logic_error&) {}
    try { arrays_hash(confined.get(), 'I'); require(false, "Hash accepted confined storage"); }
    catch (const std::logic_error&) {}

    LocalRoot<> references(new_array("[Ljava/lang/Object;", 2050));
    LocalRoot<> strings(new_array("[Ljava/lang/String;", 2050));
    LocalRoot<String> text(allocate<String>(u"array"));
    LocalRoot<> wrong(allocate<Object>());
    arrays_fill_reference(references.get(), 0, 2050, text.get());
    reference_set(references.get(), 1100, wrong.get());
    expect_java("java/lang/ArrayStoreException", [&] {
        array_copy_cooperative(references.get(), 0, strings.get(), 0, 2050);
    });
    for (int i = 0; i < 2050; ++i)
        require(reference_get(strings.get(), i) == (i < 1100 ? text.get() : nullptr), "Covariant copy partial writes changed");
    arrays_fill_reference(strings.get(), 0, 0, wrong.get());
    expect_java("java/lang/ArrayStoreException", [&] { arrays_fill_reference(strings.get(), 0, 2050, wrong.get()); });
    require(reference_get(strings.get(), 0) == text.get(), "Incompatible reference fill changed an entry");
    arrays_fill_reference(strings.get(), 0, 2050, nullptr);
    require(reference_get(strings.get(), 0) == nullptr && reference_get(strings.get(), 2049) == nullptr,
            "Reference fill missed a chunk");

    std::atomic<bool> released{false};
    {
        LocalRoot<InitializationProbe> value(allocate<InitializationProbe>(released));
        arrays_fill_reference(references.get(), 0, 2050, value.get());
    }
    Heap::instance().collect();
    require(!released.load(), "Native reference fill failed to retain its values");
    arrays_fill_reference(references.get(), 0, 2050, nullptr);
    Heap::instance().collect();
    require(released.load(), "Native reference clear retained removed values");

    LocalRoot<> booleans(new_array("[Z", 2));
    arrays_fill_z(booleans.get(), 0, 1, 1);
    require(arrays_hash(booleans.get(), 'Z') == 40359, "Boolean array hash constants changed");
    LocalRoot<> bytes(new_array("[B", 1));
    arrays_fill_b(bytes.get(), 0, 1, -1);
    require(arrays_hash(bytes.get(), 'B') == 30, "Byte array hash lost sign extension");
    LocalRoot<> characters(new_array("[C", 1));
    arrays_fill_c(characters.get(), 0, 1, 65535);
    require(arrays_hash(characters.get(), 'C') == 65566, "Char array hash lost unsigned value");
    LocalRoot<> shorts(new_array("[S", 1));
    arrays_fill_s(shorts.get(), 0, 1, -32768);
    require(arrays_hash(shorts.get(), 'S') == -32737, "Short array hash lost sign extension");
    LocalRoot<> longs(new_array("[J", 1));
    arrays_fill_j(longs.get(), 0, 1, INT64_C(0x1234567887654321));
    require(arrays_hash(longs.get(), 'J') == signed32(31u + UINT32_C(0x95511559)), "Long array hash changed");
    LocalRoot<> floats(new_array("[F", 1));
    LocalRoot<> other_floats(new_array("[F", 1));
    arrays_fill_f(floats.get(), 0, 1, bits_float(signed32(UINT32_C(0x7fc00001))));
    arrays_fill_f(other_floats.get(), 0, 1, bits_float(signed32(UINT32_C(0xffa00002))));
    require(arrays_equals(floats.get(), other_floats.get(), 'F')
            && arrays_hash(floats.get(), 'F') == signed32(31u + UINT32_C(0x7fc00000)), "Float NaN canonicalization changed");
    arrays_fill_f(floats.get(), 0, 1, -0.0f);
    arrays_fill_f(other_floats.get(), 0, 1, 0.0f);
    require(!arrays_equals(floats.get(), other_floats.get(), 'F')
            && arrays_hash(floats.get(), 'F') != arrays_hash(other_floats.get(), 'F'), "Float signed zeros collapsed");
    LocalRoot<> doubles(new_array("[D", 1));
    LocalRoot<> other_doubles(new_array("[D", 1));
    arrays_fill_d(doubles.get(), 0, 1, bits_double(INT64_C(0x7ff8000000000001)));
    arrays_fill_d(other_doubles.get(), 0, 1, bits_double(signed64(UINT64_C(0xfff0000000000002))));
    require(arrays_equals(doubles.get(), other_doubles.get(), 'D')
            && arrays_hash(doubles.get(), 'D') == signed32(31u + UINT32_C(0x7ff80000)), "Double NaN canonicalization changed");
    arrays_fill_d(doubles.get(), 0, 1, -0.0);
    arrays_fill_d(other_doubles.get(), 0, 1, 0.0);
    require(!arrays_equals(doubles.get(), other_doubles.get(), 'D')
            && arrays_hash(doubles.get(), 'D') != arrays_hash(other_doubles.get(), 'D'), "Double signed zeros collapsed");
}
void text_codec_kernel_contracts() {
    using namespace jnative;
    LocalRoot<> bytes(new_array("[B", 9));
    for (int i = 0; i < 9; ++i) array_set<std::int8_t>(bytes.get(), i, static_cast<std::int8_t>('1' + i));
    auto checksum = crc32_update_bytes(-1, bytes.get(), 0, 9);
    require(~static_cast<std::uint32_t>(checksum) == UINT32_C(0xcbf43926), "CRC32 known vector changed");
    require(crc32_update(-1, -1) == crc32_update(-1, 255), "CRC32 scalar input was not masked");
    LocalRoot<> encoded(base64_encode(bytes.get()));
    LocalRoot<> encoded_text(base64_encode_string(bytes.get()));
    require(as_string(encoded_text.get())->value == u"MTIzNDU2Nzg5", "Base64 known vector changed");
    LocalRoot<> decoded(base64_decode(encoded.get()));
    LocalRoot<> decoded_text(base64_decode_string(encoded_text.get()));
    require(arrays_equals(bytes.get(), decoded.get(), 'B') && arrays_equals(bytes.get(), decoded_text.get(), 'B'),
            "Base64 byte/text entry points differ");
    LocalRoot<> confined(new_confined_array<std::int8_t>("[B", 3));
    try { base64_encode(confined.get()); require(false, "Base64 accepted confined storage"); }
    catch (const std::logic_error&) { }
    try { crc32_update_bytes(-1, confined.get(), 0, 3); require(false, "CRC32 accepted confined storage"); }
    catch (const std::logic_error&) { }
    LocalRoot<String> text(allocate<String>(u"a\U0001f642b"));
    LocalRoot<> characters(string_to_char_array(text.get()));
    require(array_length(characters.get()) == 4 && array_get<std::uint16_t>(characters.get(), 1) == 0xd83d,
            "String copy changed UTF-16 units");
    require(string_index_of_code_point(text.get(), 0x1f642, 0) == 1
            && string_last_index_of_code_point(text.get(), 0x1f642, INT32_MAX) == 1
            && string_code_point_count(text.get(), 0, 4) == 3
            && string_offset_by_code_points(text.get(), 4, -2) == 1, "Supplementary string traversal changed");
    arrays_fill_c(characters.get(), 0, 4, 7);
    bool caught = false;
    try { string_get_chars(text.get(), 0, 4, characters.get(), 1); }
    catch (const Thrown& error) { caught = std::strcmp(error.object()->type_name(), "java/lang/StringIndexOutOfBoundsException") == 0; }
    require(caught && array_get<std::uint16_t>(characters.get(), 1) == 7, "Invalid String copy modified destination");
}
std::int32_t reference_string_hash(const std::u16string& text) {
    std::uint32_t result = 0;
    for (char16_t value : text) result = result * UINT32_C(31) + static_cast<std::uint32_t>(value);
    std::int32_t signed_result;
    std::memcpy(&signed_result, &result, sizeof(result));
    return signed_result;
}
void array_view_lengths() {
    using namespace jnative;
    for (int size : {0, 3}) {
        LocalRoot<> references(new_array("[Ljava/lang/Object;", size));
        LocalRoot<> primitives(new_array("[I", size));
        LocalRoot<> confined(new_confined_array<std::int32_t>("[I", size));
        require(ReferenceArrayView(references.get()).length() == size, "Reference view length changed");
        require(ConfinedArrayView<std::int32_t>(confined.get()).length() == size, "Confined view length changed");
        // ARRAYLENGTH accepts any array, independently of an element view's kind.
        require(PrimitiveArrayView<float>(primitives.get()).length() == size, "Mismatched view changed arraylength");
    }
    ReferenceArrayView references(nullptr);
    PrimitiveArrayView<std::int32_t> primitives(nullptr);
    ConfinedArrayView<std::int32_t> confined(nullptr);
    for (int kind = 0; kind < 3; ++kind) {
        bool failed = false;
        try { (void)(kind == 0 ? references.length() : kind == 1 ? primitives.length() : confined.length()); }
        catch (const Thrown& error) { failed = std::strcmp(error.object()->type_name(), "java/lang/NullPointerException") == 0; }
        require(failed, "Null view length did not fail at access");
    }
}
void float_narrowing() {
    using jnative::float_to_integer;
    using Limits = std::numeric_limits<float>;
    require(float_to_integer<std::int32_t>(Limits::quiet_NaN()) == 0
            && float_to_integer<std::int32_t>(-0.0f) == 0
            && float_to_integer<std::int32_t>(1.99f) == 1
            && float_to_integer<std::int32_t>(-1.99f) == -1,
            "Java float narrowing changed truncation or NaN handling");
    require(float_to_integer<std::int32_t>(Limits::infinity()) == INT32_MAX
            && float_to_integer<std::int32_t>(-Limits::infinity()) == INT32_MIN
            && float_to_integer<std::int32_t>(2147483648.0f) == INT32_MAX
            && float_to_integer<std::int32_t>(2147483520.0f) == 2147483520
            && float_to_integer<std::int32_t>(-2147483648.0f) == INT32_MIN
            && float_to_integer<std::int32_t>(-2147483904.0f) == INT32_MIN,
            "Java float narrowing failed to saturate");
}
void bounded_hash_attempts() {
    using namespace jnative;
    LocalRoot<> object(allocate<Object>());
    LocalRoot<String> text(allocate<String>(u"cached hash"));
    LocalRoot<String> zero(allocate<String>(std::u16string(2049, u'\0')));
    LocalRoot<String> empty(allocate<String>(u""));
    std::int32_t result = 123;
    require(!try_object_hash(&result, nullptr) && result == 123, "Null hash attempt changed state");
    require(!try_object_hash(&result, text.get()) && result == 123 && text->cached_hash.get() == 0,
            "Uncached hash attempt performed work");
    require(try_object_hash(&result, object.get()) && result == identity_hash(object.get()), "Identity hash attempt differed");
    require(identity_hash(nullptr) == 0, "Null identity hash differed");
    Heap::instance().collect();
    require(identity_hash(object.get()) == result, "Identity hash changed after collection");
    // A pointer cast by itself would put all these aligned objects into
    // very few buckets. Check distribution without pinning a hash value.
    std::unique_ptr<Object[]> neighbors(new Object[256 * 32]);
    for (unsigned stride : {1u, 2u, 3u, 4u, 5u, 8u, 13u, 16u, 24u, 32u}) {
        bool used[256]{}, spread[256]{};
        unsigned distinct = 0, distinct_spread = 0;
        for (unsigned i = 0; i < 256; ++i) {
            const auto hash = static_cast<std::uint32_t>(identity_hash(&neighbors[i * stride]));
            auto slot = hash & 255u;
            auto mixed = (hash ^ (hash >> 16)) & 255u;
            if (!used[slot]) ++distinct;
            if (!spread[mixed]) ++distinct_spread;
            used[slot] = spread[mixed] = true;
        }
        require(distinct > 64 && distinct_spread > 64, "Identity hash clustered regular object strides");
    }
    const auto expected = string_hash(text.get());
    require(try_object_hash(&result, text.get()) && result == expected, "Cached hash attempt differed");
    require(!try_object_hash(&result, zero.get()) && result == expected, "Zero hash attempt scanned uncached input");
    require(try_object_hash(&result, empty.get()) && result == 0, "Empty hash attempt differed");
    const auto saved = runtime_substitutions();
    auto patched = saved;
    patched.string_hash = +[](Object*) -> std::int32_t { throw std::runtime_error("Attempt called Java substitution"); };
    configure_runtime_substitutions(patched);
    result = 123;
    const bool declined = !try_object_hash(&result, text.get()) && result == 123;
    configure_runtime_substitutions(saved);
    require(declined, "Cached hash bypassed runtime substitution");
}
void long_string_contracts() {
    using namespace jnative;
    const std::size_t sizes[] = {1023, 1024, 1025, 2047, 2048, 2049, 4097};
    LocalRoot<> not_string(allocate<Object>());
    for (auto size : sizes) {
        std::u16string units(size, u'\uffff');
        for (std::size_t i = 0; i < size; i += 17) units[i] = static_cast<char16_t>(i * 97);
        units[size - 2] = 0xd800;
        units[size - 1] = 0xdc00;
        LocalRoot<String> first(allocate<String>(units)), equal(allocate<String>(units));
        const auto expected = reference_string_hash(units);
        require(string_hash(first.get()) == expected, "String hash changed UTF-16 overflow arithmetic");
        require(first->cached_hash.get() == expected && string_hash(first.get()) == expected,
                "Repeated String hash changed its cached value");
        require(string_equals(first.get(), equal.get()) && string_equals(first.get(), first.get()),
                "String equality skipped a boundary or identity match");
        require(!string_equals(first.get(), nullptr) && !string_equals(first.get(), not_string.get()),
                "String equality accepted null or a non-String");
        auto mismatch = units;
        mismatch.back() ^= 1;
        LocalRoot<String> late(allocate<String>(std::move(mismatch)));
        require(!string_equals(first.get(), late.get()), "String equality skipped a late mismatch");
        LocalRoot<String> shorter(allocate<String>(units.substr(0, size - 1)));
        require(!string_equals(first.get(), shorter.get()), "String equality ignored its UTF-16 length");
        if (size > 1024) {
            mismatch = units;
            mismatch[1024] ^= 1;
            LocalRoot<String> boundary(allocate<String>(std::move(mismatch)));
            require(!string_equals(first.get(), boundary.get()), "String equality skipped its second chunk");
        }
    }
    LocalRoot<String> zero(allocate<String>(std::u16string(4097, u'\0')));
    require(string_hash(zero.get()) == 0 && zero->cached_hash.get() == 0 && string_hash(zero.get()) == 0,
            "Long zero-hash String changed during recomputation");
    LocalRoot<String> empty(allocate<String>(u""));
    require(string_hash(empty.get()) == 0 && !string_equals(zero.get(), empty.get()),
            "Embedded zero units were treated as an empty String");
}
template<class T> void primitive_sort_contracts(const char* descriptor) {
    using namespace jnative;
    std::uint32_t state = 0x12345678;
    for (std::int32_t size : {0, 1, 2, 3, 31, 32, 33, 255, 256, 257, 4097}) {
        for (int shape = 0; shape < 5; ++shape) {
            LocalRoot<> input(new_array(descriptor, size + 2));
            std::vector<T> expected(static_cast<std::size_t>(size) + 2);
            expected.front() = std::numeric_limits<T>::min();
            expected.back() = std::numeric_limits<T>::max();
            for (std::int32_t i = 1; i <= size; ++i) {
                state = state * UINT32_C(1664525) + UINT32_C(1013904223);
                expected[i] = shape == 0 ? static_cast<T>(i) : shape == 1 ? static_cast<T>(size - i)
                    : shape == 2 ? static_cast<T>(state % 7) : shape == 3 ? static_cast<T>(signed32(state))
                    : i % 2 ? std::numeric_limits<T>::min() : std::numeric_limits<T>::max();
            }
            for (std::int32_t i = 0; i < size + 2; ++i) array_set<T>(input.get(), i, expected[i]);
            std::sort(expected.begin() + 1, expected.end() - 1);
            array_sort_primitive<T>(input.get(), 1, size + 1);
            for (std::int32_t i = 0; i < size + 2; ++i)
                require(array_get<T>(input.get(), i) == expected[i], "Primitive sort lost values or modified its range boundaries");
        }
    }
}
void string_search_contracts() {
    using namespace jnative;
    const std::u16string patterns[] = {u"", u"a", u"b", u"aaaaab", u"ababababac", std::u16string{char16_t(0xd800), char16_t(0xdfff)}, std::u16string(513, u'a') + u'b'};
    const std::u16string texts[] = {u"", u"a", u"aaaaabaaaaab", u"ababababababac", std::u16string(8193, u'a') + u'b',
        std::u16string(2049, u'a') + u'b' + std::u16string(8193, u'a') + u'b'};
    for (const auto& units : texts) {
        LocalRoot<String> text(allocate<String>(units));
        for (const auto& pattern : patterns) {
            LocalRoot<String> needle(allocate<String>(pattern));
            for (std::int32_t start : {INT32_MIN, -1, 0, 1, 4, 511, 1024, 2048, 8192, INT32_MAX}) {
                const auto position = units.find(pattern, static_cast<std::size_t>(std::max(0, start)));
                const auto expected = pattern.empty() ? std::min(std::max(0, start), static_cast<std::int32_t>(units.size()))
                    : position == std::u16string::npos ? -1 : static_cast<std::int32_t>(position);
                require(string_index_of_text(text.get(), needle.get(), start) == expected,
                    "Adaptive String search skipped the earliest UTF-16 match");
            }
        }
    }
    // Candidate filtering must retain the earliest match in every vector lane,
    // including embedded NUL/surrogates, a matching final lane and scalar tails.
    for (std::int32_t padding : {33, 63, 511, 512, 513, 1023, 1024}) {
        for (std::int32_t lane = 0; lane < 8; ++lane) {
            const std::u16string pattern{char16_t(0xdfff), char16_t(0), char16_t(0xd800)};
            const std::u16string false_match{char16_t(0xdfff), u'x', char16_t(0xd800)};
            const auto units = std::u16string(padding + lane, u'x') + false_match + pattern;
            LocalRoot<String> text(allocate<String>(units)), needle(allocate<String>(pattern));
            for (std::int32_t start = 0; start <= padding + lane + 4; ++start) {
                const auto expected = start <= padding + lane + 3 ? padding + lane + 3 : -1;
                require(string_index_of_text(text.get(), needle.get(), start) == expected,
                    "String candidate filter skipped a lane or read beyond the last candidate");
            }
        }
    }
    // Exercise every hash tail, arbitrary UTF-16 units and overflow, not just ASCII.
    std::uint32_t state = 0x12345678;
    for (std::size_t size = 0; size < 1050; ++size) {
        std::u16string units(size, 0);
        for (auto& unit : units) {
            state = state * UINT32_C(1664525) + UINT32_C(1013904223);
            unit = static_cast<char16_t>(state >> 16);
        }
        LocalRoot<String> text(allocate<String>(units));
        require(string_hash(text.get()) == reference_string_hash(units), "Blocked String hash changed a tail or overflow");
    }
}
void long_string_collection(bool hashing, bool searching = false) {
    using namespace jnative;
    auto& heap = Heap::instance();
    // All-zero text deliberately hashes to zero, so every hash call scans and
    // cannot satisfy the progress assertion through the cached fast path.
    const std::u16string units = searching ? std::u16string(262144, u'a') + u'b' : std::u16string(262145, u'\0');
    const auto second_units = searching ? std::u16string(8192, u'a') + u'b' : units;
    LocalRoot<String> first(allocate<String>(units)), second;
    if (!hashing) second.set(allocate<String>(second_units));
    auto* first_pointer = first.get();
    auto* second_pointer = second.get();
    auto* roots_before = current_thread()->roots;
    std::atomic<bool> done{false};
    std::atomic<int> collections{0};
    std::thread collector([&] {
        ThreadAttachment attached;
        for (int i = 0; i < 32; ++i) {
            heap.collect();
            collections.fetch_add(1, std::memory_order_relaxed);
        }
        done.store(true, std::memory_order_release);
    });
    // There are no caller roots for these arguments during the scan. Collection
    // cannot begin before the helper's first poll, when its own roots must exist.
    first.set(nullptr);
    second.set(nullptr);
    bool correct = true;
    std::size_t calls = 0;
    const auto deadline = platform::monotonic_nanos() + 30000000000LL;
    while (!done.load(std::memory_order_acquire) && platform::monotonic_nanos() < deadline) {
        const bool value = hashing ? string_hash(first_pointer) == 0
                : searching ? string_index_of_text(first_pointer, second_pointer, 0) == 253952
                : string_equals(first_pointer, second_pointer);
        correct = correct && value && current_thread()->roots == roots_before;
        ++calls;
    }
    const bool progressed = done.load(std::memory_order_acquire) && collections.load() == 32;
    first.set(first_pointer);
    second.set(second_pointer);
    // Release a starved collector before reporting the failure, as in the
    // existing monitor progress test; joining a running managed thread can block GC.
    { NativeRegion waiting; collector.join(); }
    require(progressed && calls > 0, "Long String hash, equality or search prevented collection");
    require(correct && first->value == units && (!second.get() || second->value == second_units),
            "Long String scan lost its own argument roots or leaked root slots");
}
int main() {
    try {
        // The first entry also exercises lazy default-state initialization.
        floating_environments();
        {
        jnative::ThreadAttachment thread;
        require(jn_try_shutdown() == JN_BUSY, "Attached threads must block embedded shutdown");
        platform_contracts();
        managed_storage_access();
        native_storage();
        native_import_errors();
        generated_import_environments();
        recursive_initialization();
        roots_and_cycles();
        root_addresses();
        contiguous_array_contracts();
        raw_primitive_transfer_contracts<std::uint8_t>("[Z");
        raw_primitive_transfer_contracts<std::int8_t>("[B");
        raw_primitive_transfer_contracts<std::uint16_t>("[C");
        raw_primitive_transfer_contracts<std::int16_t>("[S");
        raw_primitive_transfer_contracts<std::int32_t>("[I");
        raw_primitive_transfer_contracts<std::int64_t>("[J");
        raw_primitive_transfer_contracts<float>("[F");
        raw_primitive_transfer_contracts<double>("[D");
        array_descriptor_contracts();
        bounded_array_copy_contracts();
        confined_floating_read_contracts();
        mixed_bounded_copy_contracts<std::uint16_t>("[C");
        mixed_bounded_copy_contracts<std::int16_t>("[S");
        mixed_bounded_copy_contracts<std::int32_t>("[I");
        mixed_bounded_copy_contracts<std::int64_t>("[J");
        mixed_bounded_copy_contracts<float>("[F");
        mixed_bounded_copy_contracts<double>("[D");
        array_kernel_contracts();
        text_codec_kernel_contracts();
        long_string_contracts();
        float_narrowing();
        bounded_hash_attempts();
        array_view_lengths();
        primitive_sort_contracts<std::int32_t>("[I");
        primitive_sort_contracts<std::int64_t>("[J");
        string_search_contracts();
        long_string_collection(false);
        long_string_collection(true);
        long_string_collection(false, true);
        multiple_mutators();
        allocation_queues();
        collection_failure_recovery();
        monitor_publication();
        exception_roots();
        borrowed_handles();
        borrowed_reuse_race();
        monitor_contention();
        monitor_fast_path();
        bounded_native_errors();
        require(jnative::add(INT32_MAX, std::int32_t(1)) == INT32_MIN, "int overflow");
        require(jnative::mul(INT64_MAX, std::int64_t(2)) == -2, "long overflow");
        std::cout << "runtime contracts passed; collections=" << jnative::Heap::instance().statistics().second << '\n';
        }
        jn_handle value = 0;
        const uint8_t text[] = {'o', 'w', 'n', 'e', 'd'};
        require(jn_string_from_utf8(text, sizeof(text), &value) == JN_OK, "Native handle creation failed");
        require(jn_try_shutdown() == JN_BUSY, "Owned handles must block embedded shutdown");
        require(jn_release(value) == JN_OK, "Native handle release failed");
        require(jn_try_shutdown() == JN_OK, "Idle embedded shutdown failed");
        require(jn_attach_thread() == JN_SHUTTING_DOWN, "Shutdown must reject new work");
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
