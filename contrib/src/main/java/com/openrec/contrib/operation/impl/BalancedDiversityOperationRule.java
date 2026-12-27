package com.openrec.contrib.operation.impl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import org.pf4j.Extension;

import com.openrec.contrib.operation.OperationRule;
import com.openrec.graph.GraphContext;
import com.openrec.graph.config.OperationConfig;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.ScoreResult;

/** Rank first, cap repeated attributes when possible, and optionally explore in the tail. */
@Extension
public class BalancedDiversityOperationRule implements OperationRule {

    @Override
    public List<ScoreResult> handle(GraphContext context, List<ScoreResult> input) {
        if (input == null || input.isEmpty()) {
            return Collections.emptyList();
        }
        OperationConfig config = ChannelMixSupport.config(context);
        int size = ChannelMixSupport.resultSize(context, input);
        List<ScoreResult> pool = ChannelMixSupport.sorted(input);
        int limit = Math.min(pool.size(), Math.max(size, config.getDiversifyPoolSize()));
        // Keep the best result even for a single-card request. The source list stays immutable.
        pool = new ArrayList<>(pool.subList(0, limit));
        String user = context.getParams().getValueToString("userId");
        int explore = user == null || user.isBlank() ? 0 : Math.min(config.getDiversifySlots(), size - 1);
        Map<String, Item> items = SlidingWindowDiversityOperationRule.itemMap(context);
        Map<String, Set<String>> keys = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        ArrayDeque<Set<String>> window = new ArrayDeque<>();
        List<ScoreResult> result = new ArrayList<>(size);
        boolean scatter = config.getRepeatK() > 0 && config.getWindowSize() > config.getRepeatK()
            && config.getDiversityDimensions() != null && !config.getDiversityDimensions().isEmpty();
        for (int position = 0; position < size; position++) {
            if (position == size - explore) {
                // Repeatable per user, independent of request order and worker scheduling.
                SplittableRandom random = new SplittableRandom(user.hashCode());
                for (int i = pool.size() - 1; i > 0; i--) {
                    Collections.swap(pool, i, random.nextInt(i + 1));
                }
            }
            int best = 0;
            if (scatter) {
                if (window.size() >= config.getWindowSize()) {
                    for (String key : window.removeFirst()) {
                        counts.compute(key, (k, n) -> n == 1 ? null : n - 1);
                    }
                }
                // If a small catalog cannot satisfy the limit, fill from the remaining list.
                for (int i = 0; i < pool.size(); i++) {
                    Set<String> values = keys.computeIfAbsent(pool.get(i).getId(),
                        id -> SlidingWindowDiversityOperationRule.keys(items.get(id), config.getDiversityDimensions()));
                    if (values.stream().noneMatch(key -> counts.getOrDefault(key, 0) >= config.getRepeatK())) {
                        best = i;
                        break;
                    }
                }
                Set<String> selected = keys.get(pool.get(best).getId());
                window.addLast(selected);
                for (String key : selected) {
                    counts.merge(key, 1, Integer::sum);
                }
            }
            result.add(pool.remove(best));
        }
        return result;
    }
}
