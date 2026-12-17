package com.github.xpenatan.jnative.classlib.java.util;

import com.github.xpenatan.jnative.interop.NativeImport;
import com.github.xpenatan.jnative.interop.NativeInclude;
import com.github.xpenatan.jnative.substitution.SubstituteClass;
import java.io.Serializable;
import java.util.*;

@NativeInclude("jn_maps.hpp")
@SubstituteClass("java.util.HashMap")
public class HashMap<K, V> extends AbstractMap<K, V>
        implements Map<K, V>, Cloneable, Serializable {
    private Node<K, V>[] buckets;
    // Nodes retain hash(key) in both layouts. Start with the original
    // low bits and switch once if spreading separates a collision.
    private boolean spreadBuckets;
    private Node<K, V> head, tail;
    private int count, changes;
    private final float loadFactor;
    private float growthThreshold;
    private transient Set<K> keysView;
    private transient Collection<V> valuesView;
    private transient Set<Entry<K, V>> entriesView;

    public HashMap() {
        this(16, 0.75f);
    }

    public HashMap(int capacity) {
        this(capacity, 0.75f);
    }

    @SuppressWarnings("unchecked")
    public HashMap(int capacity, float loadFactor) {
        if(capacity < 0 || !(loadFactor > 0)) throw new IllegalArgumentException();
        int size = capacityNative(capacity);
        buckets = (Node<K, V>[])new Node[size];
        this.loadFactor = loadFactor;
        growthThreshold = size * loadFactor;
    }

    public HashMap(Map<? extends K, ? extends V> values) {
        this();
        putAll(values);
    }

    static final class Node<K, V> implements Map.Entry<K, V> {
        final int hash;
        final K key;
        V value;
        Node<K, V> next;
        Node<K, V> before, after;

        Node(int hash, K key, V value, Node<K, V> next) {
            this.hash = hash;
            this.key = key;
            this.value = value;
            this.next = next;
        }

        public K getKey() {
            return key;
        }

        public V getValue() {
            return value;
        }

        public V setValue(V value) {
            V old = this.value;
            this.value = value;
            return old;
        }

        public boolean equals(Object other) {
            if(!(other instanceof Map.Entry)) return false;
            Map.Entry<?, ?> entry = (Map.Entry<?, ?>)other;
            return Objects.equals(key, entry.getKey()) && Objects.equals(value, entry.getValue());
        }

        public int hashCode() {
            return Objects.hashCode(key) ^ Objects.hashCode(value);
        }

        public String toString() {
            return String.valueOf(key) + "=" + String.valueOf(value);
        }
    }

    protected boolean keysEqual(Object first, Object second) {
        return first == second || first != null && first.equals(second);
    }

    protected int hash(Object key) {
        int hash = key == null ? 0 : key.hashCode();
        return hash ^ (hash >>> 16);
    }

    @SuppressWarnings("unchecked")
    private Node<K, V> find(Object key) {
        return (Node<K, V>)lookupNative(this, key, false);
    }

    public int size() {
        return count;
    }

    public boolean containsKey(Object key) {
        return find(key) != null;
    }

    @SuppressWarnings("unchecked")
    public V get(Object key) {
        return (V)lookupNative(this, key, true);
    }

    @SuppressWarnings("unchecked")
    public V put(K key, V value) {
        return (V)putNative(this, key, value);
    }

    @SuppressWarnings("unchecked")
    public V remove(Object key) {
        return (V)removeNative(this, key);
    }

    public void clear() {
        clearNative(this);
    }

    private static Node newNode(int hash, Object key, Object value, Node next) {
        return new Node(hash, key, value, next);
    }

    private static Node[] newBuckets(int capacity) {
        return new Node[capacity];
    }

    @NativeImport(value = "jnative::hashmap_capacity", managed = true, runtimeOnly = true, bounded = true)
    private static native int capacityNative(int capacity);

    private static Object lookup(HashMap self, Object key, boolean returnValue) {
        int hash = self.hash(key);
        int indexHash = self.spreadBuckets ? hash : hash ^ (hash >>> 16);
        Node node = self.buckets[indexHash & (self.buckets.length - 1)];
        while (node != null) {
            if (node.hash == hash && self.keysEqual(key, node.key))
                return returnValue ? node.value : node;
            node = node.next;
        }
        return null;
    }

    @NativeImport(value = "jnative::hashmap_lookup", managed = true, runtimeOnly = true,
            managesRoots = true, callbacksSynchronous = true, boundedCallbacks = true,
            callbacks = {"java/util/HashMap.lookup(Ljava/util/HashMap;Ljava/lang/Object;Z)Ljava/lang/Object;",
                    "java/lang/Object.hashCode()I", "java/lang/Object.equals(Ljava/lang/Object;)Z"},
            callbackKinds = {NativeImport.Invocation.STATIC, NativeImport.Invocation.VIRTUAL, NativeImport.Invocation.VIRTUAL},
            fields = {"java/util/HashMap.buckets:[Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.spreadBuckets:Z",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.hash:I",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.key:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.value:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.next:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;"})
    private static native Object lookupNative(HashMap self, Object key, boolean returnValue);

    @NativeImport(value = "jnative::hashmap_put", managed = true, runtimeOnly = true, managesRoots = true,
            callbacksSynchronous = true, boundedCallbacks = true,
            callbacks = {"java/util/HashMap.hash(Ljava/lang/Object;)I",
                    "java/util/HashMap.keysEqual(Ljava/lang/Object;Ljava/lang/Object;)Z",
                    "java/util/HashMap.newNode(ILjava/lang/Object;Ljava/lang/Object;Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;)Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.newBuckets(I)[Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/lang/Object.hashCode()I", "java/lang/Object.equals(Ljava/lang/Object;)Z"},
            callbackKinds = {NativeImport.Invocation.VIRTUAL, NativeImport.Invocation.VIRTUAL,
                    NativeImport.Invocation.STATIC, NativeImport.Invocation.STATIC,
                    NativeImport.Invocation.VIRTUAL, NativeImport.Invocation.VIRTUAL},
            fields = {"java/util/HashMap.buckets:[Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.spreadBuckets:Z",
                    "java/util/HashMap.head:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.tail:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.count:I",
                    "java/util/HashMap.changes:I",
                    "java/util/HashMap.loadFactor:F",
                    "java/util/HashMap.growthThreshold:F",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.hash:I",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.key:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.value:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.next:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.before:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.after:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;"})
    private static native Object putNative(HashMap self, Object key, Object value);

    @NativeImport(value = "jnative::hashmap_remove", managed = true, runtimeOnly = true, managesRoots = true,
            callbacksSynchronous = true, boundedCallbacks = true,
            callbacks = {"java/util/HashMap.hash(Ljava/lang/Object;)I",
                    "java/util/HashMap.keysEqual(Ljava/lang/Object;Ljava/lang/Object;)Z",
                    "java/lang/Object.hashCode()I"},
            callbackKinds = {NativeImport.Invocation.VIRTUAL, NativeImport.Invocation.VIRTUAL, NativeImport.Invocation.VIRTUAL},
            fields = {"java/util/HashMap.buckets:[Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.spreadBuckets:Z",
                    "java/util/HashMap.head:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.tail:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.count:I",
                    "java/util/HashMap.changes:I",
                    "java/util/HashMap.loadFactor:F",
                    "java/util/HashMap.growthThreshold:F",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.hash:I",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.key:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.value:Ljava/lang/Object;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.next:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.before:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "com/github/xpenatan/jnative/classlib/java/util/HashMap$Node.after:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;"})
    private static native Object removeNative(HashMap self, Object key);

    @NativeImport(value = "jnative::hashmap_clear", managed = true, runtimeOnly = true, managesRoots = true,
            fields = {"java/util/HashMap.buckets:[Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.head:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.tail:Lcom/github/xpenatan/jnative/classlib/java/util/HashMap$Node;",
                    "java/util/HashMap.count:I", "java/util/HashMap.changes:I"})
    private static native void clearNative(HashMap self);

    // A static hierarchy keeps just one reference to the map in each cursor.
    private abstract static class Cursor<K, V, T> implements Iterator<T> {
        final HashMap<K, V> owner;
        int expected;
        Node<K, V> next, last;

        Cursor(HashMap<K, V> owner) {
            this.owner = owner;
            expected = owner.changes;
            next = owner.head;
        }

        void check() {
            if(expected != owner.changes) throw new ConcurrentModificationException();
        }

        public boolean hasNext() {
            return next != null;
        }

        final Node<K, V> nextNode() {
            check();
            Node<K, V> current = next;
            if(current == null) throw new NoSuchElementException();
            last = current;
            next = current.after;
            return current;
        }

        public void remove() {
            check();
            if(last == null) throw new IllegalStateException();
            owner.remove(last.key);
            last = null;
            expected = owner.changes;
        }
    }

    private static final class KeyCursor<K, V> extends Cursor<K, V, K> {
        KeyCursor(HashMap<K, V> owner) {
            super(owner);
        }

        public K next() {
            return nextNode().key;
        }
    }

    private static final class ValueCursor<K, V> extends Cursor<K, V, V> {
        ValueCursor(HashMap<K, V> owner) {
            super(owner);
        }

        public V next() {
            return nextNode().value;
        }
    }

    private static final class EntryCursor<K, V> extends Cursor<K, V, Entry<K, V>> {
        EntryCursor(HashMap<K, V> owner) {
            super(owner);
        }

        public Entry<K, V> next() {
            return nextNode();
        }
    }

    public Set<K> keySet() {
        if(keysView == null) keysView = new Keys();
        return keysView;
    }

    private class Keys extends AbstractSet<K> {
        public int size() {
            return count;
        }

        public Iterator<K> iterator() {
            return new KeyCursor<>(HashMap.this);
        }

        public boolean contains(Object key) {
            return containsKey(key);
        }

        public boolean remove(Object key) {
            if(!containsKey(key)) return false;
            HashMap.this.remove(key);
            return true;
        }

        public void clear() {
            HashMap.this.clear();
        }
    }

    public Collection<V> values() {
        if(valuesView == null) valuesView = new Values();
        return valuesView;
    }

    private class Values extends AbstractCollection<V> {
        public int size() {
            return count;
        }

        public Iterator<V> iterator() {
            return new ValueCursor<>(HashMap.this);
        }

        public void clear() {
            HashMap.this.clear();
        }
    }

    public Set<Entry<K, V>> entrySet() {
        if(entriesView == null) entriesView = new Entries();
        return entriesView;
    }

    private class Entries extends AbstractSet<Entry<K, V>> {
        public int size() {
            return count;
        }

        public Iterator<Entry<K, V>> iterator() {
            return new EntryCursor<>(HashMap.this);
        }

        public void clear() {
            HashMap.this.clear();
        }

        public boolean contains(Object value) {
            if(!(value instanceof Map.Entry)) return false;
            Map.Entry<?, ?> entry = (Map.Entry<?, ?>)value;
            Node<K, V> node = find(entry.getKey());
            return node != null && Objects.equals(node.value, entry.getValue());
        }

        public boolean remove(Object value) {
            if(!contains(value)) return false;
            HashMap.this.remove(((Map.Entry<?, ?>)value).getKey());
            return true;
        }
    }
}
