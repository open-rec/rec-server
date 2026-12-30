package com.openrec.ab;

import static com.openrec.ab.RuntimeRegistry.normalize;
import static com.openrec.ab.RuntimeRegistry.validateName;
import static com.openrec.proto.biz.recommend.RecommendReq.TARGET_ITEM;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.openrec.ab.ExperimentRouter.Prepared;
import com.openrec.ab.RuntimeRegistry.Deployment;
import com.openrec.graph.GraphConfig;
import com.openrec.graph.GraphPlan;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendRes;
import com.openrec.service.rec.RecService;

/** Coordinates runtime publication and experiment lifecycle. Readers capture one decision under the same lock. */
@Service
public class AbExperimentService {

    public static final String DEFAULT_EXPERIMENT = "default";
    public static final String DEFAULT_ROUTE_PARAM = "ab";

    private final RecService recService;
    private volatile RuntimeRegistry registry;

    private record Snapshot(RoutingConfig routing, Map<String, Prepared> live, String generation) {
    }

    private volatile Snapshot active = new Snapshot(new RoutingConfig(), Map.of(), UUID.randomUUID().toString());

    // Publication compiles on a detached copy. No probe or database call holds the request monitor.
    private boolean staged;

    private enum RuntimeStatus {
        READY, PENDING, LOCAL_DEFAULTS
    }

    private volatile RuntimeStatus runtimeStatus = RuntimeStatus.READY;
    private String sampleUser = "user_0";

    public boolean runtimeStale() {
        return runtimeStatus == RuntimeStatus.PENDING;
    }

    public boolean runtimeSynchronized() {
        return runtimeStatus == RuntimeStatus.READY;
    }

    boolean usingDefaults() {
        return runtimeStatus == RuntimeStatus.LOCAL_DEFAULTS;
    }

    void useLocalDefaults() {
        runtimeStatus = RuntimeStatus.LOCAL_DEFAULTS;
    }

    void synchronizedRuntime(boolean value) {
        runtimeStatus = value ? RuntimeStatus.READY : RuntimeStatus.PENDING;
    }

    private AbExperimentService(AbExperimentService source) {
        recService = source.recService;
        staged = true;
        registry = source.registry.fork();
        sampleUser = source.sampleUser;
        active = source.active;
    }

    synchronized AbExperimentService fork() {
        return new AbExperimentService(this);
    }

    synchronized void commit(AbExperimentService next) {
        for (String target : List.of("item", "user")) {
            GraphPlan plan = next.plan(target, DEFAULT_EXPERIMENT);
            if (plan != plan(target, DEFAULT_EXPERIMENT))
                recService.replaceGraphPlan(target, plan);
        }
        registry = next.registry;
        sampleUser = next.sampleUser;
        active = next.active;
    }

    record Publication(String target, String name, String graph, String version, String checksum, String loadedAt,
        boolean enabled) {
    }

    record RuntimeState(int schema, List<Publication> graphs, RoutingConfig routing, List<ExperimentPlan> plans,
        String generation, String sampleUser) {
    }

    synchronized RuntimeState exportState() {
        return new RuntimeState(1, registry.publications(), active.routing,
            active.live.values().stream().map(Prepared::plan).toList(), active.generation, sampleUser);
    }

