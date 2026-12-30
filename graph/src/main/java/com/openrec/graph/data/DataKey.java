package com.openrec.graph.data;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.google.common.reflect.TypeParameter;
import com.google.common.reflect.TypeToken;

/** A named port. The complete type participates in plan validation, including generic arguments. */
public final class DataKey<T> {
    private final String name;
    private final TypeToken<T> type;

    private DataKey(String name, TypeToken<T> type) {
        if (name == null || name.isBlank() || type == null)
            throw new IllegalArgumentException("data key requires name and type");
        this.name = name.trim();
        this.type = type;
    }

    public static <T> DataKey<T> of(String name, Class<T> type) {
        if (type == null)
            throw new IllegalArgumentException("data key requires name and type");
        return new DataKey<>(name, TypeToken.of(type));
    }

    public static <T> DataKey<T> parameterized(String name, TypeToken<T> type) {
        return new DataKey<>(name, type);
    }

    public static <T> DataKey<List<T>> listOf(String name, Class<T> elementType) {
        return parameterized(name, new TypeToken<List<T>>() {}.where(new TypeParameter<T>() {}, elementType));
    }

    /** Snapshot collection structure at typed boundaries. Elements remain owned by their producer. */
    Object snapshot(Object value) {
        getType().cast(value);
        Object copy = value;
        if (value instanceof List<?> list)
            copy = Collections.unmodifiableList(new ArrayList<>(list));
        else if (value instanceof Set<?> set)
            copy = Collections.unmodifiableSet(new LinkedHashSet<>(set));
        else if (value instanceof Map<?, ?> map)
            copy = Collections.unmodifiableMap(new LinkedHashMap<>(map));
        if (!getType().isInstance(copy))
            throw new IllegalArgumentException("use a collection interface for graph key " + this);
        return copy;
    }

    public String getName() {
        return name;
    }

    @SuppressWarnings("unchecked")
    public Class<T> getType() {
        return (Class<T>)type.getRawType();
    }

    public Type genericType() {
        return type.getType();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DataKey<?> key && name.equals(key.name) && type.equals(key.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, type);
    }

    @Override
    public String toString() {
        return name + ":" + type;
    }
}
