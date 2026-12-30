package com.openrec.graph;

import java.util.Set;

import com.google.gson.JsonParseException;
import com.openrec.graph.config.NodeConfig;
import com.openrec.util.FileUtil;
import com.openrec.util.JsonUtil;

public class RecTemplate {
    public static GraphConfig toGraphConfig(String templateFileName) {
        return parse(FileUtil.read(templateFileName));
    }

    public static GraphConfig parse(String graphJson) {
        return parse(graphJson, null);
    }

    /** The legacy patch API ignores updates to names absent from the running graph. */
    public static GraphConfig parse(String graphJson, Set<String> updateNames) {
        try {
            GraphConfig graph = JsonUtil.jsonToObj(graphJson, GraphConfig.class);
            if (graph == null || graph.getNodes() == null || graph.getNodes().isEmpty())
                throw new IllegalArgumentException("graph must contain nodes");
            for (NodeConfig node : graph.getNodes()) {
                if (node == null || node.getName() == null || node.getName().isBlank())
                    throw new IllegalArgumentException("every node requires a name");
                if (updateNames != null && !updateNames.contains(node.getName()))
                    continue;
                var component = ServingNodeRegistryConfig.component(node);
                node.setClazz(component.implementation().getName());
                if (component.configType() == Void.class) {
                    if (node.getContent() != null
                        && !(node.getContent() instanceof java.util.Map<?, ?> m && m.isEmpty()))
                        throw new IllegalArgumentException("unexpected config content for " + node.getName());
                    node.setContent(null);
                } else {
                    node.setConfigClazz(component.configType().getName());
                    node.setContent(JsonUtil.jsonToObj(JsonUtil.objToJson(node.getContent()), component.configType()));
                }
            }
            return graph;
        } catch (JsonParseException error) {
            throw new IllegalArgumentException("invalid graph JSON or node configuration", error);
        }
    }

    public static GraphConfig toGraphConfig() {
        return toGraphConfig("item_graph.json");
    }
}
