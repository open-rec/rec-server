package com.openrec.ab;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.openrec.graph.GraphConfig;
import com.openrec.graph.GraphPlan;
import com.openrec.graph.trace.GraphTraceContext;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendationContext;
import com.openrec.util.TimeUtil;
import com.openrec.proto.biz.recommend.RecommendRes;
import com.openrec.service.rec.RecService;

/** Owns the independently deployable serving graphs and selects one for each request. */
@Service
public class AbExperimentService {

    public static final String DEFAULT_EXPERIMENT = "default";
    public static final String DEFAULT_ROUTE_PARAM = "ab";
    private static final Pattern EXPERIMENT_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");

    private final RecService recService;
    private volatile ConcurrentMap<String, Experiment> experiments = new ConcurrentHashMap<>();
    private volatile ConcurrentMap<String, Experiment> userExperiments = new ConcurrentHashMap<>();

    private record Snapshot(RoutingConfig routing, Map<String, Prepared> live, String generation) {
    }

    private volatile Snapshot active = new Snapshot(new RoutingConfig(), Map.of(), UUID.randomUUID().toString());
    private volatile ConcurrentMap<String, GraphPlan> warmed = new ConcurrentHashMap<>();

    // Publication compiles on a detached copy. No probe or database call holds the request monitor.
    private boolean staged;
    private volatile boolean synchronizedRuntime = true;
    private String sampleUser = "user_0";

    public boolean runtimeStale() {
        return !synchronizedRuntime;
    }

    void synchronizedRuntime(boolean value) {
        synchronizedRuntime = value;
    }

    private AbExperimentService(AbExperimentService source) {
        recService = source.recService;
        staged = true;
        copyFrom(source);
        experiments = new ConcurrentHashMap<>(source.experiments);
        userExperiments = new ConcurrentHashMap<>(source.userExperiments);
        warmed = new ConcurrentHashMap<>(source.warmed);
    }

    synchronized AbExperimentService fork() {
        return new AbExperimentService(this);
    }

    private void copyFrom(AbExperimentService source) {
        experiments = source.experiments;
        userExperiments = source.userExperiments;
        warmed = source.warmed;
        sampleUser = source.sampleUser;
        active = source.active;
    }

    synchronized void commit(AbExperimentService next) {
        for (String target : List.of("item", "user")) {
            GraphConfig graph = next.graph(target, DEFAULT_EXPERIMENT);
            if (graph != graph(target, DEFAULT_EXPERIMENT))
                recService.replaceGraphConfig(target, graph);
        }
        copyFrom(next);
    }

    record Publication(String target, String name, String graph, String version, String checksum, String loadedAt,
        boolean enabled) {
    }

    record RuntimeState(int schema, List<Publication> graphs, RoutingConfig routing, List<ExperimentPlan> plans,
        String generation, String sampleUser) {
    }

    synchronized RuntimeState exportState() {
        List<Publication> graphs = new java.util.ArrayList<>();
        for (String target : List.of("item", "user")) {
            experiments(target).forEach((name, v) -> graphs.add(new Publication(target, name,
                com.openrec.util.JsonUtil.objToJson(v.graph), v.version, v.checksum, v.loadedAt, v.enabled)));
        }
        return new RuntimeState(1, graphs, active.routing, active.live.values().stream().map(Prepared::plan).toList(),
            active.generation, sampleUser);
    }

