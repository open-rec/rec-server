package com.openrec.plugin;

import java.io.File;
import java.nio.file.Paths;
import java.util.Map;
import java.util.stream.Collectors;

import com.google.common.collect.Maps;
import lombok.extern.slf4j.Slf4j;
import org.pf4j.JarPluginManager;
import org.pf4j.PluginManager;

import com.openrec.contrib.operation.OperationRule;

@Slf4j
public class OperationRuleManager {

    private static final String JAR_FILE = System.getProperty("openrec.operation.plugin",
        System.getProperty("user.dir") + File.separator + "plugins/rec-contrib-0.2.6.jar");
    private static final String PLUGIN_ID = "contrib-plugins";

    private static PluginManager pluginManager;
    private static Map<String, OperationRule> operationRuleMap;

    static {
        pluginManager = new JarPluginManager();
        operationRuleMap = Maps.newHashMap();
        try {
            load(JAR_FILE, PLUGIN_ID);
        } catch (Exception e) {
            log.error("load jar file:{} failed, plugin:{}", JAR_FILE, PLUGIN_ID);
        }
    }

    public static void load(String jarFile, String pluginId) throws Exception {
        pluginManager.loadPlugin(Paths.get(jarFile));
        pluginManager.startPlugin(pluginId);
        operationRuleMap = pluginManager.getExtensions(OperationRule.class).stream()
            .collect(Collectors.toMap(i -> i.getClass().getSimpleName(), i -> i));
    }

    public static OperationRule getOperationRuleByName(String name) {
        OperationRule rule = operationRuleMap.get(name);
        // Older persisted user graphs referenced this pass-through by a name never shipped in contrib.
        if (rule == null && ("DefaultOperationRule".equals(name) || "UserOperationRule".equals(name)))
            return new com.openrec.contrib.operation.impl.DefaultOperationRule();
        if (rule == null && "WeightedChannelOperationRule".equals(name))
            return new com.openrec.contrib.operation.impl.WeightedChannelOperationRule();
        if (rule == null && "RandomInsertOperationRule".equals(name))
            return new com.openrec.contrib.operation.impl.RandomInsertOperationRule();
        if (rule == null && "BalancedDiversityOperationRule".equals(name))
            return new com.openrec.contrib.operation.impl.BalancedDiversityOperationRule();
        if (rule == null && "SlidingWindowDiversityOperationRule".equals(name))
            return new com.openrec.contrib.operation.impl.SlidingWindowDiversityOperationRule();
        return rule;
    }

    public static void destroy() {
        pluginManager.stopPlugin(PLUGIN_ID);
        pluginManager.unloadPlugin(PLUGIN_ID);
        operationRuleMap.clear();
    }
}
