package com.openrec.contrib.operation.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Objects;

import com.openrec.proto.model.Item;

import org.pf4j.Extension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openrec.contrib.operation.OperationRule;
import com.openrec.graph.GraphContext;
import com.openrec.graph.config.OperationConfig;
import com.openrec.proto.model.ScoreResult;

/** Selects the highest-scoring candidates while enforcing a configured channel distribution. */
@Extension
public class WeightedChannelOperationRule implements OperationRule {

    private static final Logger LOG = LoggerFactory.getLogger(WeightedChannelOperationRule.class);

    @Override
    public List<ScoreResult> handle(GraphContext context, List<ScoreResult> inputItems) {
        if (inputItems == null || inputItems.isEmpty()) {
            return Collections.emptyList();
        }
        OperationConfig config = ChannelMixSupport.config(context);
        if (config.getChannelRatios() == null || config.getChannelRatios().isEmpty()) {
            return inputItems;
        }
        int size = ChannelMixSupport.resultSize(context, inputItems);
        Map<String, Integer> quotas = ChannelMixSupport.proportionalQuotas(config.getChannelRatios(), size);
        Map<String, List<ScoreResult>> buckets = ChannelMixSupport.buckets(inputItems);
        List<ScoreResult> selected = ChannelMixSupport.selectReserved(quotas, buckets);
        ChannelMixSupport.fillHighest(inputItems, selected, size);
        selected.sort((left, right) -> Double.compare(right.getScore(), left.getScore()));
        if (config.getDiversifySlots() > 0) {
            diversify(context, config, buckets, selected);
        }
        if (LOG.isInfoEnabled()) {
            LOG.info("weighted channel allocation target:{}, actual:{}, shortage:{}, inputSize:{}, resultSize:{}",
                quotas, ChannelMixSupport.channelCounts(selected), ChannelMixSupport.quotaShortages(quotas, buckets),
                inputItems.size(), selected.size());
        }
        return new ArrayList<>(selected);
    }

    /** Only swap a repeated category for a less frequent one when the pairwise collision count drops. */
    private static void diversify(GraphContext context, OperationConfig config, Map<String, List<ScoreResult>> buckets,
        List<ScoreResult> selected) {
        Map<String, Item> items = SlidingWindowDiversityOperationRule.itemMap(context);
        if (items.isEmpty()) {
            return;
        }
        String user = context.getParams().getValueToString("userId");
        Map<String, Integer> counts = new HashMap<>();
        Set<String> used = new HashSet<>();
        for (ScoreResult score : selected) {
            used.add(score.getId());
            String category = category(items.get(score.getId()));
            if (category != null) {
                counts.merge(category, 1, Integer::sum);
            }
        }
        int remaining = config.getDiversifySlots();
        for (int i = selected.size() - 1; i >= 0 && remaining > 0; i--) {
            ScoreResult current = selected.get(i);
            String previous = category(items.get(current.getId()));
            int frequency = counts.getOrDefault(previous, 0);
            if (frequency < 2) {
                continue;
            }
            List<ScoreResult> pool = buckets.getOrDefault(current.getRecallFrom(), Collections.emptyList());
            int size = Math.min(pool.size(), config.getDiversifyPoolSize());
            if (size == 0) {
                continue;
            }
            // Rotate a bounded same-channel pool per user so the same few items do not fill every tail.
            int offset = Math.floorMod(Objects.hash(user, current.getRecallFrom(), i), size);
            int bestCount = frequency - 1;
            ScoreResult best = null;
            for (int j = 0; j < size; j++) {
                ScoreResult candidate = pool.get((offset + j) % size);
                String next = category(items.get(candidate.getId()));
                if (next != null && !used.contains(candidate.getId()) && counts.getOrDefault(next, 0) < bestCount) {
                    best = candidate;
                    bestCount = counts.getOrDefault(next, 0);
                    if (bestCount == 0) {
                        break;
                    }
                }
            }
            if (best != null) {
                used.add(best.getId());
                counts.merge(previous, -1, Integer::sum);
                counts.merge(category(items.get(best.getId())), 1, Integer::sum);
                selected.set(i, best);
                remaining--;
            }
        }
        selected.sort((left, right) -> Double.compare(right.getScore(), left.getScore()));
    }

    private static String category(Item item) {
        return item == null || item.getCategory() == null || item.getCategory().isBlank() ? null : item.getCategory();
    }
}
