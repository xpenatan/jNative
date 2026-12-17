#pragma once
#include "jn_classlib.hpp"
#include <algorithm>

namespace jnative {
// The emitter proves that the iterator is local and only hasNext and next
// are observed. Its original Java local holds the map, so the ordinary
// liveness analysis keeps the owner rooted across calls. The saved next
// node can become detached after a modification and needs its own root.
template<class Map, class Node> class LocalEntryCursor {
    LocalRoot<> next_;
    std::int32_t expected_ = 0;
public:
    Object* start(Object* owner) {
        auto map = static_cast<Map*>(require_non_null(owner));
        expected_ = map->changes.get();
        next_.set(map->head.get());
        return owner;
    }
    std::int32_t has_next(Object*) const { return next_.get() != nullptr; }
    Object* advance(Object* owner) {
        if (expected_ != static_cast<Map*>(owner)->changes.get())
            raise("java/util/ConcurrentModificationException");
        auto current = static_cast<Node*>(next_.get());
        if (!current) raise("java/util/NoSuchElementException");
        next_.set(current->after.get());
        return current;
    }
};

// With no other mutator and no calls except simple getters, the map
// keeps every node reachable. Publish the owner once per traversal.
template<class Map, class Node> class ReadOnlyEntryCursor {
    LocalRoot<> owner_;
    Object* next_ = nullptr;
public:
    Object* start(Object* owner) {
        auto map = static_cast<Map*>(require_non_null(owner));
        owner_.set(map);
        next_ = map->head.get();
        return owner;
    }
    std::int32_t has_next(Object*) {
        if (next_) return 1;
        owner_.set(nullptr);
        return 0;
    }
    Object* advance(Object*) {
        // Only reached from the true edge of the immediately preceding
        // has_next() in the same basic loop.
        auto current = static_cast<Node*>(next_);
        if (!current) raise("java/util/NoSuchElementException");
        next_ = current->after.get();
        return current;
    }
};

inline std::int32_t hashmap_index_hash(std::int32_t code, bool spread) {
    // Java's hash spread is its own inverse.
    return spread ? code : code ^ unsigned_shift(code, 16);
}

inline Object* hashmap_first_node(ReferenceArray* table, std::int32_t hash) {
    // HashMap's private table starts at capacity >= 1 and only doubles. The
    // mask therefore proves the index is in range, including negative hashes.
    const auto slot = static_cast<std::uint32_t>(hash)
            & (static_cast<std::uint32_t>(table->length) - 1);
    return table->elements[slot].get();
}

template<class Equals>
JNATIVE_NOINLINE std::int32_t hashmap_lookup_equals(Object* receiver, Object* key,
                                                   Object* node, Object* stored, Equals equals) {
    RootFrame<4> roots;
    roots.slot(0) = receiver;
    roots.slot(1) = key;
    roots.slot(2) = node;
    roots.slot(3) = stored;
    roots.heap().poll_if_requested();
    return equals(key, stored);
}

template<class Equals, class Hash, class Key, class Value, class Next>
JNATIVE_NOINLINE Object* hashmap_lookup_chain(Object* receiver, Object* key, Object* node,
        std::int32_t code, std::int32_t return_value,
        Equals equals, Hash hash, Key node_key, Value value, Next next) {
    auto& heap = managed_heap();
    while (node) {
        if (heap.collection_pending()) poll_with_roots(heap, receiver, key, node);
        if (hash.get(node) == code) {
            Object* stored = node_key.get(node);
            std::int32_t matches = key == stored;
            if (!matches && key && !equals.try_invoke(&matches, key, stored))
                matches = hashmap_lookup_equals(receiver, key, node, stored, equals);
            if (matches) return return_value ? value.get(node) : node;
        }
        node = next.get(node);
    }
    return nullptr;
}

template<class Lookup, class HashCode, class Equals, class Buckets, class Spread, class Hash,
         class Key, class Value, class Next>
JNATIVE_FORCEINLINE Object* hashmap_lookup(Object* receiver, Object* key, std::int32_t return_value,
                      Lookup fallback, HashCode hash_code, Equals equals,
                      Buckets buckets, Spread spread, Hash hash, Key node_key, Value value, Next next) {
    // Subclasses may override the protected hash/equality hooks. Their Java
    // driver remains authoritative; exact base maps can use Object callbacks.
    // The protected callback owns argument publication. No references survive
    // this terminal fallback, so another driver root frame would be redundant.
    if (!buckets.exact_owner(receiver)) return fallback(receiver, key, return_value);
    std::int32_t code = 0;
    if (key && !hash_code.try_invoke(&code, key)) return fallback(receiver, key, return_value);
    const auto original = code;
    code ^= unsigned_shift(code, 16);
    auto* table = reference_array(buckets.get(receiver));
    Object* node = hashmap_first_node(table, spread.get(receiver) ? code : original);
    if (!node) return nullptr;
    // Keep first-bucket work bounded and inline. Traversal state and cooperative
    // slow calls then do not enlarge the common path's register/stack footprint.
    if (hash.get(node) == code) {
        Object* stored = node_key.get(node);
        if (key == stored) return return_value ? value.get(node) : node;
        if (key) {
            std::int32_t matches;
            if (!equals.try_invoke(&matches, key, stored))
                return hashmap_lookup_chain(receiver, key, node, code, return_value,
                                            equals, hash, node_key, value, next);
            if (matches) return return_value ? value.get(node) : node;
        }
    }
    node = next.get(node);
    return node ? hashmap_lookup_chain(receiver, key, node, code, return_value,
                                      equals, hash, node_key, value, next) : nullptr;
}

inline std::int32_t hashmap_capacity(std::int32_t capacity) {
    std::int32_t size = 1;
    while (size < capacity && size < (1 << 30)) size <<= 1;
    return size;
}

template<class Buckets, class Spread, class Head, class Tail, class Count, class Changes, class Load, class Threshold,
        class Hash, class Key, class Value, class Next, class Before, class After>
struct HashMapState {
    Buckets buckets; Spread spread; Head head; Tail tail; Count count; Changes changes; Load load; Threshold threshold;
    Hash hash; Key key; Value value; Next next; Before before; After after;
};

template<class State, class Equals>
Object* hashmap_locate(FrameRoot<>& map, FrameRoot<>& wanted, FrameRoot<>& node,
                       std::int32_t code, State fields, Equals equals) {
    // Reuse the caller's published slots through callbacks and collision-chain polls.
    Object* buckets = fields.buckets.get(map.get());
    auto index = hashmap_index_hash(code, fields.spread.get(map.get()));
    node.set(reference_get(buckets, index & (array_length(buckets) - 1)));
    std::uint32_t work = 0;
    while (node.get()) {
        if (fields.hash.get(node.get()) == code
                && equals(map.get(), wanted.get(), fields.key.get(node.get()))) return node.get();
        node.set(fields.next.get(node.get()));
        if ((++work & 1023) == 0) safepoint();
    }
    return nullptr;
}

template<class State, class MakeBuckets>
JNATIVE_NOINLINE void hashmap_grow(Object* receiver, State fields, MakeBuckets make_buckets) {
    RootFrame<3> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> source(roots.slot(1), fields.buckets.get(map.get()));
    FrameRoot<> grown(roots.slot(2));
    auto* source_array = reference_array(source.get());
    const std::int32_t size = source_array->length;
    if (size >= (1 << 30)) return;
    grown.set(make_buckets(size << 1));
    auto* grown_array = reference_array(grown.get());
    // Check the new table once. A mask of (positive length - 1)
    // bounds every destination slot, including negative hashes.
    grown_array->bounds(0);
    const std::int32_t mask = grown_array->length - 1;
    const bool spread = fields.spread.get(map.get());
    const bool compatible = grown_array->accepts_any_reference
            || (source_array->component_class_id != 0
                && source_array->component_class_id == grown_array->component_class_id);
    // Managed addresses and array metadata are stable across a collection.
    // Both arrays stay rooted; equal component IDs prove every transferred
    // reference is store-compatible without checking each node's type again.
    // Relinking can detach the unprocessed suffix. Only the cursor survives
    // a poll, so publish it there instead of updating two roots per node.
    LoopSafepoint polls(roots.heap());
    auto* input = source_array->elements.get();
    auto* output = grown_array->elements.get();
    std::uint32_t work = 0;
    for (std::int32_t i = 0; i < size; ++i) {
        Object* node = input[i].get();
        while (node) {
            Object* next = fields.next.get(node);
            std::int32_t slot = hashmap_index_hash(fields.hash.get(node), spread) & mask;
            auto& entry = output[slot];
            fields.next.set(node, entry.get());
            if (compatible) entry.set(node);
            else reference_set_in_bounds(grown_array, slot, node);
            node = next;
            if ((++work & 1023) == 0 && polls.pending()) poll_with_roots(roots.heap(), node);
        }
        if ((++work & 1023) == 0) polls.poll();
    }
    fields.buckets.set(map.get(), grown.get());
    fields.threshold.set(map.get(), static_cast<float>(grown_array->length) * fields.load.get(map.get()));
}

struct HashMapBucket {
    ReferenceArray* table;
    std::int32_t slot;
    Object* first;
};

template<class State>
inline HashMapBucket hashmap_bucket(Object* map, std::int32_t index_hash, State fields) {
    auto* table = reference_array(fields.buckets.get(map));
    // Same nonempty power-of-two table invariant as hashmap_first_node.
    const auto slot = index_hash & (table->length - 1);
    return {table, slot, table->elements[slot].get()};
}

// The insertion-order list keeps every node reachable while the bucket
// chains are rebuilt, even at polls.
// Only touch occupied buckets, so the switch costs O(size) even on sparse
// maps. No Java callback or node allocation is needed.
template<class State>
JNATIVE_NOINLINE void hashmap_spread(Object* map, ReferenceArray* table, State fields) {
    RootFrame<2> roots;
    roots.slot(0) = map;
    roots.slot(1) = table;
    const auto mask = table->length - 1;
    std::uint32_t work = 0;
    for (auto node = fields.head.get(map); node; node = fields.after.get(node)) {
        auto slot = hashmap_index_hash(fields.hash.get(node), false) & mask;
        table->elements[slot].set(nullptr);
        if ((++work & 1023) == 0) safepoint();
    }
    for (auto node = fields.head.get(map); node; node = fields.after.get(node)) {
        auto& entry = table->elements[fields.hash.get(node) & mask];
        fields.next.set(node, entry.get());
        entry.set(node);
        if ((++work & 1023) == 0) safepoint();
    }
    fields.spread.set(map, true);
}

// Borrow the factory for the duration of put. In particular a replacement
// should neither copy nor invoke the full and bounded constructor callbacks.
template<class MakeNode>
inline Object* hashmap_try_node(const MakeNode&, std::int32_t, Object*, Object*, Object*) {
    return nullptr;
}

template<class Full, class Bounded>
JNATIVE_FORCEINLINE Object* hashmap_try_node(const RuntimeCallback<Full, Bounded>& factory,
        std::int32_t code, Object* key, Object* value, Object* first) {
    Object* node = nullptr;
    return factory.try_invoke(&node, code, key, value, first) ? node : nullptr;
}

// Only a full factory call can poll. Keep the live table and receiver
// visible while the callback protects its own arguments during allocation.
template<class MakeNode>
JNATIVE_NOINLINE Object* hashmap_make_node(Object* receiver, Object* key, Object* value,
        std::int32_t code, HashMapBucket bucket, const MakeNode& make_node) {
    RootFrame<2> roots;
    roots.slot(0) = receiver;
    roots.slot(1) = bucket.table;
    return make_node(code, key, value, bucket.first);
}

// Replacing a value needs neither an allocation frame nor a growth check.
// Keep those costs out of the common successful probe in hashmap_put.
template<class State, class MakeNode, class MakeBuckets>
JNATIVE_NOINLINE Object* hashmap_insert(Object* map, Object* key, Object* value, std::int32_t code,
                      HashMapBucket bucket, State fields, const MakeNode& make_node, MakeBuckets make_buckets) {
    Object* node = hashmap_try_node(make_node, code, key, value, bucket.first);
    if (!node) node = hashmap_make_node(map, key, value, code, bucket, make_node);
    // HashMap's private factories create only final Node instances and
    // Node[] tables. The masked slot stays valid in the rooted, nonmoving
    // table during allocation. Publish through the ordinary field store.
    bucket.table->elements[bucket.slot].set(node);
    Object* previous = fields.tail.get(map);
    fields.before.set(node, previous);
    if (!previous) fields.head.set(map, node);
    else fields.after.set(previous, node);
    fields.tail.set(map, node);
    const auto count = add(fields.count.get(map), 1);
    fields.count.set(map, count);
    fields.changes.set(map, add(fields.changes.get(map), 1));
    if (bucket.first && !fields.spread.get(map)
            && ((fields.hash.get(bucket.first) ^ code) & (bucket.table->length - 1)) != 0)
        hashmap_spread(map, bucket.table, fields);
    if (static_cast<float>(count) > fields.threshold.get(map))
        hashmap_grow(map, fields, make_buckets);
    return nullptr;
}

template<class State, class Hash, class Equals, class MakeNode, class MakeBuckets>
JNATIVE_NOINLINE Object* hashmap_put_slow(Object* receiver, Object* key, Object* value,
        std::int32_t code, bool hashed, State fields, Hash hash, Equals equals,
        const MakeNode& make_node, MakeBuckets make_buckets) {
    RootFrame<4> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> wanted(roots.slot(1), key);
    FrameRoot<> replacement(roots.slot(2), value);
    FrameRoot<> node(roots.slot(3));
    // Never repeat a hash callback already executed by the bounded path.
    if (!hashed) code = hash(map.get(), wanted.get());
    node.set(hashmap_locate(map, wanted, node, code, fields, equals));
    if (node.get()) {
        Object* old = fields.value.get(node.get());
        fields.value.set(node.get(), replacement.get());
        return old;
    }
    auto bucket = hashmap_bucket(map.get(), hashmap_index_hash(code, fields.spread.get(map.get())), fields);
    return hashmap_insert(map.get(), wanted.get(), replacement.get(), code, bucket, fields, make_node, make_buckets);
}

// Subclasses that inherit both hooks can use the same bounded probe.
// If either callback can dispatch to an override, retain the exact-class
// check and the rooted driver for all other receivers.
template<class Hash, class Equals, class Buckets>
inline bool hashmap_default_hooks(Object* map, const Buckets& buckets) {
    return Hash::calls_declared_method && Equals::calls_declared_method
            ? map != nullptr : buckets.exact_owner(map);
}

template<class Hash, class Equals, class MakeNode, class MakeBuckets, class HashCode,
         class ObjectEquals, class... Fields>
JNATIVE_FORCEINLINE Object* hashmap_put(Object* receiver, Object* key, Object* value, Hash hash, Equals equals,
        const MakeNode& make_node, MakeBuckets make_buckets, HashCode hash_code,
        ObjectEquals object_equals, Fields... accessors) {
    auto fields = HashMapState<Fields...>{accessors...};
    std::int32_t code = 0;
    if (!hashmap_default_hooks<Hash, Equals>(receiver, fields.buckets) || (key && !hash_code.try_invoke(&code, key)))
        return hashmap_put_slow(receiver, key, value, 0, false, fields, hash, equals, make_node, make_buckets);
    const auto original = code;
    code ^= unsigned_shift(code, 16);
    auto bucket = hashmap_bucket(receiver, fields.spread.get(receiver) ? code : original, fields);
    Object* node = bucket.first;
    // Distinct full hashes can share the same bucket. Skip at most four
    // entries without calling Java, then leave longer chains to the rooted
    // traversal. Stop at the first matching hash to preserve equality order.
    unsigned skipped = 0;
    while (node && fields.hash.get(node) != code) {
        node = fields.next.get(node);
        if (++skipped == 4 && node)
            return hashmap_put_slow(receiver, key, value, code, true, fields, hash, equals, make_node, make_buckets);
    }
    if (node) {
        Object* stored = fields.key.get(node);
        std::int32_t matches = key == stored;
        // An identical key can be replaced anywhere in the prefix. If
        // equality may need to continue down the chain, delegate before
        // any user callback so that each equality test runs only once.
        if (!matches && (fields.next.get(node)
                || (key && !object_equals.try_invoke(&matches, key, stored))))
            return hashmap_put_slow(receiver, key, value, code, true, fields, hash, equals, make_node, make_buckets);
        if (matches) {
            Object* old = fields.value.get(node);
            fields.value.set(node, value);
            return old;
        }
        // An equality callback may mutate or resize the map. Only reuse
        // the first probe when no user code intervenes before insertion.
        bucket = hashmap_bucket(receiver, fields.spread.get(receiver) ? code : original, fields);
    }
    return hashmap_insert(receiver, key, value, code, bucket, fields, make_node, make_buckets);
}

// No callbacks or polls remain after a match. Read the current table again
// because a Java equality callback may have changed it during the search.
template<class State>
inline Object* hashmap_unlink(Object* map, Object* previous, Object* node, std::int32_t slot, State fields) {
    Object* next = fields.next.get(node);
    if (previous) fields.next.set(previous, next);
    else reference_set(fields.buckets.get(map), slot, next);
    Object* before = fields.before.get(node);
    Object* after = fields.after.get(node);
    // An escaped Map.Entry must not keep the insertion-order list alive.
    // Iterators save their successor before returning an entry. Keep the
    // bucket link intact for searches inside reentrant equality callbacks.
    if (before) {
        fields.after.set(before, after);
        fields.before.set(node, nullptr);
    } else fields.head.set(map, after);
    if (after) {
        fields.before.set(after, before);
        fields.after.set(node, nullptr);
    } else fields.tail.set(map, before);
    fields.count.set(map, sub(fields.count.get(map), 1));
    fields.changes.set(map, add(fields.changes.get(map), 1));
    return fields.value.get(node);
}

template<class State, class Hash, class Equals>
JNATIVE_NOINLINE Object* hashmap_remove_slow(Object* receiver, Object* key, std::int32_t code, bool hashed,
        State fields, Hash hash, Equals equals) {
    RootFrame<4> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> wanted(roots.slot(1), key);
    FrameRoot<> previous(roots.slot(2));
    FrameRoot<> node(roots.slot(3));
    if (!hashed) code = hash(map.get(), wanted.get());
    auto bucket = hashmap_bucket(map.get(), hashmap_index_hash(code, fields.spread.get(map.get())), fields);
    node.set(bucket.first);
    std::uint32_t work = 0;
    while (node.get()) {
        if (fields.hash.get(node.get()) == code
                && equals(map.get(), wanted.get(), fields.key.get(node.get())))
            return hashmap_unlink(map.get(), previous.get(), node.get(), bucket.slot, fields);
        previous.set(node.get());
        node.set(fields.next.get(node.get()));
        if ((++work & 1023) == 0) safepoint();
    }
    return nullptr;
}

template<class Hash, class Equals, class HashCode, class... Fields>
inline Object* hashmap_remove(Object* receiver, Object* key, Hash hash, Equals equals,
        HashCode hash_code, Fields... accessors) {
    auto fields = HashMapState<Fields...>{accessors...};
    std::int32_t original = 0;
    if (!hashmap_default_hooks<Hash, Equals>(receiver, fields.buckets) || (key && !hash_code.try_invoke(&original, key)))
        return hashmap_remove_slow(receiver, key, 0, false, fields, hash, equals);
    const auto code = original ^ unsigned_shift(original, 16);
    auto bucket = hashmap_bucket(receiver, fields.spread.get(receiver) ? code : original, fields);
    if (!bucket.first) return nullptr;
    // HashMap.keysEqual accepts identity before calling user code. Keep
    // equality and collision traversal rooted, without hashing twice.
    if (fields.hash.get(bucket.first) == code && fields.key.get(bucket.first) == key)
        return hashmap_unlink(receiver, nullptr, bucket.first, bucket.slot, fields);
    return hashmap_remove_slow(receiver, key, code, true, fields, hash, equals);
}

template<class Buckets, class Head, class Tail, class Count, class Changes>
void hashmap_clear(Object* receiver, Buckets buckets, Head head, Tail tail, Count count, Changes changes) {
    RootFrame<2> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> table(roots.slot(1), buckets.get(map.get()));
    tail.set(map.get(), nullptr);
    head.set(map.get(), nullptr);
    std::int32_t size = array_length(table.get());
    for (std::int32_t i = 0; i < size; ++i) {
        reference_set(table.get(), i, nullptr);
        if ((i & 1023) == 1023) safepoint();
    }
    count.set(map.get(), 0);
    changes.set(map.get(), add(changes.get(map.get()), 1));
}

template<class Left, class Right>
Object* treemap_extreme(Object* initial, std::uint8_t last, Left left, Right right) {
    RootFrame<2> roots;
    FrameRoot<> node(roots.slot(0), initial);
    FrameRoot<> next(roots.slot(1));
    std::uint32_t work = 0;
    while (node.get()) {
        next.set(last ? right.get(node.get()) : left.get(node.get()));
        if (!next.get()) return node.get();
        node.set(next.get());
        if ((++work & 1023) == 0) safepoint();
    }
    return nullptr;
}

template<class Root, class Count, class Changes, class Left, class Right, class Height, class Key, class Value>
struct TreeMapState {
    Root root; Count count; Changes changes; Left left; Right right; Height height; Key key; Value value;

