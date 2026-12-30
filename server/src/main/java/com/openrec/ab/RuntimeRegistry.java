package com.openrec.ab;

import static com.openrec.ab.AbExperimentService.DEFAULT_EXPERIMENT;
import static com.openrec.proto.biz.recommend.RecommendReq.TARGET_ITEM;
import static com.openrec.proto.biz.recommend.RecommendReq.TARGET_USER;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.openrec.ab.AbExperimentService.Publication;
import com.openrec.graph.GraphConfig;
import com.openrec.graph.GraphPlan;
import com.openrec.graph.RecTemplate;
import com.openrec.service.rec.RecService;
import com.openrec.util.JsonUtil;

/** Published plans and their warmup state. A staged publication owns a separate registry. */
final class RuntimeRegistry {
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private final Map<String, Deployment> items = new ConcurrentHashMap<>();
    private final Map<String, Deployment> users = new ConcurrentHashMap<>();
    private final Map<String, GraphPlan> warmed = new ConcurrentHashMap<>();

    record Deployment(GraphPlan plan, String version, String checksum, String loadedAt, boolean enabled) {
        GraphConfig graph() {
            return plan.getConfig();
        }
    }

    private RuntimeRegistry() {}

    RuntimeRegistry(RecService service) {
        for (String target : List.of(TARGET_ITEM, TARGET_USER))
            publish(target, DEFAULT_EXPERIMENT, service.getGraphPlan(target), "classpath-default", null);
    }

    RuntimeRegistry fork() {
        RuntimeRegistry copy = new RuntimeRegistry();
        copy.items.putAll(items);
        copy.users.putAll(users);
        copy.warmed.putAll(warmed);
        return copy;
    }

    List<Publication> publications() {
        List<Publication> result = new ArrayList<>();
        for (String target : List.of(TARGET_ITEM, TARGET_USER)) {
            entries(target).forEach((name, v) -> result.add(new Publication(target, name, JsonUtil.objToJson(v.graph()),
                v.version, v.checksum, v.loadedAt, v.enabled)));
        }
        return result;
    }

    RuntimeRegistry restore(List<Publication> publications, RecService service) {
        RuntimeRegistry restored = new RuntimeRegistry();
        for (Publication v : publications) {
            String name = validateName(v.name());
            Deployment previous = entries(v.target()).get(name);
            GraphPlan plan = previous != null && v.graph().equals(JsonUtil.objToJson(previous.graph())) ? previous.plan
                : service.compileGraph(RecTemplate.parse(v.graph()));
            Deployment next = new Deployment(plan, v.version(), v.checksum(), v.loadedAt(), v.enabled());
            if (restored.entries(v.target()).putIfAbsent(name, next) != null)
                throw new IllegalArgumentException("duplicate runtime");
        }
        for (String target : List.of(TARGET_ITEM, TARGET_USER))
            if (!restored.require(target, DEFAULT_EXPERIMENT).enabled)
                throw new IllegalArgumentException("disabled default runtime");
        return restored;
    }

    void publish(String target, String name, GraphPlan plan, String version, String checksum) {
        Map<String, Deployment> values = entries(target);
        boolean enabled = DEFAULT_EXPERIMENT.equals(name) || enabled(target, name);
        if (TARGET_ITEM.equals(target))
            warmed.remove(name);
        values.put(name, new Deployment(plan, version, checksum, Instant.now().toString(), enabled));
    }

    void create(String name) {
        if (DEFAULT_EXPERIMENT.equals(name))
            throw new IllegalArgumentException("default experiment already exists");
        Deployment source = require(TARGET_ITEM, DEFAULT_EXPERIMENT);
        Deployment draft = new Deployment(source.plan, "draft", source.checksum, Instant.now().toString(), false);
        if (items.putIfAbsent(name, draft) != null)
            throw new IllegalArgumentException("experiment already exists: " + name);
    }

    void setEnabled(String name, boolean enabled) {
        if (DEFAULT_EXPERIMENT.equals(name) && !enabled)
            throw new IllegalArgumentException("default experiment cannot be disabled");
        Deployment current = require(TARGET_ITEM, name);
        if (enabled && "draft".equals(current.version))
            throw new IllegalArgumentException("experiment graph must be published before enabling: " + name);
        if (!enabled)
            warmed.remove(name);
        items.put(name, new Deployment(current.plan, current.version, current.checksum, current.loadedAt, enabled));
    }

    void delete(String name) {
        if (DEFAULT_EXPERIMENT.equals(name))
            throw new IllegalArgumentException("default experiment cannot be deleted");
        if (items.remove(name) == null)
            throw new IllegalArgumentException("experiment does not exist: " + name);
        warmed.remove(name);
    }

    Deployment pin(ExperimentPlan.Arm arm) {
        Deployment value = require(TARGET_ITEM, arm.runtime());
        if (!value.enabled || !arm.version().equals(value.version) || !arm.checksum().equals(value.checksum))
            throw new IllegalArgumentException("runtime disabled or publication changed: " + arm.runtime());
        return value;
    }

    boolean enabled(String target, String name) {
        Deployment current = entries(target).get(name);
        return current != null && current.enabled;
    }

    Set<String> names(String target) {
        return Set.copyOf(entries(target).keySet());
    }

    void verifyCurrent(Map<String, Deployment> probed) {
        if (probed.entrySet().stream().anyMatch(e -> e.getValue() != items.get(e.getKey())))
            throw new IllegalArgumentException("routing changed during preparation");
    }

    void markWarmed(Map<String, Deployment> probed) {
        probed.forEach((name, target) -> warmed.put(name, target.plan));
    }

    boolean isWarmed(String name, GraphPlan plan) {
        return warmed.get(name) == plan;
    }

    Deployment require(String target, String name) {
        Deployment value = entries(target).get(normalize(name));
        if (value == null)
            throw new IllegalArgumentException("experiment does not exist: " + name);
        return value;
    }

    Deployment lookup(String target, String name) {
        Deployment value = entries(target).get(normalize(name));
        return value == null ? require(target, DEFAULT_EXPERIMENT) : value;
    }

    Map<String, Object> status(String target, String name) {
        Deployment item = lookup(target, name);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("experiment", normalize(name));
        result.put("version", item.version);
        result.put("checksum", item.checksum);
        result.put("loadedAt", item.loadedAt);
        result.put("enabled", item.enabled);
        result.put("graph", item.graph());
        return result;
    }

    private Map<String, Deployment> entries(String target) {
        if (TARGET_USER.equals(target))
            return users;
        if (TARGET_ITEM.equals(target))
            return items;
        throw new IllegalArgumentException("unknown target");
    }

    static String normalize(String name) {
        return StringUtils.defaultIfBlank(name, DEFAULT_EXPERIMENT).trim();
    }

    static String validateName(String name) {
        String value = normalize(name);
        if (!NAME.matcher(value).matches())
            throw new IllegalArgumentException("invalid experiment name: " + value);
        return value;
    }
}
