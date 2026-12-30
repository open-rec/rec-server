package com.openrec.ab;

import static com.openrec.ab.AbExperimentService.DEFAULT_EXPERIMENT;
import static com.openrec.ab.AbExperimentService.DEFAULT_ROUTE_PARAM;

import java.util.Map;

import org.apache.commons.lang3.StringUtils;

import com.openrec.ab.AbExperimentService.RoutingConfig;
import com.openrec.ab.RuntimeRegistry.Deployment;
import com.openrec.graph.trace.GraphTraceContext;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendationContext;
import com.openrec.util.TimeUtil;

/** Pure routing against the publication captured by AbExperimentService. */
final class ExperimentRouter {
    private ExperimentRouter() {}

    record Prepared(ExperimentPlan plan, Deployment a, Deployment b) {
        Deployment selected(String group) {
            return "A".equals(group) ? a : b;
        }
    }

    /** Only the authenticated demo endpoint supplies a forced experiment or group. */
    static ServingDecision decide(RecommendReq req, String requestId, String previewId, int revision, String group,
        RoutingConfig config, Map<String, Prepared> snapshot, RuntimeRegistry registry) {
        String target = req.getTargetType();
        Map<String, Object> params = req.getParams() == null ? Map.of() : req.getParams();
        boolean item = RecommendReq.TARGET_ITEM.equals(target);
        if (params.containsKey("ab_id") || params.containsKey("group_id"))
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "experiment selection requires the demo endpoint");
        boolean explicit = params.containsKey(config.getParam()) || params.containsKey("ab");
        String name = null;
        String source = explicit ? "manual" : "default";
        Prepared match = null;
        if (previewId != null) {
            match = snapshot.get(previewId);
            if (explicit || !item || match == null || match.plan.promoted() || match.plan.revision() != revision
                || !match.plan.scene().equals(req.getScene()) || !match.plan.placement().equals(params.get("placement"))
                || StringUtils.isBlank(req.getUserId()) || (group != null && !"A".equals(group) && !"B".equals(group)))
                throw new IllegalArgumentException("experiment or group unavailable, refresh the list");
            if (group == null)
                group = match.plan.group(req.getUserId(), true);
            source = "preview";
        } else if (item && !explicit && !req.isDebug() && TimeUtil.replayEpochSeconds() == 0) {
            for (Prepared current : snapshot.values()) {
                if (current.plan.eligible(req)) {
                    group = current.plan.group(req.getUserId(), false);
                    source = group == null ? "outside" : current.plan.promoted() ? "promoted" : "experiment";
                    if (group != null)
                        match = current;
                    break;
                }
            }
        }
        Deployment runtime;
        RecommendationContext context = new RecommendationContext();
        if (match != null) {
            runtime = match.selected(group);
            name = ("A".equals(group) ? match.plan.a() : match.plan.b()).runtime();
            context.setAb_id(match.plan.ab_id());
            context.setRevision(match.plan.revision());
            context.setGroup_id(group);
        } else {
            name = route(req, config, registry);
            runtime = registry.require(target, name);
        }
        GraphTraceContext trace = GraphTraceContext.create(requestId, target, req.getScene(), name, runtime.version());
        context.setTraceId(trace.getTraceId());
        context.setRequestId(trace.getRequestId());
        context.setTargetType(target);
        context.setScene(req.getScene());
        context.setPlacement(params.get("placement") instanceof String p ? p : null);
        context.setSource(source);
        context.setRuntime(name);
        context.setGraphVersion(runtime.version());
        context.setChecksum(runtime.checksum());
        boolean verified = match != null || item && registry.isWarmed(name, runtime.plan());
        return new ServingDecision(runtime.graph(), runtime.plan(), trace, context, verified);
    }

    static String route(RecommendReq request, RoutingConfig config, RuntimeRegistry registry) {
        String target = request == null ? RecommendReq.TARGET_ITEM : request.getTargetType();
        boolean item = RecommendReq.TARGET_ITEM.equals(target);
        Map<String, Object> params = request == null || request.getParams() == null ? Map.of() : request.getParams();
        boolean manual = item && params.containsKey(config.getParam());
        Object routeValue = params.get(manual ? config.getParam() : DEFAULT_ROUTE_PARAM);
        String value = routeValue == null ? "" : String.valueOf(routeValue).trim();
        String name = manual ? config.getRoutes().getOrDefault(value, value) : value;
        if (registry.enabled(target, name))
            return name;
        String fallback = item ? config.getDefaultExperiment() : DEFAULT_EXPERIMENT;
        return registry.enabled(target, fallback) ? fallback : DEFAULT_EXPERIMENT;
    }
}
