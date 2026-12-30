package com.openrec.controller.sys;

import com.openrec.util.TimeUtil;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import com.openrec.graph.ServingTopology;
import com.openrec.proto.JsonRes;
import com.openrec.proto.JsonReq;
import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendRes;
import com.openrec.proto.biz.recommend.RecommendationContext;
import com.openrec.proto.model.Item;
import com.openrec.ab.ExperimentPlan;
import com.openrec.ab.ExperimentFacts;
import com.openrec.ab.RuntimeCoordinator;
import com.openrec.controller.api.RecommendController;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.recall.RecallStore;
import com.openrec.service.rec.RecommendationReadiness;
import com.openrec.service.rec.ServingGraphService;
import com.openrec.ab.AbExperimentService;
import com.openrec.config.BlockingTaskExecutor;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/internal/serving-graph")
public class ServingGraphController {

    @Autowired
    private ServingGraphService servingGraphService;

    @Autowired
    private AbExperimentService abExperimentService;

    @Autowired
    private BlockingTaskExecutor blockingTaskExecutor;

    @Value("${serving.graph.token:openrec-serving-graph-token-change-me}")
    private String token;

    @Autowired
    private RecallStore recallStore;

    @Autowired
    private ExperimentFacts facts;

    @Autowired
    private RuntimeCoordinator coordinator;

    @GetMapping("/sync")
    public Map<String, Object> sync(@RequestHeader(value = "X-OpenRec-Token", required = false) String auth) {
        authorize(auth);
        return coordinator.status();
    }

    @Autowired
    private RecommendController recommend;

    public record Installation(String expected, List<ExperimentPlan> plans, String sampleUser) {
    }

    @GetMapping("/plans")
    public JsonRes<Map<String, Object>> plans(@RequestHeader(value = "X-OpenRec-Token", required = false) String auth) {
        authorize(auth);
        return new JsonRes<>(abExperimentService.catalog());
    }

    @PutMapping("/plans")
    public Mono<ResponseEntity<JsonRes<Map<String, Object>>>> install(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth, @RequestBody Installation input) {
        authorize(auth);
        return prepare(() -> coordinator
            .update(candidate -> candidate.install(input.expected(), input.plans(), input.sampleUser())));
    }

