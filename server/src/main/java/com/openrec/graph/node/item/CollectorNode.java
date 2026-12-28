package com.openrec.graph.node.item;

import com.openrec.util.TimeUtil;
import com.openrec.graph.node.*;

import static com.openrec.graph.RecParams.*;

import java.util.List;
import java.util.Map;

import org.springframework.core.env.Environment;
import org.springframework.util.CollectionUtils;

import com.google.common.collect.Maps;
import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.tools.anno.Import;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.redis.RedisService;
import org.springframework.beans.factory.annotation.Autowired;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class CollectorNode extends AbstractCollectorNode {

    @Import("operationItems")
    private List<ScoreResult> finalItems;

    @Autowired
    private RedisService redisService;

    @Autowired
    private Environment environment;

    public CollectorNode(NodeConfig nodeConfig) {
        super(nodeConfig);
    }

    private void writeFakeExpose(GraphContext context, List<ScoreResult> finalItems) {
        String scene = context.getParams().getValueToString(SCENE);
        String type = "expose";
        String biz = "event";
        String userId = context.getParams().getValueToString(USER_ID);
        String fakeExposeKey = String.format("%s:{%s}:%s:%s", biz, userId, scene, type);
        Map<String, Double> fakeExposeMap = Maps.newHashMap();
        finalItems.stream().forEach(si -> fakeExposeMap.put(si.getId(), (double)(System.currentTimeMillis() / 1000)));
        if (!CollectionUtils.isEmpty(fakeExposeMap)) {
            redisService.addZSets(fakeExposeKey, fakeExposeMap);
        }
        log.info("write fake expose size:{}", finalItems.size());
    }

    @Override
    protected List<ScoreResult> candidates() {
        return finalItems;
    }

    @Override
    protected void afterCollect(GraphContext context, List<ScoreResult> finalItems) {
        // Keep this capability deploy-time configurable: standalone enables it, while cluster
        // clients report impressions that were actually rendered through the Push API.
        if (TimeUtil.replayEpochSeconds() == 0 && !context.isWarmup()
            && !context.getParams().getValueToBool("_openrecPreview")
            && (environment == null || environment.getProperty("collector.fake-expose.enabled", Boolean.class, true))) {
            writeFakeExpose(context, finalItems);
        }
        log.info("{} return with final item size:{}", getName(), finalItems.size());
    }
}
