package com.openrec.controller.sys;

import com.openrec.util.TimeUtil;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import com.openrec.proto.JsonRes;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.recall.RecallStore;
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

    @PostMapping
    public Mono<JsonRes<Map<String, Object>>> publish(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestHeader(value = "X-Graph-Version", required = false) String version,
        @RequestHeader(value = "X-Graph-Target", defaultValue = "item") String targetType,
        @RequestHeader(value = "X-Ab-Experiment", defaultValue = "default") String experiment,
        @RequestBody String graphJson) {
        authorize(requestToken);
        return blockingTaskExecutor
            .submit(() -> new JsonRes<>(servingGraphService.activate(targetType, experiment, graphJson, version)))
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
    public Mono<JsonRes<Map<String, Object>>> routing(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestBody AbExperimentService.RoutingConfig routing) {
        authorize(requestToken);
        return lifecycle(() -> abExperimentService.configureRouting(routing));
    }

    @PostMapping("/experiments")
    public Mono<JsonRes<Map<String, Object>>> createExperiment(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @RequestBody ExperimentRequest request) {
        authorize(requestToken);
        return lifecycle(() -> abExperimentService.create(request.getName()));
    }

    @PutMapping("/experiments/{experiment}/enabled")
    public Mono<JsonRes<Map<String, Object>>> setExperimentEnabled(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @PathVariable String experiment, @RequestBody ExperimentState request) {
        authorize(requestToken);
        return lifecycle(() -> abExperimentService.setEnabled(experiment, request.isEnabled()));
    }

    @DeleteMapping("/experiments/{experiment}")
    public Mono<JsonRes<Map<String, Object>>> deleteExperiment(
        @RequestHeader(value = "X-OpenRec-Token", required = false) String requestToken,
        @PathVariable String experiment) {
        authorize(requestToken);
        return lifecycle(() -> abExperimentService.delete(experiment));
    }

    private Mono<JsonRes<Map<String, Object>>> lifecycle(java.util.function.Supplier<Map<String, Object>> action) {
        return blockingTaskExecutor.submit(() -> new JsonRes<>(action.get())).onErrorMap(IllegalArgumentException.class,
            error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error));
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
