package com.openrec.graph.node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.openrec.graph.GraphContext;
import com.openrec.graph.config.CombineConfig;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.data.DataKey;
import com.openrec.proto.model.ScoreResult;

/** Shared channel attribution, exclusion and de-duplication for entity recommendation graphs. */
public abstract class AbstractCombineNode extends AbstractSyncNode<CombineConfig> {
    protected AbstractCombineNode(NodeConfig nodeConfig) {
        super(nodeConfig);
    }

    /** Fixed aliases are used only by older item graphs without recallTypes. */
    protected Map<String, String> legacyChannels() {
        return Map.of();
    }

    private List<String> channels() {
        if (config.getContent() == null)
            throw new IllegalArgumentException(getName() + " requires combine config content");
        List<String> configured = config.getContent().getRecallTypes();
        return configured == null ? List.of() : configured;
    }

    @Override
    public List<DataKey<?>> connectedInputs() {
        List<DataKey<?>> inputs = new ArrayList<>();
        if (channels().isEmpty() && legacyChannels().isEmpty())
            throw new IllegalArgumentException(getName() + " requires recallTypes");
        for (String name : channels())
            inputs.add(AbstractRecallNode.channel(name));
        return inputs;
    }

    @Override
    public Set<DataKey<?>> optionalInputs() {
        if (!channels().isEmpty())
            return Set.of();
        Set<DataKey<?>> inputs = new LinkedHashSet<>();
        for (String alias : legacyChannels().values())
            inputs.add(AbstractRecallNode.candidates(alias));
        return inputs;
    }

    protected MergeResult mergeChannels(GraphContext context, Set<String> filtered, Set<String> blacklisted,
        Set<String> triggers) {
        Map<String, ScoreResult> candidates = new LinkedHashMap<>();
        int[] counters = new int[3];
        boolean completed = false;
        List<String> configured = channels();
        for (String name : configured.isEmpty() ? legacyChannels().keySet() : configured) {
            var key = configured.isEmpty() ? AbstractRecallNode.candidates(legacyChannels().get(name))
                : AbstractRecallNode.channel(name);
            List<ScoreResult> values = context.getData(key);
            if (values != null) {
                completed = true;
                collect(values, name, candidates, filtered, blacklisted, triggers, counters);
            }
        }
        return new MergeResult(candidates, counters, completed);
    }

    /** The item graph retains the first score; user graphs can override score fusion. */
    protected void mergeScore(ScoreResult existing, ScoreResult incoming) {}

    private void collect(List<ScoreResult> values, String channel, Map<String, ScoreResult> candidates,
        Set<String> filtered, Set<String> blacklisted, Set<String> triggers, int[] counters) {
        for (ScoreResult value : values) {
            String id = value.getId();
            if (id == null)
                continue;
            if (filtered != null && filtered.contains(id)) {
                counters[0]++;
                continue;
            }
            if (blacklisted != null && blacklisted.contains(id)) {
                counters[1]++;
                continue;
            }
            if (triggers != null && triggers.contains(id)) {
                counters[2]++;
                continue;
            }
            ScoreResult existing = candidates.get(id);
            if (existing == null) {
                // Other downstream nodes must still see the producer's original score.
                ScoreResult candidate = RankCandidates.copy(value);
                candidate.addRecallScore(channel, value.getScore());
                candidates.put(id, candidate);
            } else {
                existing.addRecallScore(channel, value.getScore());
                mergeScore(existing, value);
            }
        }
    }

    protected static final class MergeResult {
        private final Map<String, ScoreResult> candidates;
        private final int[] counters;

        private final boolean completed;

        public boolean completed() {
            return completed;
        }

        private MergeResult(Map<String, ScoreResult> candidates, int[] counters, boolean completed) {
            this.completed = completed;
            this.candidates = candidates;
            this.counters = counters;
        }

        public Map<String, ScoreResult> candidates() {
            return candidates;
        }

        public int filtered() {
            return counters[0];
        }

        public int blacklisted() {
            return counters[1];
        }

        public int triggered() {
            return counters[2];
        }
    }
}