    private Mono<ResponseEntity<JsonRes<Map<String, Object>>>>
        prepare(java.util.function.Supplier<Map<String, Object>> action) {
        return blockingTaskExecutor.submit(() -> {
            try {
                return ResponseEntity.ok(new JsonRes<>(action.get()));
            } catch (IllegalArgumentException | IllegalStateException error) {
                String detail = error instanceof IllegalStateException ? "Runtime 预热失败，请检查样例用户、场景候选及节点状态。原配置继续生效。"
                    : error.getMessage();
                return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new JsonRes<Map<String, Object>>(409, false, detail, null));
            }
        });
    }

    @GetMapping("/facts")
    public Mono<JsonRes<Map<String, Object>>>
        facts(@RequestHeader(value = "X-OpenRec-Token", required = false) String auth) {
        authorize(auth);
        return blockingTaskExecutor.submit(() -> new JsonRes<>(facts.snapshot()));
    }

    @PostMapping("/plans/preview")
    public JsonRes<RecommendationContext> preview(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth, @RequestBody RecommendReq request) {
        authorize(auth);
        request.setTargetType(RecommendReq.TARGET_ITEM);
        return new JsonRes<>(abExperimentService.decide(request, "simulation").context());
    }

    @PostMapping("/experience")
    public Mono<JsonRes<RecommendRes<Item>>> experience(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth, @RequestParam("ab_id") String id,
        @RequestParam("revision") int revision, @RequestParam(value = "group_id", required = false) String group,
        @RequestBody JsonReq<RecommendReq> req) {
        authorize(auth);
        try {
            return recommend.experience(req, id, revision, group);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    /** Read a single active table for the demo without executing ranking or recording impressions. */
    @GetMapping("/recall/{channel}")
    public Mono<JsonRes<List<ScoreResult>>> recall(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @PathVariable("channel") String channel, @RequestParam("scene") String scene, @RequestParam("size") int size) {
        authorize(requestToken);
        if (scene.isBlank() || size < 1 || size > 10000 || !List.of("hot", "new").contains(channel)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid recall preview");
        }
        return blockingTaskExecutor.submit(() -> new JsonRes<>("hot".equals(channel)
            ? recallStore.hot("hot", scene, size) : recallStore.newest("new", scene, 0L, TimeUtil.nowSecs(), size)));
    }

    @GetMapping("/components")
    public Mono<ResponseEntity<JsonRes<Map<String, Object>>>> components(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth,
        @RequestParam(value = "target", defaultValue = "item") String target) {
        authorize(auth);
        return topology(() -> ServingTopology.catalog(target));
    }

    @PostMapping("/validate")
    public Mono<ResponseEntity<JsonRes<Map<String, Object>>>> validate(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth,
        @RequestParam(value = "target", defaultValue = "item") String target, @RequestBody String graph) {
        authorize(auth);
        return topology(() -> servingGraphService.check(target, graph));
    }

    @PutMapping
    public Mono<ResponseEntity<JsonRes<Map<String, Object>>>> replace(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String auth,
        @RequestHeader(value = "X-Graph-Version", required = false) String version,
        @RequestHeader(value = "X-Graph-Target", defaultValue = "item") String target,
        @RequestHeader(value = "X-Ab-Experiment", defaultValue = "default") String experiment,
        @RequestHeader(value = "X-Expected-Checksum", required = false) String expected, @RequestBody String graph) {
        authorize(auth);
        return topology(() -> coordinator.update(
            candidate -> new ServingGraphService(candidate).replace(target, experiment, graph, version, expected)));
    }

    private Mono<ResponseEntity<JsonRes<Map<String, Object>>>>
        topology(java.util.function.Supplier<Map<String, Object>> action) {
        return blockingTaskExecutor.submit(() -> {
            try {
                return ResponseEntity.ok(new JsonRes<>(action.get()));
            } catch (IllegalArgumentException error) {
                return ResponseEntity.badRequest().body(new JsonRes<>(400, false, error.getMessage(), null));
            } catch (IllegalStateException | RecommendationReadiness.CandidateRejected error) {
                return ResponseEntity.status(422)
                    .body(new JsonRes<>(422, false, "Runtime 预热失败，请检查索引、样例用户和节点状态。原配置继续生效。", null));
            }
        });
    }

    @PostMapping
    public Mono<JsonRes<Map<String, Object>>> publish(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestHeader(value = "X-Graph-Version", required = false) String version,
        @RequestHeader(value = "X-Graph-Target", defaultValue = "item") String targetType,
        @RequestHeader(value = "X-Ab-Experiment", defaultValue = "default") String experiment,
        @RequestBody String graphJson) {
        authorize(requestToken);
        return blockingTaskExecutor
            .submit(() -> new JsonRes<>(coordinator.update(
                candidate -> new ServingGraphService(candidate).activate(targetType, experiment, graphJson, version))))
            .onErrorMap(IllegalArgumentException.class,
                error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error));
    }

    @GetMapping
    public Mono<JsonRes<Map<String, Object>>> status(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestParam(value = "target", defaultValue = "item") String targetType,
        @RequestParam(value = "experiment", required = false) String experiment) {
        authorize(requestToken);
        return blockingTaskExecutor.submit(() -> new JsonRes<>(experiment == null
            ? servingGraphService.overview(targetType) : servingGraphService.status(targetType, experiment)));
    }

    @PutMapping("/routing")
    public Mono<ResponseEntity<JsonRes<Map<String, Object>>>> routing(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestBody AbExperimentService.RoutingConfig routing) {
        authorize(requestToken);
        return prepare(() -> coordinator.update(candidate -> candidate.prepareRouting(routing)));
    }

    @PostMapping("/experiments")
    public Mono<JsonRes<Map<String, Object>>> createExperiment(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestBody ExperimentRequest request) {
        authorize(requestToken);
        return lifecycle(() -> coordinator.update(candidate -> candidate.create(request.getName())));
    }

    @PutMapping("/experiments/{experiment}/enabled")
    public Mono<JsonRes<Map<String, Object>>> setExperimentEnabled(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @PathVariable String experiment, @RequestBody ExperimentState request) {
        authorize(requestToken);
        return lifecycle(() -> coordinator.update(candidate -> candidate.setEnabled(experiment, request.isEnabled())));
    }

    @DeleteMapping("/experiments/{experiment}")
    public Mono<JsonRes<Map<String, Object>>> deleteExperiment(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @PathVariable String experiment) {
        authorize(requestToken);
        return lifecycle(() -> coordinator.update(candidate -> candidate.delete(experiment)));
    }

    private Mono<JsonRes<Map<String, Object>>> lifecycle(java.util.function.Supplier<Map<String, Object>> action) {
        return blockingTaskExecutor.submit(() -> new JsonRes<>(action.get()))
            .onErrorMap(IllegalArgumentException.class,
                error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error))
            .onErrorMap(IllegalStateException.class,
                error -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Runtime verification failed",
                    error));
    }

    public static class ExperimentRequest {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    public static class ExperimentState {
        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    private void authorize(String requestToken) {
        if (requestToken == null || !token.equals(requestToken)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid serving graph token");
        }
    }
}