    AbExperimentService restore(RuntimeState state) {
        if (state.schema != 1 || state.generation == null)
            throw new IllegalArgumentException("unsupported runtime snapshot");
        AbExperimentService candidate = fork();
        candidate.registry = registry.restore(state.graphs, recService);
        candidate.active = new Snapshot(new RoutingConfig(), Map.of(), UUID.randomUUID().toString());
        candidate.configureRouting(state.routing);
        candidate.prepareChangedRoutes();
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
        registry = new RuntimeRegistry(recService);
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

    public synchronized Map<String, Object> catalog() {
        return Map.of("generation", active.generation, "plans",
            active.live.values().stream().map(Prepared::plan).toList());
    }

    private void checkMutable(String target, String name) {
        if (RecommendReq.TARGET_ITEM.equals(target) && active.live.values().stream().map(Prepared::plan)
            .anyMatch(p -> p.a().runtime().equals(name) || p.b().runtime().equals(name)))
            throw new IllegalArgumentException("pause experiments referencing runtime " + name + " first");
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
            if (p == null || next.containsKey(p.ab_id()) || next.values().stream().anyMatch(v -> v.plan().overlaps(p)))
                throw new IllegalArgumentException("duplicate or overlapping experiments");
            Prepared value = new Prepared(p, registry.pin(p.a()), registry.pin(p.b()));
            Prepared old = previous.get(p.ab_id());
            if (old != null && old.plan().revision() == p.revision() && !p.sameAllocation(old.plan()))
                throw new IllegalArgumentException("allocation changes require a new revision");
            if (old == null || !p.sameAllocation(old.plan()) || old.a() != value.a() || old.b() != value.b()) {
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
                for (Deployment candidate : value.a() == value.b() ? List.of(value.a())
                    : List.of(value.a(), value.b())) {
                    recService.probe(sample, candidate.plan(), "ab-prepare-" + p.ab_id(), 10000, 2000);
                    recService.probe(sample, candidate.plan(), "ab-verify-" + p.ab_id(), 0, 0);
                }
            }
            next.put(p.ab_id(), value);
        }
        synchronized (this) {
            if (!active.generation.equals(expected))
                throw new IllegalArgumentException("experiment snapshot changed, refresh before publishing");
            for (Prepared value : next.values()) {
                if (registry.pin(value.plan().a()) != value.a() || registry.pin(value.plan().b()) != value.b()
                    || active.routing.getParam().equals(value.plan().attribute()))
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

    public synchronized ServingDecision decide(RecommendReq req, String requestId, String previewId, int revision,
        String group) {
        Snapshot captured = active;
        return ExperimentRouter.decide(req, requestId, previewId, revision, group, captured.routing, captured.live,
            registry);
    }

    public <T> RecommendRes<T> executeSelected(RecommendReq request, ServingDecision decision) {
        return recService.executeSelected(request, decision);
    }

    public synchronized String resolve(RecommendReq request) {
        return ExperimentRouter.route(request, active.routing, registry);
    }

    public GraphPlan plan(String target, String name) {
        return registry.require(target, name).plan();
    }

    public GraphConfig graph(String experiment) {
        return graph(RecommendReq.TARGET_ITEM, experiment);
    }

    public GraphConfig graph(String targetType, String experiment) {
        return registry.lookup(targetType, experiment).graph();
    }

    public void activate(String experiment, GraphConfig graph, String version, String checksum) {
        activate(RecommendReq.TARGET_ITEM, experiment, graph, version, checksum);
    }

    public synchronized void activate(String targetType, String experiment, GraphConfig graph, String version,
        String checksum) {
        String name = validateName(experiment);
        checkMutable(targetType, name);
        GraphPlan plan = recService.compileGraph(graph);
        registry.publish(targetType, name, plan, version, checksum);
        if (!staged && DEFAULT_EXPERIMENT.equals(name))
            recService.replaceGraphPlan(targetType, plan);
    }

    public synchronized Map<String, Object> create(String requestedName) {
        String name = validateName(requestedName);
        registry.create(name);
        return status(name);
    }

    public synchronized Map<String, Object> setEnabled(String experiment, boolean enabled) {
        String name = validateName(experiment);
        if (!enabled)
            checkMutable(TARGET_ITEM, name);
        registry.setEnabled(name, enabled);
        if (!enabled)
            resetFallback(name);
        return status(name);
    }

    public synchronized Map<String, Object> delete(String experiment) {
        String name = validateName(experiment);
        checkMutable(TARGET_ITEM, name);
        registry.delete(name);
        resetFallback(name);
        RoutingConfig current = active.routing;
        Map<String, String> routes = new LinkedHashMap<>();
        current.getRoutes().forEach((value, target) -> {
            if (!name.equals(target))
                routes.put(value, target);
        });
        replaceRouting(current.copy(current.getParam(), current.getDefaultExperiment(), routes));
        return status();
    }

    public Map<String, Object> status(String experiment) {
        return status(RecommendReq.TARGET_ITEM, experiment);
    }

    public synchronized Map<String, Object> status(String targetType, String experiment) {
        return registry.status(targetType, experiment);
    }

    public Map<String, Object> status() {
        return overview(RecommendReq.TARGET_ITEM);
    }

    public synchronized Map<String, Object> overview(String targetType) {
        Map<String, Object> result = status(targetType, DEFAULT_EXPERIMENT);
        Map<String, Object> all = new LinkedHashMap<>();
        registry.names(targetType).stream().sorted().forEach(name -> all.put(name, status(targetType, name)));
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
        var targets = probeRoutes(requested, false);
        synchronized (this) {
            if (before != active)
                throw new IllegalArgumentException("routing changed during preparation");
            registry.verifyCurrent(targets);
            Map<String, Object> routing = configureRouting(requested);
            registry.markWarmed(targets);
            return routing;
        }
    }

    /** On a staged update or restore, probe only live routes whose plan is not already warm. */
    void prepareChangedRoutes() {
        registry.markWarmed(probeRoutes(active.routing, true));
    }

    private Map<String, Deployment> probeRoutes(RoutingConfig requested, boolean changedOnly) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        names.add(normalize(requested.getDefaultExperiment()));
        if (requested.getRoutes() != null)
            names.addAll(requested.getRoutes().values());
        names.remove(DEFAULT_EXPERIMENT);
        Map<String, Deployment> targets = new LinkedHashMap<>();
        for (String name : names) {
            Deployment target = registry.require(TARGET_ITEM, name);
            if (changedOnly && (!target.enabled() || registry.isWarmed(name, target.plan())))
                continue;
            if (!target.enabled())
                throw new IllegalArgumentException("disabled runtime: " + name);
            RecommendReq sample = new RecommendReq();
            sample.setUserId(requested.sampleUser);
            sample.setScene(requested.sampleScene);
            sample.setSize(10);
            sample.setType("click");
            sample.setParams(new LinkedHashMap<>(Map.of("targetType", "item")));
            recService.probe(sample, target.plan(), "route-prepare", 10000, 2000);
            recService.probe(sample, target.plan(), "route-verify", 0, 0);
            targets.put(name, target);
        }
        return targets;
    }

    public synchronized Map<String, Object> configureRouting(RoutingConfig requested) {
        if (requested == null)
            throw new IllegalArgumentException("routing config is required");
        String param = StringUtils.defaultIfBlank(requested.getParam(), DEFAULT_ROUTE_PARAM).trim();
        if (!param.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"))
            throw new IllegalArgumentException("invalid route parameter");
        if (List.of("placement", "targetType", "group_id", "ab_id").contains(param)
            || active.live.values().stream().anyMatch(v -> param.equals(v.plan().attribute())))
            throw new IllegalArgumentException("parameter is reserved or used in an audience");
        String fallback = normalize(requested.getDefaultExperiment());
        if (!registry.enabled(TARGET_ITEM, fallback)) {
            throw new IllegalArgumentException("default experiment does not exist: " + fallback);
        }
        Map<String, String> routes = new LinkedHashMap<>();
        if (requested.getRoutes() != null) {
            var available = registry.names(TARGET_ITEM);
            requested.getRoutes().forEach((value, experiment) -> {
                if (StringUtils.isBlank(value) || experiment == null || !available.contains(experiment)) {
                    throw new IllegalArgumentException("route references an unknown experiment: " + experiment);
                }
                routes.put(value.trim(), experiment);
            });
        }
        replaceRouting(requested.copy(param, fallback, routes));
        return routing();
    }

    private void resetFallback(String name) {
        RoutingConfig current = active.routing;
        if (name.equals(current.getDefaultExperiment()))
            replaceRouting(current.copy(current.getParam(), DEFAULT_EXPERIMENT, current.getRoutes()));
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

        private RoutingConfig copy(String param, String fallback, Map<String, String> routes) {
            RoutingConfig next = new RoutingConfig(param, fallback, routes);
            next.sampleUser = sampleUser;
            next.sampleScene = sampleScene;
            return next;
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
