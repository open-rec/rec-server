package com.openrec.graph;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.Maps;

import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.data.DataKey;
import com.openrec.graph.data.NodeInput;
import com.openrec.graph.data.NodeOutput;
import com.openrec.graph.node.Node;
import com.openrec.graph.node.NodeContract;

public class GraphContext {

    private GraphParams params;
    private Map<String, NodeConfig> configMap;
    private Map<String, Object> dataMap;
    private GraphOutputs outputs;
    private int index = -1;
    private Object result;
    private GraphContext parent;
    private boolean warmup;

    public boolean isWarmup() {
        return warmup;
    }

    public void setWarmup(boolean warmup) {
        this.warmup = warmup;
    }

    public GraphContext() {
        this.params = new GraphParams();
        this.configMap = Maps.newHashMap();
        this.dataMap = Maps.newConcurrentMap();
    }

    private GraphContext(GraphContext parent) {
        this.params = parent.params.fork();
        this.configMap = parent.configMap;
        this.dataMap = Maps.newHashMap();

        this.parent = parent;
        this.warmup = parent.warmup;
    }

    void begin(GraphPlan plan) {
        configMap = Maps.newHashMapWithExpectedSize(plan.size());
        outputs = new GraphOutputs(plan);
        result = null;
    }

    GraphContext invocation(int nodeIndex) {
        GraphContext local = forkExecution();
        local.configMap = java.util.Collections.unmodifiableMap(configMap);
        local.outputs = outputs;
        local.index = nodeIndex;
        return local;
    }

    public GraphContext forkExecution() {
        return new GraphContext(this);
    }

    public void exportNodeData(Node node) {
        commitNodeData(extractNodeData(node, NodeContract.inspect(node.getClass())));
    }

    public Map<String, Object> extractNodeData(Node node) {
        return extractNodeData(node, NodeContract.inspect(node.getClass()));
    }

    public Map<String, Object> extractNodeData(Node node, NodeContract contract) {
        Map<String, Object> exported = new HashMap<>();
        collectExports(node, contract, exported);
        return exported;
    }

    private static void collectExports(Node node, NodeContract contract, Map<String, Object> exported) {
        for (NodeContract.Port port : contract.exports()) {
            if (port.key() != null) {
                // Legacy string writes must also respect a declared dynamic output.
                port.rawType().cast(exported.get(port.name()));
                continue;
            }
            Object data = port.read(node);
            if (data != null)
                exported.put(port.name(), data);
        }
    }

    public void commitNodeData(Map<String, Object> exported) {
        dataMap.putAll(exported);
    }

    public int importNodeData(Node node) {
        return importNodeData(node, NodeContract.inspect(node.getClass()));
    }

    public int importNodeData(Node node, NodeContract contract) {
        int imported = 0;
        for (NodeContract.Port port : contract.imports()) {
            Object data = getData(port.name());
            if (data == null && port.required())
                throw new IllegalStateException("node " + node.getName() + " requires graph input " + port.name());
            if (port.key() == null)
                port.write(node, data);
            else if (data != null)
                port.rawType().cast(data);
            if (data instanceof java.util.Collection)
                imported += ((java.util.Collection<?>)data).size();
            else if (data instanceof Map)
                imported += ((Map<?, ?>)data).size();
            else if (data != null)
                imported++;
        }
        return imported;
    }

    public void addData(String key, Object data) {
        dataMap.put(key, data);
    }

    public <T> void addData(DataKey<T> key, T value) {
        addData(key.getName(), key.getType().cast(value));
    }

    public Object getData(String key) {
        Object value = dataMap.get(key);
        if (value == null && outputs != null)
            return outputs.read(index, key);
        return value != null || parent == null ? value : parent.getData(key);
    }

    Object getNodeData(String nodeName, String key) {
        return outputs == null ? null : outputs.read(nodeName, key);
    }

    public void addParam(String key, Object value) {
        params.put(key, value);
    }

    public GraphParams getParams() {
        return params;
    }

    public void addConfig(String key, NodeConfig nodeConfig) {
        configMap.put(key, nodeConfig);
    }

    public NodeConfig getConfig(String key) {
        return configMap.get(key);
    }

    public Object getResult() {
        return result != null || parent == null || index >= 0 ? result : parent.getResult();
    }

    public void setResult(Object result) {
        this.result = result;
    }

    Map<String, Object> finish(Node node, NodeContract contract) {
        collectExports(node, contract, dataMap);
        return Map.copyOf(dataMap);
    }

    NodeInput inputs(NodeContract contract) {
        Map<DataKey<?>, Object> values = new LinkedHashMap<>();
        for (NodeContract.Port port : contract.imports()) {
            Object value = getData(port.name());
            if (value == null && port.required())
                throw new IllegalStateException("missing node input: " + port.key());
            if (value != null)
                values.put(port.key(), value);
        }
        return new NodeInput(values);
    }

    Map<String, Object> finish(NodeOutput output, NodeContract contract) {
        for (DataKey<?> key : output.values().keySet())
            if (contract.exports().stream().noneMatch(port -> key.equals(port.key())))
                throw new IllegalArgumentException("undeclared node output: " + key);
        commit(output);
        return Map.copyOf(dataMap);
    }

    void publish(GraphContext local, Map<String, Object> values) {
        outputs.publish(local.index, values);
        if (local.result != null)
            result = local.result;
    }

    public void commitExecution(GraphContext execution, Map<String, Object> exported) {
        dataMap.putAll(execution.dataMap);
        dataMap.putAll(exported);
        if (execution.result != null)
            result = execution.result;
    }

    public synchronized NodeInput snapshot(Set<DataKey<?>> keys) {
        Map<DataKey<?>, Object> values = new LinkedHashMap<>();
        for (DataKey<?> key : keys) {
            Object value = getData(key.getName());
            if (value != null)
                values.put(key, value);
        }
        return new NodeInput(values);
    }

    public synchronized void commit(NodeOutput output) {
        output.values().forEach((key, value) -> addData(key.getName(), value));
        if (output.hasResult())
            result = output.result();
    }

    public <T> T getData(DataKey<T> key) {
        Object value = getData(key.getName());
        return value == null ? null : key.getType().cast(value);
    }

    public void clean() {
        params.clear();
        configMap = Maps.newHashMap();
        dataMap.clear();
        outputs = null;
        result = null;
    }
}