    AbExperimentService restore(RuntimeState state) {
        if (state.schema != 1 || state.generation == null)
            throw new IllegalArgumentException("unsupported runtime snapshot");
        AbExperimentService candidate = fork();
        candidate.experiments = new ConcurrentHashMap<>();
        candidate.userExperiments = new ConcurrentHashMap<>();
        candidate.warmed = new ConcurrentHashMap<>();
        candidate.active = new Snapshot(new RoutingConfig(), Map.of(), UUID.randomUUID().toString());
        for (Publication v : state.graphs) {
            String name = validateName(v.name);
            Experiment previous = experiments(v.target).get(name);
            Experiment next;
            if (previous != null && v.graph.equals(com.openrec.util.JsonUtil.objToJson(previous.graph))) {
                next = new Experiment(previous.graph, previous.plan, v.version, v.checksum, v.loadedAt, v.enabled);
            } else {
                GraphConfig graph = com.openrec.graph.RecTemplate.parse(v.graph);
                next =
                    new Experiment(graph, recService.compileGraph(graph), v.version, v.checksum, v.loadedAt, v.enabled);
            }
            if (candidate.experiments(v.target).putIfAbsent(name, next) != null)
                throw new IllegalArgumentException("duplicate runtime");
        }
        for (String target : List.of("item", "user"))
            if (!candidate.required(candidate.experiments(target), DEFAULT_EXPERIMENT).enabled)
                throw new IllegalArgumentException("disabled default runtime");
        candidate.prepareRouting(state.routing);
        candidate.install(candidate.active.generation, state.plans, state.sampleUser);
        candidate.active = new Snapshot(candidate.active.routing, candidate.active.live, state.generation);
        return candidate;
    }

    private void replaceRouting(RoutingConfig config) {
        active = new Snapshot(config, active.live, UUID.randomUUID().toString());
    }

    @Autowired
    public AbExperimentService(RecService recService) {
        this.recService = recService;
        experiments.put(DEFAULT_EXPERIMENT,
            new Experiment(recService.getGraphConfig(), recService.compileGraph(recService.getGraphConfig()),
                "classpath-default", null, Instant.now().toString(), true));
        GraphConfig userGraph = recService.getGraphConfig(RecommendReq.TARGET_USER);
        userExperiments.put(DEFAULT_EXPERIMENT, new Experiment(userGraph, recService.compileGraph(userGraph),
            "classpath-default", null, Instant.now().toString(), true));
    }

    public <T> RecommendRes<T> execute(RecommendReq request) {
        return execute(request, null);
    }

    public <T> RecommendRes<T> execute(RecommendReq request, String requestId) {
        return execute(request, requestId, graph -> {
        });
    }

    public <T> RecommendRes<T> execute(RecommendReq request, String requestId,
        java.util.function.Consumer<GraphConfig> admission) {
        ServingDecision decision = decide(request, requestId);
        admission.accept(decision.graph());
        return executeSelected(request, decision);
    }

    public void validate(GraphConfig graph) {
        recService.compileGraph(graph);
    }

    private record Prepared(ExperimentPlan plan, Experiment a, Experiment b) {
        Experiment selected(String group) {
            return "A".equals(group) ? a : b;
        }
    }

    public synchronized Map<String, Object> catalog() {
        return Map.of("generation", active.generation, "plans",
            active.live.values().stream().map(Prepared::plan).toList());
    }

    private void checkMutable(String target, String name) {
        if (RecommendReq.TARGET_ITEM.equals(target) && active.live.values().stream().map(Prepared::plan)
            .anyMatch(p -> p.a().runtime().equals(name) || p.b().runtime().equals(name)))
            throw new IllegalArgumentException("pause experiments referencing runtime " + name + " first");
    }

    private Experiment pin(ExperimentPlan.Arm arm) {
        Experiment value = required(arm.runtime());
        if (!value.enabled || !arm.version().equals(value.version) || !arm.checksum().equals(value.checksum))
            throw new IllegalArgumentException("runtime disabled or publication changed: " + arm.runtime());
        return value;
    }

