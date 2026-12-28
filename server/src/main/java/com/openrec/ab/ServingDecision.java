package com.openrec.ab;

import com.openrec.graph.GraphConfig;
import com.openrec.graph.GraphPlan;
import com.openrec.graph.trace.GraphTraceContext;
import com.openrec.proto.biz.recommend.RecommendationContext;

/** Captured once, before admission. No routing lookup is necessary on the worker thread. */
public record ServingDecision(GraphConfig graph, GraphPlan plan, GraphTraceContext trace, RecommendationContext context,
    boolean prepared) {
    public boolean measured() {
        return "experiment".equals(context.getSource());
    }
}
