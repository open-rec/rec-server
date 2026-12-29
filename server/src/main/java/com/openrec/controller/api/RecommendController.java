package com.openrec.controller.api;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import com.openrec.proto.JsonReq;
import com.openrec.proto.JsonRes;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendRes;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.User;
import com.openrec.service.metrics.ApiMetricsService;
import com.openrec.ab.AbExperimentService;
import com.openrec.ab.ServingDecision;
import com.openrec.ab.ExperimentFacts;
import com.openrec.config.BlockingTaskExecutor;
import com.openrec.service.rec.RecommendationReadiness;

import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Operation;
import reactor.core.publisher.Mono;

@Tag(name = "推荐")
@RestController
public class RecommendController {

    @Autowired
    private RecommendationReadiness readiness;

    @Autowired
    private ExperimentFacts facts;

    @Autowired
    private AbExperimentService abExperimentService;

    @Autowired
    private ApiMetricsService apiMetricsService;

    @Autowired
    private BlockingTaskExecutor blockingTaskExecutor;

    @Operation(summary = "物品推荐接口（兼容路径）")
    @RequestMapping(value = {"/api/recommend"}, method = RequestMethod.POST)
    @ResponseBody
    public Mono<JsonRes<RecommendRes<Item>>> recommend(@RequestBody JsonReq<RecommendReq> recommendReq) {
        return recommendItem(recommendReq);
    }

    @Operation(summary = "物品推荐接口")
    @RequestMapping(value = {"/api/recommend/item"}, method = RequestMethod.POST)
    @ResponseBody
    public Mono<JsonRes<RecommendRes<Item>>> recommendItem(@RequestBody JsonReq<RecommendReq> recommendReq) {
        return recommendTarget(recommendReq, RecommendReq.TARGET_ITEM);
    }

    @Operation(summary = "用户推荐接口")
    @RequestMapping(value = {"/api/recommend/user"}, method = RequestMethod.POST)
    @ResponseBody
    public Mono<JsonRes<RecommendRes<User>>> recommendUser(@RequestBody JsonReq<RecommendReq> recommendReq) {
        return recommendTarget(recommendReq, RecommendReq.TARGET_USER);
    }

    private <T> Mono<JsonRes<RecommendRes<T>>> recommendTarget(JsonReq<RecommendReq> recommendReq, String target) {
        prepareTarget(recommendReq.getBody(), target);
        return run(recommendReq.getBody(),
            abExperimentService.decide(recommendReq.getBody(), recommendReq.getRequestId()));
    }

    public Mono<JsonRes<RecommendRes<Item>>> experience(JsonReq<RecommendReq> req, String id, int revision,
        String group) {
        prepareTarget(req.getBody(), RecommendReq.TARGET_ITEM);
        return run(req.getBody(), abExperimentService.decide(req.getBody(), req.getRequestId(), id, revision, group));
    }

    private <T> Mono<JsonRes<RecommendRes<T>>> run(RecommendReq req, ServingDecision decision) {
        Mono<JsonRes<RecommendRes<T>>> execution = Mono.defer(() -> {
            long start = System.nanoTime();
            if (decision.measured())
                facts.decision(decision, req.getUserId());
            Mono<JsonRes<RecommendRes<T>>> result = Mono.defer(() -> {
                readiness.requireReady(decision);
                return blockingTaskExecutor.submit(() -> new JsonRes<>(
                    apiMetricsService.recordRecommend(decision.context().getRuntime(), () -> readiness.serve(() -> {
                        readiness.requireReady(decision);
                        return abExperimentService.<T>executeSelected(req, decision);
                    }))));
            });
            if (!decision.measured())
                return result;
            return result.doOnSuccess(res -> facts.outcome(decision, start, res.getData(), "ok"))
                .doOnError(err -> facts.outcome(decision, start, null, "error"))
                .doOnCancel(() -> facts.outcome(decision, start, null, "cancelled"));
        });
        // A measured decision can fsync the local outbox. Cancellation can arrive on Netty too.
        if (!decision.measured())
            return execution;
        var worker = reactor.core.scheduler.Schedulers.boundedElastic();
        return execution.subscribeOn(worker).cancelOn(worker);
    }

    private static void prepareTarget(RecommendReq request, String targetType) {
        if (request == null) {
            throw new IllegalArgumentException("recommend request body is required");
        }
        request.setTargetType(targetType);
        if (request.getParams() == null) {
            request.setParams(new java.util.LinkedHashMap<>());
        }
        request.getParams().put("targetType", targetType);
    }
}