    /** Probing can be slow. Keep the old immutable snapshot serving throughout and recheck the pins before swapping. */
    public Map<String, Object> install(String expected, List<ExperimentPlan> plans, String sampleUser) {
        if (plans == null || plans.size() > 64)
            throw new IllegalArgumentException("invalid plan list");
        Snapshot before = active;
        if (!before.generation.equals(expected))
            throw new IllegalArgumentException("stale experiment snapshot");
        Map<String, Prepared> previous = before.live;
        Map<String, Prepared> next = new LinkedHashMap<>();
        for (ExperimentPlan p : plans) {
            if (p == null || next.containsKey(p.ab_id()) || next.values().stream().anyMatch(v -> v.plan.overlaps(p)))
                throw new IllegalArgumentException("duplicate or overlapping experiments");
            Prepared value = new Prepared(p, pin(p.a()), pin(p.b()));
            Prepared old = previous.get(p.ab_id());
            if (old != null && old.plan.revision() == p.revision() && !p.sameAllocation(old.plan))
                throw new IllegalArgumentException("allocation changes require a new revision");
            if (old == null || !p.sameAllocation(old.plan) || old.a != value.a || old.b != value.b) {
                if (StringUtils.isBlank(sampleUser))
                    throw new IllegalArgumentException("a representative user is required");
                RecommendReq sample = new RecommendReq();
                sample.setUserId(sampleUser);
                sample.setScene(p.scene());
                sample.setSize(10);
                sample.setType("click");
                sample.setParams(new LinkedHashMap<>(Map.of("targetType", "item", "placement", p.placement())));
                if (!p.attribute().isEmpty())
                    sample.getParams().put(p.attribute(), p.value());
                for (Experiment candidate : value.a == value.b ? List.of(value.a) : List.of(value.a, value.b)) {
                    recService.probe(sample, candidate.plan, "ab-prepare-" + p.ab_id(), 10000, 2000);
                    recService.probe(sample, candidate.plan, "ab-verify-" + p.ab_id(), 0, 0);
                }
            }
            next.put(p.ab_id(), value);
        }
        synchronized (this) {
            if (!active.generation.equals(expected))
                throw new IllegalArgumentException("experiment snapshot changed, refresh before publishing");
            for (Prepared value : next.values()) {
                if (pin(value.plan.a()) != value.a || pin(value.plan.b()) != value.b
                    || active.routing.getParam().equals(value.plan.attribute()))
                    throw new IllegalArgumentException("runtime changed or routing parameter conflicts with audience");
            }
            if (StringUtils.isNotBlank(sampleUser))
                this.sampleUser = sampleUser;
            active = new Snapshot(active.routing, Map.copyOf(next), UUID.randomUUID().toString());
            return catalog();
        }
    }

    public ServingDecision decide(RecommendReq request, String requestId) {
        return decide(request, requestId, null, 0, null);
    }

