package com.github.xpenatan.jnative.classlib.java.util;

import com.github.xpenatan.jnative.interop.NativeInclude;
import com.github.xpenatan.jnative.substitution.SubstituteClass;
import java.io.Serializable;
import java.util.*;

@NativeInclude("jn_collections.hpp")
@SubstituteClass("java.util.ArrayList")
public class ArrayList<E> extends AbstractList<E>
        implements List<E>, RandomAccess, Cloneable, Serializable {
    private Object[] values;
    private int count;
    private boolean defaultCapacity;

    // A zero-length backing array has no writable slots. Initialize it only
    // when needed, without adding a class initializer to ArrayList.add.
    private static final class Empty {
        private static final Object[] VALUES = new Object[0];
    }

    public ArrayList() {
        values = Empty.VALUES;
        defaultCapacity = true;
    }

    public ArrayList(int capacity) {
        if(capacity < 0) throw new IllegalArgumentException("Negative capacity");
        values = capacity == 0 ? Empty.VALUES : new Object[capacity];
    }

    public ArrayList(Collection<? extends E> other) {
        values = other.toArray();
        count = values.length;
    }

    public int size() {
        return count;
    }

    private void bounds(int index) {
        if(index < 0 || index >= count) throw new IndexOutOfBoundsException();
    }

    public void ensureCapacity(int capacity) {
        if(defaultCapacity && capacity <= 10) return;
        if(capacity <= values.length) return;
        grow(capacity);
        ++modCount;
    }

    private void grow(int capacity) {
        // An append to a full Integer.MAX_VALUE-sized list wraps count + 1.
        if(capacity < 0) throw new OutOfMemoryError();
        int length = values.length;
        // Keep small lists compact. Once the backing array fills, doubling
        // amortizes the zero initialization and copying of reference slots.
        // Near the array limit fall back to the requested minimum on overflow.
        int size = length < 16 ? length + (length >> 1) + 1 : length + length;
        if(defaultCapacity && size < 10) size = 10;
        if(size < capacity) size = capacity;
        Object[] grown = new Object[size];
        if(count != 0) System.arraycopy(values, 0, grown, 0, count);
        values = grown;
        defaultCapacity = false;
    }

    public void trimToSize() {
        Object[] trimmed = new Object[count];
        System.arraycopy(values, 0, trimmed, 0, count);
        values = trimmed;
        defaultCapacity = false;
        ++modCount;
    }

    @SuppressWarnings("unchecked")
    public E get(int index) {
        bounds(index);
        return (E)values[index];
    }

    @SuppressWarnings("unchecked")
    public E set(int index, E value) {
        bounds(index);
        E previous = (E)values[index];
        values[index] = value;
        return previous;
    }

    @Override
    public boolean add(E value) {
        int index = count;
        if(index == values.length) grow(index + 1);
        values[index] = value;
        count = index + 1;
        ++modCount;
        return true;
    }

    public void add(int index, E value) {
        if(index < 0 || index > count) throw new IndexOutOfBoundsException();
        if(count == values.length) grow(count + 1);
        if(index < count) System.arraycopy(values, index, values, index + 1, count - index);
        values[index] = value;
        ++count;
        ++modCount;
    }

    @SuppressWarnings("unchecked")
    public E remove(int index) {
        bounds(index);
        E previous = (E)values[index];
        if(index + 1 < count) System.arraycopy(values, index + 1, values, index, count - index - 1);
        values[--count] = null;
        ++modCount;
        return previous;
    }

    public void clear() {
        Arrays.fill(values, 0, count, null);
        count = 0;
        ++modCount;
    }
}
