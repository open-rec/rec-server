package com.openrec.graph.node;

import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.openrec.graph.config.RankChannelWeightConfig;
import com.openrec.graph.config.RankScoreStrategyConfig;
import com.openrec.proto.model.ScoreResult;
import com.openrec.graph.node.item.CombineNode;
import com.openrec.graph.node.item.RankNode;

/** Calculates the final online score while keeping score policy out of {@link RankNode}. */
public final class RankScoreFusion {

    private static final List<RankChannelWeightConfig> DEFAULT_CHANNELS =
        Arrays.asList(new RankChannelWeightConfig(CombineNode.CHANNEL_I2I, 1d),
            new RankChannelWeightConfig(CombineNode.CHANNEL_EMBEDDING, 1d),
            new RankChannelWeightConfig(CombineNode.CHANNEL_HOT, 1d),
            new RankChannelWeightConfig(CombineNode.CHANNEL_NEW, 1d));

    private RankScoreFusion() {}

    public static double calculate(ScoreResult item, double rankScore, RankScoreStrategyConfig strategy) {
        if (strategy == null) {
            return item.getRecallScore() + rankScore;
        }
        return calculate(item, rankScore, strategy, Map.of());
    }

    public static void apply(List<ScoreResult> candidates, Map<String, Double> scores,
        RankScoreStrategyConfig strategy) {
        Map<String, DoubleSummaryStatistics> ranges = new HashMap<>();
        if (strategy != null && "minmax".equals(strategy.getRecallNormalization())) {
            for (ScoreResult candidate : candidates) {
                if (candidate.getRecallScores() != null) {
                    candidate.getRecallScores().forEach((channel, value) -> ranges
                        .computeIfAbsent(channel, key -> new DoubleSummaryStatistics()).accept(value));
                }
            }
        }
        for (ScoreResult candidate : candidates) {
            double rank = scores.get(candidate.getId());
            candidate.setRankScore(rank);
            candidate.setScore(
                strategy == null ? candidate.getRecallScore() + rank : calculate(candidate, rank, strategy, ranges));
        }
    }

    private static double calculate(ScoreResult item, double rankScore, RankScoreStrategyConfig strategy,
        Map<String, DoubleSummaryStatistics> ranges) {
        double recallFusionScore = aggregate(item, strategy, ranges);
        item.setRecallFusionScore(recallFusionScore);
        return recallFusionScore * strategy.getRecallWeight() + rankScore * strategy.getRankWeight();
    }

    public static void validate(RankScoreStrategyConfig strategy) {
        if (strategy == null) {
            return;
        }
        if (!"none".equals(strategy.getRecallNormalization()) && !"minmax".equals(strategy.getRecallNormalization())) {
            throw new IllegalArgumentException("unsupported recallNormalization: " + strategy.getRecallNormalization());
        }
        String aggregation = normalizedAggregation(strategy);
        if (!"first".equals(aggregation) && !"max".equals(aggregation) && !"sum".equals(aggregation)) {
            throw new IllegalArgumentException("unsupported recallAggregation: " + strategy.getRecallAggregation());
        }
        requireNonNegativeFinite("recallWeight", strategy.getRecallWeight());
        requireNonNegativeFinite("rankWeight", strategy.getRankWeight());
        if (strategy.getRecallWeight() == 0d && strategy.getRankWeight() == 0d) {
            throw new IllegalArgumentException("recallWeight and rankWeight cannot both be zero");
        }
        Set<String> names = new HashSet<>();
        for (RankChannelWeightConfig channel : channels(strategy)) {
            if (channel == null || channel.getName() == null || channel.getName().trim().isEmpty()) {
                throw new IllegalArgumentException("rank score channel name cannot be empty");
            }
            if (!names.add(channel.getName())) {
                throw new IllegalArgumentException("duplicate rank score channel: " + channel.getName());
            }
            requireNonNegativeFinite("channel weight for " + channel.getName(), channel.getWeight());
        }
    }

    private static double aggregate(ScoreResult item, RankScoreStrategyConfig strategy,
        Map<String, DoubleSummaryStatistics> ranges) {
        Map<String, Double> scores = item.getRecallScores();
        if (scores == null || scores.isEmpty()) {
            return item.getRecallScore();
        }
        String aggregation = normalizedAggregation(strategy);
        Double result = null;
        for (RankChannelWeightConfig channel : channels(strategy)) {
            if (!scores.containsKey(channel.getName())) {
                continue;
            }
            double value = scores.get(channel.getName());
            DoubleSummaryStatistics range = ranges.get(channel.getName());
            if (range != null) {
                // Constant channels have no ordering signal, including singleton matches.
                double span = range.getMax() - range.getMin();
                value = span > 0 ? (value - range.getMin()) / span : 0d;
            }
            double channelValue = value * channel.getWeight();
            if ("first".equals(aggregation)) {
                return channelValue;
            }
            if ("max".equals(aggregation)) {
                result = result == null ? channelValue : Math.max(result, channelValue);
            } else {
                result = result == null ? channelValue : result + channelValue;
            }
        }
        return result == null ? 0d : result;
    }

    private static List<RankChannelWeightConfig> channels(RankScoreStrategyConfig strategy) {
        return strategy.getChannels() == null || strategy.getChannels().isEmpty() ? DEFAULT_CHANNELS
            : strategy.getChannels();
    }

    private static String normalizedAggregation(RankScoreStrategyConfig strategy) {
        return strategy.getRecallAggregation() == null ? "first" : strategy.getRecallAggregation().trim().toLowerCase();
    }

    private static void requireNonNegativeFinite(String name, double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0d) {
            throw new IllegalArgumentException(name + " must be a finite non-negative number");
        }
    }
}
