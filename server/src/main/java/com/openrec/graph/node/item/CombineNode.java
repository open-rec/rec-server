package com.openrec.graph.node.item;

import com.openrec.graph.node.*;

import static com.openrec.graph.RecParams.SCENE;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.common.collect.Lists;

import com.openrec.graph.GraphContext;
import com.openrec.graph.RequestTrigger;
import com.openrec.graph.config.NodeConfig;
import com.openrec.graph.tools.anno.Export;
import com.openrec.graph.tools.anno.Import;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.ScoreResult;
import com.openrec.service.redis.RedisService;
import org.springframework.beans.factory.annotation.Autowired;
import com.openrec.util.TimeUtil;

import lombok.extern.slf4j.Slf4j;

/**
 * Merges the recall channels into one candidate list, dropping anything filtered, blacklisted or already used as a
 * trigger.
 * <p>
 * Channels are merged in a fixed order and de-duplicated: an item surfaced by more than one channel is kept once, and
 * ranks by the first channel's score. Without that, the same item takes several slots of the size budget and reaches
 * the client more than once.
 * <p>
 * De-duplicating does not discard the other channels though — each contribution is recorded in
 * {@link ScoreResult#getRecallScores()}, so downstream can still see that i2i and hot both produced an item and what
 * each thought of it.
 */
@Slf4j
public class CombineNode extends AbstractCombineNode {

    public static final String CHANNEL_I2I = "item_cf_i2i";
    public static final String CHANNEL_EMBEDDING = "item_seq_emb";
    public static final String CHANNEL_HOT = "hot";
    public static final String CHANNEL_NEW = "new";

    @Autowired
    private RedisService redisService;

    @Import(value = "i2iItems", required = false)
    private List<ScoreResult> i2iItems;

    @Import(value = "embeddingItems", required = false)
    private List<ScoreResult> embeddingItems;

    @Import(value = "newItems", required = false)
    private List<ScoreResult> newItems;

    @Import(value = "hotItems", required = false)
    private List<ScoreResult> hotItems;

    @Import("filterItemSet")
    private Set<String> filterItemSet;

    @Import("blackItemSet")
    private Set<String> blackItemSet;

    @Import("blackCategorySet")
    private Set<String> blackCategorySet;

    @Import("blackTagSet")
    private Set<String> blackTagSet;

    @Import(RequestTrigger.KEY)
    private RequestTrigger requestTrigger;

    @Export("combineItems")
    private List<ScoreResult> combineItems;

    /** Item attributes used by contrib operation rules after ranking. */
    @Export("operationItemMap")
    private Map<String, Item> operationItemMap;

    public CombineNode(NodeConfig nodeConfig) {
        super(nodeConfig);
        this.combineItems = Lists.newArrayList();
        this.operationItemMap = new LinkedHashMap<>();
    }

    @Override
    public void run(GraphContext context) {

        int size = config.getContent().getSize();
        Set<String> triggerItemSet =
            requestTrigger.triggerItems().stream().map(RequestTrigger.TriggerItem::id).collect(Collectors.toSet());

        Map<String, List<ScoreResult>> fallback = new LinkedHashMap<>();
        fallback.put(CHANNEL_I2I, i2iItems);
        fallback.put(CHANNEL_EMBEDDING, embeddingItems);
        fallback.put(CHANNEL_HOT, hotItems);
        fallback.put(CHANNEL_NEW, newItems);
        // A timed-out recall publishes no result. Empty lists still count as successful responses.
        List<String> channels = config.getContent().getRecallTypes();
        boolean available =
            channels == null || channels.isEmpty() ? fallback.values().stream().anyMatch(Objects::nonNull)
                : channels.stream().anyMatch(name -> context.getData(AbstractRecallNode.CHANNEL_PREFIX + name) != null);
        if (!available) {
            throw new IllegalStateException("no recall channel completed");
        }
        MergeResult merged = mergeChannels(context, fallback, filterItemSet, blackItemSet, triggerItemSet);
        Map<String, ScoreResult> candidates = merged.candidates();
        int unavailable = 0;

        List<ScoreResult> candidateList = Lists.newArrayList(candidates.values());
        if (candidateList.isEmpty()) {
            combineItems = Lists.newArrayList();
            log.info("{} with empty candidates", getName());
            return;
        }
        List<String> itemKeys =
            candidateList.stream().map(item -> "item:{" + item.getId() + "}").collect(Collectors.toList());
        List<Item> itemValues = redisService.getItems(itemKeys);
        String scene = context.getParams().getValueToString(SCENE);
        long nowSecs = TimeUtil.nowSecs();
        boolean checkExpireTime = config.getContent().isCheckExpireTime();

        combineItems = Lists.newArrayList();
        operationItemMap = new LinkedHashMap<>();
        for (int i = 0; i < candidateList.size(); i++) {
            if (combineItems.size() >= size) {
                break;
            }
            Item item = itemValues == null || i >= itemValues.size() ? null : itemValues.get(i);
            if (!isAvailable(item, scene, nowSecs, checkExpireTime)) {
                unavailable++;
                continue;
            }
            if (isNegativeFeedbackMatch(item, blackCategorySet, blackTagSet)) {
                continue;
            }
            combineItems.add(candidateList.get(i));
            operationItemMap.put(item.getId(), item);
        }

        log.info(
            "{} with result size:{}, candidates:{}, filter count:{}, black count:{}, "
                + "trigger count:{}, unavailable count:{}",
            getName(), combineItems.size(), candidates.size(), merged.filtered(), merged.blacklisted(),
            merged.triggered(), unavailable);
    }

    static boolean isNegativeFeedbackMatch(Item item, Set<String> categories, Set<String> tags) {
        if (item == null) {
            return false;
        }
        if (categories != null && categories.contains(item.getCategory())) {
            return true;
        }
        if (tags == null || tags.isEmpty() || item.getTags() == null) {
            return false;
        }
        for (String tag : item.getTags().split("[,|]")) {
            if (tags.contains(tag.trim())) {
                return true;
            }
        }
        return false;
    }

    static boolean isAvailable(Item item, String scene, long nowSecs, boolean checkExpireTime) {
        if (item == null || item.getStatus() == 0 || !Objects.equals(scene, item.getScene())) {
            return false;
        }
        if (!checkExpireTime) {
            return true;
        }
        String expireTime = item.getExpireTime();
        if (expireTime == null || expireTime.trim().isEmpty()) {
            return true;
        }
        try {
            long expireSecs = Long.parseLong(expireTime);
            return expireSecs <= 0 || expireSecs > nowSecs;
        } catch (NumberFormatException e) {
            log.warn("item:{} has invalid expireTime:{}, filtered", item.getId(), expireTime);
            return false;
        }
    }
}
