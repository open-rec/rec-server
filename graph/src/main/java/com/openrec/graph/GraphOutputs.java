package com.openrec.graph;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** One publication slot per producer per request. Only a winning completion may publish. */
final class GraphOutputs {
    private final GraphPlan plan;
    private final AtomicReferenceArray<Map<String, Object>> slots;

    GraphOutputs(GraphPlan plan) {
        this.plan = plan;
        slots = new AtomicReferenceArray<>(plan.size());
    }

    void publish(int producer, Map<String, Object> values) {
        slots.set(producer, values);
    }

    Object read(int consumer, String name) {
        if (consumer < 0)
            return lookup(name, null);
        GraphPlan.Bindings bindings = plan.bindings(consumer);
        Integer producer = bindings.sources().get(name);
        if (producer != null)
            return producer < 0 ? null : value(producer, name);
        // Legacy plug-ins can still request dynamic keys, but only from ancestors.
        return lookup(name, bindings.ancestors());
    }

    Object read(String nodeName, String name) {
        return value(plan.indexOf(nodeName), name);
    }

    private Object value(int producer, String name) {
        Map<String, Object> values = slots.get(producer);
        return values == null ? null : values.get(name);
    }

    private Object lookup(String name, int[] ancestors) {
        Object found = null;
        int count = ancestors == null ? slots.length() : ancestors.length;
        for (int i = 0; i < count; i++) {
            Object candidate = value(ancestors == null ? i : ancestors[i], name);
            if (candidate == null)
                continue;
            if (found != null)
                throw new IllegalStateException("ambiguous graph output: " + name);
            found = candidate;
        }
        return found;
    }
}
