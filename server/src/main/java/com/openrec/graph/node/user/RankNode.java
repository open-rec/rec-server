package com.openrec.graph.node.user;

import static com.openrec.graph.RecParams.USER_ID;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.CollectionUtils;

import com.google.common.collect.Lists;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.config.RankConfig;
import com.openrec.graph.node.AbstractSyncNode;
import com.openrec.graph.node.RankCandidates;
import com.openrec.graph.node.RankScoreFusion;
import com.openrec.graph.tools.anno.Export;
import com.openrec.graph.tools.anno.Import;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.rank.RankService;
import com.openrec.util.TimeUtil;

import lombok.extern.slf4j.Slf4j;

/** Scores candidate users with the user-target rank model. */
@Slf4j
public class RankNode extends AbstractSyncNode<RankConfig> {
    @Autowired
    private RankService rankService;

    @Import("userCandidates")
    private List<ScoreResult> userCandidates;

    @Export("rankFallback")
    private Boolean rankFallback = false;

    @Export("rankUsers")
    private List<ScoreResult> rankUsers;

    public RankNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        RankScoreFusion.validate(config.getContent().getScoreStrategy());
        rankUsers = Lists.newArrayList();
    }

    @Override
    public void run(GraphContext context) {
        if (!config.isOpen() || !rankService.isOpen()) {
            rankUsers = userCandidates;
            return;
        }
        rankUsers = RankCandidates.copy(userCandidates, config.getContent().getSize());
        if (CollectionUtils.isEmpty(rankUsers))
            return;
        for (ScoreResult candidate : rankUsers)
            candidate.setRecallScore(candidate.getScore());
        String userId = context.getParams().getValueToString(USER_ID);
        List<String> ids = rankUsers.stream().map(ScoreResult::getId).collect(Collectors.toList());
        try {
            Map<String, Object> requestContext = new HashMap<>();
            requestContext.put("scene", context.getParams().getValueToString("scene"));
            requestContext.put("request_time", TimeUtil.nowSecs());
            Map<String, Double> scores =
                rankService.score(userId, ids, "user", context.getParams().getValueToString("sessionId"),
                    requestContext, new HashMap<String, Map<String, Object>>());
            RankScoreFusion.apply(rankUsers, scores, config.getContent().getScoreStrategy());
            // List.sort is stable: preserve recall order for ties and leave fallback candidates untouched.
            rankUsers.sort(java.util.Comparator.comparingDouble(ScoreResult::getScore).reversed());
        } catch (Exception error) {
            if (context.isWarmup())
                throw new IllegalStateException("user rank failed during recommendation warmup", error);
            rankUsers = userCandidates;
            rankFallback = true;
            log.warn("user rank failed with exception: {}", ExceptionUtils.getStackTrace(error));
        }
    }
}