    std::int32_t node_height(Object* node) const { return node ? height.get(node) : 0; }
    void refresh(Object* node) const {
        height.set(node, add(1, std::max(node_height(left.get(node)), node_height(right.get(node)))));
    }
    Object* rotate_left(Object* initial) const {
        RootFrame<2> roots;
        FrameRoot<> node(roots.slot(0), initial);
        FrameRoot<> next(roots.slot(1), right.get(node.get()));
        right.set(node.get(), left.get(next.get()));
        left.set(next.get(), node.get());
        refresh(node.get());
        refresh(next.get());
        return next.get();
    }
    Object* rotate_right(Object* initial) const {
        RootFrame<2> roots;
        FrameRoot<> node(roots.slot(0), initial);
        FrameRoot<> next(roots.slot(1), left.get(node.get()));
        left.set(node.get(), right.get(next.get()));
        right.set(next.get(), node.get());
        refresh(node.get());
        refresh(next.get());
        return next.get();
    }
    Object* balance(Object* initial) const {
        RootFrame<2> roots;
        FrameRoot<> node(roots.slot(0), initial);
        FrameRoot<> child(roots.slot(1));
        refresh(node.get());
        std::int32_t difference = sub(node_height(left.get(node.get())), node_height(right.get(node.get())));
        if (difference > 1) {
            child.set(left.get(node.get()));
            if (node_height(left.get(child.get())) < node_height(right.get(child.get())))
                left.set(node.get(), rotate_left(child.get()));
            return rotate_right(node.get());
        }
        if (difference < -1) {
            child.set(right.get(node.get()));
            if (node_height(right.get(child.get())) < node_height(left.get(child.get())))
                right.set(node.get(), rotate_right(child.get()));
            return rotate_left(node.get());
        }
        return node.get();
    }
    template<class Compare>
    Object* find(Object* receiver, Object* key_object, Compare compare) const {
        RootFrame<3> roots;
        FrameRoot<> map(roots.slot(0), receiver);
        FrameRoot<> wanted(roots.slot(1), key_object);
        FrameRoot<> node(roots.slot(2), root.get(map.get()));
        std::uint32_t work = 0;
        while (node.get()) {
            std::int32_t order = compare(map.get(), wanted.get(), key.get(node.get()));
            if (!order) return node.get();
            node.set(order < 0 ? left.get(node.get()) : right.get(node.get()));
            if ((++work & 1023) == 0) safepoint();
        }
        return nullptr;
    }
    template<class Compare>
    Object* insert(Object* receiver, Object* initial, Object* added_object, Compare compare) const {
        RootFrame<4> roots;
        FrameRoot<> map(roots.slot(0), receiver);
        FrameRoot<> node(roots.slot(1), initial);
        FrameRoot<> added(roots.slot(2), added_object);
        FrameRoot<> child(roots.slot(3));
        if (!node.get()) return added.get();
        safepoint();
        if (compare(map.get(), key.get(added.get()), key.get(node.get())) < 0) {
            child.set(insert(map.get(), left.get(node.get()), added.get(), compare));
            left.set(node.get(), child.get());
        }
        else {
            child.set(insert(map.get(), right.get(node.get()), added.get(), compare));
            right.set(node.get(), child.get());
        }
        return balance(node.get());
    }
    template<class Compare>
    Object* erase(Object* receiver, Object* initial, Object* key_object, Compare compare) const {
        RootFrame<6> roots;
        FrameRoot<> map(roots.slot(0), receiver);
        FrameRoot<> node(roots.slot(1), initial);
        FrameRoot<> wanted(roots.slot(2), key_object);
        FrameRoot<> child(roots.slot(3));
        FrameRoot<> next(roots.slot(4));
        FrameRoot<> successor_key(roots.slot(5));
        safepoint();
        std::int32_t order = compare(map.get(), wanted.get(), key.get(node.get()));
        if (order < 0) {
            child.set(erase(map.get(), left.get(node.get()), wanted.get(), compare));
            left.set(node.get(), child.get());
        }
        else if (order > 0) {
            child.set(erase(map.get(), right.get(node.get()), wanted.get(), compare));
            right.set(node.get(), child.get());
        }
        else {
            if (!left.get(node.get())) return right.get(node.get());
            if (!right.get(node.get())) return left.get(node.get());
            next.set(treemap_extreme(right.get(node.get()), false, left, right));
            successor_key.set(key.get(next.get()));
            child.set(erase(map.get(), right.get(node.get()), successor_key.get(), compare));
            right.set(node.get(), child.get());
            left.set(next.get(), left.get(node.get()));
            right.set(next.get(), right.get(node.get()));
            node.set(next.get());
        }
        return balance(node.get());
    }
};

template<class Compare, class... Fields>
Object* treemap_find(Object* receiver, Object* key, Compare compare, Fields... fields) {
    return TreeMapState<Fields...>{fields...}.find(receiver, key, compare);
}

template<class Compare, class MakeNode, class... Fields>
Object* treemap_put(Object* receiver, Object* key, Object* value, Compare compare,
        MakeNode make_node, Fields... accessors) {
    auto fields = TreeMapState<Fields...>{accessors...};
    RootFrame<7> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> wanted(roots.slot(1), key);
    FrameRoot<> replacement(roots.slot(2), value);
    FrameRoot<> existing(roots.slot(3));
    FrameRoot<> root(roots.slot(4));
    FrameRoot<> added(roots.slot(5));
    FrameRoot<> result(roots.slot(6));
    compare(map.get(), wanted.get(), wanted.get());
    existing.set(fields.find(map.get(), wanted.get(), compare));
    if (existing.get()) {
        result.set(fields.value.get(existing.get()));
        fields.value.set(existing.get(), replacement.get());
        return result.get();
    }
    root.set(fields.root.get(map.get()));
    added.set(make_node(wanted.get(), replacement.get()));
    result.set(fields.insert(map.get(), root.get(), added.get(), compare));
    fields.root.set(map.get(), result.get());
    fields.count.set(map.get(), add(fields.count.get(map.get()), 1));
    fields.changes.set(map.get(), add(fields.changes.get(map.get()), 1));
    return nullptr;
}

template<class Compare, class... Fields>
Object* treemap_remove(Object* receiver, Object* key, Compare compare, Fields... accessors) {
    auto fields = TreeMapState<Fields...>{accessors...};
    RootFrame<5> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> wanted(roots.slot(1), key);
    FrameRoot<> existing(roots.slot(2));
    FrameRoot<> previous(roots.slot(3));
    FrameRoot<> result(roots.slot(4));
    existing.set(fields.find(map.get(), wanted.get(), compare));
    if (!existing.get()) return nullptr;
    previous.set(fields.value.get(existing.get()));
    result.set(fields.erase(map.get(), fields.root.get(map.get()), wanted.get(), compare));
    fields.root.set(map.get(), result.get());
    fields.count.set(map.get(), sub(fields.count.get(map.get()), 1));
    fields.changes.set(map.get(), add(fields.changes.get(map.get()), 1));
    return previous.get();
}

template<class Compare, class... Fields>
Object* treemap_higher(Object* receiver, Object* key, Compare compare, Fields... accessors) {
    auto fields = TreeMapState<Fields...>{accessors...};
    RootFrame<4> roots;
    FrameRoot<> map(roots.slot(0), receiver);
    FrameRoot<> wanted(roots.slot(1), key);
    FrameRoot<> node(roots.slot(2), fields.root.get(map.get()));
    FrameRoot<> result(roots.slot(3));
    std::uint32_t work = 0;
    while (node.get()) {
        if (compare(map.get(), wanted.get(), fields.key.get(node.get())) < 0) {
            result.set(node.get());
            node.set(fields.left.get(node.get()));
        }
        else node.set(fields.right.get(node.get()));
        if ((++work & 1023) == 0) safepoint();
    }
    return result.get();
}

template<class Root, class Count, class Changes>
void treemap_clear(Object* receiver, Root root, Count count, Changes changes) {
    LocalRoot<> map(receiver);
    root.set(map.get(), nullptr);
    count.set(map.get(), 0);
    changes.set(map.get(), add(changes.get(map.get()), 1));
}
}