    /** Only the authenticated demo endpoint supplies a forced experiment or group. */
    public synchronized ServingDecision decide(RecommendReq req, String requestId, String previewId, int revision,
        String group) {
        String target = req.getTargetType();
        Map<String, Object> params = req.getParams() == null ? Map.of() : req.getParams();
        Snapshot captured = active;
        RoutingConfig config = captured.routing;
        boolean item = RecommendReq.TARGET_ITEM.equals(target);
        if (params.containsKey("ab_id") || params.containsKey("group_id"))
            throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "experiment selection requires the demo endpoint");
        boolean explicit = params.containsKey(config.getParam()) || params.containsKey("ab");
        String name = null;
        String source = explicit ? "manual" : "default";
        Map<String, Prepared> snapshot = captured.live;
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
        Experiment runtime;
        RecommendationContext context = new RecommendationContext();
        if (match != null) {
            runtime = match.selected(group);
            name = ("A".equals(group) ? match.plan.a() : match.plan.b()).runtime();
            context.setAb_id(match.plan.ab_id());
            context.setRevision(match.plan.revision());
            context.setGroup_id(group);
        } else {
            Map<String, Experiment> available = experiments(target);
            name = route(req, config, available);
            runtime = available.get(name);
            if (runtime == null || !runtime.enabled) {
                name = DEFAULT_EXPERIMENT;
                runtime = required(available, name);
            }
        }
        GraphTraceContext trace = GraphTraceContext.create(requestId, target, req.getScene(), name, runtime.version);
        context.setTraceId(trace.getTraceId());
        context.setRequestId(trace.getRequestId());
        context.setTargetType(target);
        context.setScene(req.getScene());
        context.setPlacement(params.get("placement") instanceof String p ? p : null);
        context.setSource(source);
        context.setRuntime(name);
        context.setGraphVersion(runtime.version);
        context.setChecksum(runtime.checksum);
        boolean verified = match != null || item && warmed.get(name) == runtime.plan;
        return new ServingDecision(runtime.graph, runtime.plan, trace, context, verified);
    }

    public <T> RecommendRes<T> executeSelected(RecommendReq request, ServingDecision decision) {
        return recService.executeSelected(request, decision);
    }

    public synchronized String resolve(RecommendReq request) {
        return route(request, active.routing, experiments(request == null ? "item" : request.getTargetType()));
    }

    private String route(RecommendReq request, RoutingConfig config, Map<String, Experiment> available) {
        Map<String, Object> params = request == null || request.getParams() == null ? Map.of() : request.getParams();
        boolean manual = available == experiments && params.containsKey(config.getParam());
        Object routeValue = params.get(manual ? config.getParam() : DEFAULT_ROUTE_PARAM);
        String value = routeValue == null ? "" : String.valueOf(routeValue).trim();
        String name = manual ? config.getRoutes().getOrDefault(value, value) : value;
        if (enabled(available, name))
            return name;
        String fallback = available == experiments ? config.getDefaultExperiment() : DEFAULT_EXPERIMENT;
        return enabled(available, fallback) ? fallback : DEFAULT_EXPERIMENT;
    }

    private boolean enabled(Map<String, Experiment> available, String name) {
        Experiment item = available.get(name);
        return item != null && item.enabled;
    }

    public GraphPlan plan(String target, String name) {
        return required(experiments(target), name).plan;
    }

    public GraphConfig graph(String experiment) {
        return graph(RecommendReq.TARGET_ITEM, experiment);
    }

    public GraphConfig graph(String targetType, String experiment) {
        ConcurrentMap<String, Experiment> values = experiments(targetType);
        Experiment item = values.get(normalize(experiment));
        return item == null ? required(values, DEFAULT_EXPERIMENT).graph : item.graph;
    }

    public void activate(String experiment, GraphConfig graph, String version, String checksum) {
        activate(RecommendReq.TARGET_ITEM, experiment, graph, version, checksum);
    }

    public synchronized void activate(String targetType, String experiment, GraphConfig graph, String version,
        String checksum) {
        String name = normalize(experiment);
        checkMutable(targetType, name);
        GraphPlan plan = recService.compileGraph(graph);
        ConcurrentMap<String, Experiment> values = experiments(targetType);
        Experiment previous = values.get(name);
        boolean enabled = DEFAULT_EXPERIMENT.equals(name) || previous != null && previous.enabled;
        if (values == experiments)
            warmed.remove(name);
        values.put(name, new Experiment(graph, plan, version, checksum, Instant.now().toString(), enabled));
        if (!staged && DEFAULT_EXPERIMENT.equals(name))
            recService.replaceGraphConfig(targetType, graph);
    }

    public synchronized Map<String, Object> create(String requestedName) {
        String name = validateName(requestedName);
        if (DEFAULT_EXPERIMENT.equals(name))
            throw new IllegalArgumentException("default experiment already exists");
        Experiment source = required(DEFAULT_EXPERIMENT);
        Experiment created =
            new Experiment(source.graph, source.plan, "draft", source.checksum, Instant.now().toString(), false);
        if (experiments.putIfAbsent(name, created) != null) {
            throw new IllegalArgumentException("experiment already exists: " + name);
        }
        return status(name);
    }

    public synchronized Map<String, Object> setEnabled(String experiment, boolean enabled) {
        String name = validateName(experiment);
        if (DEFAULT_EXPERIMENT.equals(name) && !enabled) {
            throw new IllegalArgumentException("default experiment cannot be disabled");
        }
        if (!enabled) {
            checkMutable("item", name);
            resetFallback(name);
        }
        experiments.compute(name, (key, item) -> {
            if (item == null)
                throw new IllegalArgumentException("experiment does not exist: " + name);
            if (enabled && "draft".equals(item.version)) {
                throw new IllegalArgumentException("experiment graph must be published before enabling: " + name);
            }
            return item.withEnabled(enabled);
        });
        return status(name);
    }

    public synchronized Map<String, Object> delete(String experiment) {
        String name = validateName(experiment);
        if (DEFAULT_EXPERIMENT.equals(name))
            throw new IllegalArgumentException("default experiment cannot be deleted");
        checkMutable("item", name);
        warmed.remove(name);
        resetFallback(name);
        if (experiments.remove(name) == null)
            throw new IllegalArgumentException("experiment does not exist: " + name);
        RoutingConfig current = active.routing;
        Map<String, String> routes = new LinkedHashMap<>();
        current.getRoutes().forEach((value, target) -> {
            if (!name.equals(target))
                routes.put(value, target);
        });
        replaceRouting(new RoutingConfig(current.getParam(), current.getDefaultExperiment(), routes));
        return status();
    }

    public Map<String, Object> status(String experiment) {
        return status(RecommendReq.TARGET_ITEM, experiment);
    }

    public synchronized Map<String, Object> status(String targetType, String experiment) {
        String name = normalize(experiment);
        ConcurrentMap<String, Experiment> values = experiments(targetType);
        Experiment item = values.get(name);
        if (item == null)
            item = required(values, DEFAULT_EXPERIMENT);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("experiment", name);
        result.put("version", item.version);
        result.put("checksum", item.checksum);
        result.put("loadedAt", item.loadedAt);
        result.put("enabled", item.enabled);
        result.put("graph", item.graph);
        return result;
    }

    public Map<String, Object> status() {
        return overview(RecommendReq.TARGET_ITEM);
    }

    public synchronized Map<String, Object> overview(String targetType) {
        Map<String, Object> result = status(targetType, DEFAULT_EXPERIMENT);
        Map<String, Object> all = new LinkedHashMap<>();
        experiments(targetType).keySet().stream().sorted().forEach(name -> all.put(name, status(targetType, name)));
        result.put("experiments", all);
        result.put("routing", routing());
        return result;
    }

    public Map<String, Object> routing() {
        RoutingConfig value = active.routing;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("param", value.getParam());
        result.put("defaultExperiment", value.getDefaultExperiment());
        result.put("routes", value.getRoutes());
        return result;
    }

    /** Verify custom routes before publishing a new fallback. Keep ordinary requests on their old snapshot. */
    public Map<String, Object> prepareRouting(RoutingConfig requested) {
        if (requested == null)
            throw new IllegalArgumentException("routing config is required");
        Snapshot before = active;
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        names.add(normalize(requested.getDefaultExperiment()));
        if (requested.getRoutes() != null)
            names.addAll(requested.getRoutes().values());
        names.remove(DEFAULT_EXPERIMENT);
        Map<String, Experiment> targets = new LinkedHashMap<>();
        for (String name : names) {
            Experiment target = required(name);
            if (!target.enabled)
                throw new IllegalArgumentException("disabled runtime: " + name);
            RecommendReq sample = new RecommendReq();
            sample.setUserId(requested.sampleUser);
            sample.setScene(requested.sampleScene);
            sample.setSize(10);
            sample.setType("click");
            sample.setParams(new LinkedHashMap<>(Map.of("targetType", "item")));
            recService.probe(sample, target.plan, "route-prepare", 10000, 2000);
            recService.probe(sample, target.plan, "route-verify", 0, 0);
            targets.put(name, target);
        }
        synchronized (this) {
            if (before != active
                || targets.entrySet().stream().anyMatch(e -> e.getValue() != experiments.get(e.getKey())))
                throw new IllegalArgumentException("routing changed during preparation");
            targets.forEach((name, target) -> warmed.put(name, target.plan));
            return configureRouting(requested);
        }
    }

    public synchronized Map<String, Object> configureRouting(RoutingConfig requested) {
        if (requested == null)
            throw new IllegalArgumentException("routing config is required");
        String param = StringUtils.defaultIfBlank(requested.getParam(), DEFAULT_ROUTE_PARAM).trim();
        if (!param.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"))
            throw new IllegalArgumentException("invalid route parameter");
        if (List.of("placement", "targetType", "group_id", "ab_id").contains(param)
            || active.live.values().stream().anyMatch(v -> param.equals(v.plan.attribute())))
            throw new IllegalArgumentException("parameter is reserved or used in an audience");
        String fallback = normalize(requested.getDefaultExperiment());
        if (!isRoutable(fallback)) {
            throw new IllegalArgumentException("default experiment does not exist: " + fallback);
        }
        Map<String, String> routes = new LinkedHashMap<>();
        if (requested.getRoutes() != null) {
            requested.getRoutes().forEach((value, experiment) -> {
                if (StringUtils.isBlank(value) || !experiments.containsKey(experiment)) {
                    throw new IllegalArgumentException("route references an unknown experiment: " + experiment);
                }
                routes.put(value.trim(), experiment);
            });
        }
        RoutingConfig prepared = new RoutingConfig(param, fallback, routes);
        prepared.sampleUser = requested.sampleUser;
        prepared.sampleScene = requested.sampleScene;
        replaceRouting(prepared);
        return routing();
    }

    private void resetFallback(String name) {
        RoutingConfig current = active.routing;
        if (name.equals(current.getDefaultExperiment()))
            replaceRouting(new RoutingConfig(current.getParam(), DEFAULT_EXPERIMENT, current.getRoutes()));
    }

    private boolean isRoutable(String experiment) {
        if (experiment == null)
            return false;
        Experiment item = experiments.get(experiment);
        return item != null && item.enabled;
    }

    private Experiment required(String experiment) {
        return required(experiments, experiment);
    }

    private Experiment required(Map<String, Experiment> values, String experiment) {
        Experiment item = values.get(normalize(experiment));
        if (item == null)
            throw new IllegalArgumentException("experiment does not exist: " + experiment);
        return item;
    }

    private ConcurrentMap<String, Experiment> experiments(String targetType) {
        if (RecommendReq.TARGET_USER.equals(targetType))
            return userExperiments;
        if (!RecommendReq.TARGET_ITEM.equals(targetType))
            throw new IllegalArgumentException("unknown target");
        return experiments;
    }

    private static String normalize(String experiment) {
        return StringUtils.defaultIfBlank(experiment, DEFAULT_EXPERIMENT).trim();
    }

    private static String validateName(String experiment) {
        String name = normalize(experiment);
        if (!EXPERIMENT_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("invalid experiment name: " + name);
        }
        return name;
    }

    private static final class Experiment {
        private final GraphConfig graph;
        private final GraphPlan plan;
        private final String version;
        private final String checksum;
        private final String loadedAt;
        private final boolean enabled;

        private Experiment(GraphConfig graph, GraphPlan plan, String version, String checksum, String loadedAt,
            boolean enabled) {
            this.graph = graph;
            this.plan = plan;
            this.version = version;
            this.checksum = checksum;
            this.loadedAt = loadedAt;
            this.enabled = enabled;
        }

        private Experiment withEnabled(boolean value) {
            return new Experiment(graph, plan, version, checksum, loadedAt, value);
        }
    }

    public static class RoutingConfig {
        private String param = DEFAULT_ROUTE_PARAM;
        private String sampleUser = "user_0";
        private String sampleScene = "scene_0";

        public void setSampleUser(String sampleUser) {
            this.sampleUser = sampleUser;
        }

        public void setSampleScene(String sampleScene) {
            this.sampleScene = sampleScene;
        }

        private String defaultExperiment = DEFAULT_EXPERIMENT;
        private Map<String, String> routes = Collections.emptyMap();

        public RoutingConfig() {}

        private RoutingConfig(String param, String defaultExperiment, Map<String, String> routes) {
            this.param = param;
            this.defaultExperiment = defaultExperiment;
            this.routes = Collections.unmodifiableMap(new LinkedHashMap<>(routes));
        }

        public String getParam() {
            return param;
        }

        public void setParam(String param) {
            this.param = param;
        }

        public String getDefaultExperiment() {
            return defaultExperiment;
        }

        public void setDefaultExperiment(String defaultExperiment) {
            this.defaultExperiment = defaultExperiment;
        }

        public Map<String, String> getRoutes() {
            return routes;
        }

        public void setRoutes(Map<String, String> routes) {
            this.routes = routes;
        }
    }
}
