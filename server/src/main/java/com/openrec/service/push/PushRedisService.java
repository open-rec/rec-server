package com.openrec.service.push;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import com.openrec.proto.biz.push.AbstractPushReq;
import com.openrec.proto.biz.push.EventReq;
import com.openrec.proto.biz.push.ItemReq;
import com.openrec.proto.biz.push.PushCmd;
import com.openrec.proto.biz.push.UserReq;
import com.openrec.proto.model.Event;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.User;
import com.openrec.service.redis.RedisService;

@Service
@Profile("standalone")
public class PushRedisService implements PushService {

    private static final String USER_KEY = "user:{%s}";
    private static final String ITEM_KEY = "item:{%s}";
    @Autowired
    private com.openrec.ab.ExperimentFacts facts;

    private static final String EVENT_KEY = "event:{%s}:%s:%s";

    @Autowired
    private RedisService redisService;

    @Override
    public void pushItem(ItemReq request) {
        writeEntities(request, ITEM_KEY, Item::getId);
    }

    @Override
    public void pushUser(UserReq request) {
        writeEntities(request, USER_KEY, User::getId);
    }

    private <T> void writeEntities(AbstractPushReq<T> request, String pattern, Function<T, String> id) {
        List<T> records = PushValidation.records(request);
        Map<String, Object> values = records.stream().collect(
            Collectors.toMap(record -> String.format(pattern, id.apply(record)), record -> record, (a, b) -> b));
        if (request.getCmd() == PushCmd.DELETE) {
            redisService.removeKs(List.copyOf(values.keySet()));
        } else {
            redisService.addKvs(values);
        }
    }

    @Override
    public void pushEvent(EventReq eventReq) {
        List<Event> events = PushValidation.records(eventReq);
        if (eventReq.getCmd() == PushCmd.INSERT || eventReq.getCmd() == PushCmd.UPDATE) {
            for (Event event : events) {
                if ("dislike".equalsIgnoreCase(event.getType())) {
                    String key = String.format(EVENT_KEY, event.getUserId(), event.getScene(), event.getType());
                    double time = Double.valueOf(event.getTime());
                    for (String rule : DislikeRules.parse(event.getValue())) {
                        redisService.addZSet(key, rule, time);
                    }
                }
            }
            Map<String, Map<String, Double>> userEvents = events.stream()
                .filter(event -> !"dislike".equalsIgnoreCase(event.getType()))
                .collect(Collectors.groupingBy(
                    event -> String.format(EVENT_KEY, event.getUserId(), event.getScene(), event.getType()), Collectors
                        .toMap(event -> event.getItemId(), event -> Double.valueOf(event.getTime()), Double::max)));
            for (Map.Entry<String, Map<String, Double>> userEventEntry : userEvents.entrySet()) {
                redisService.addZSets(userEventEntry.getKey(), userEventEntry.getValue());
            }
            if (facts != null)
                events.forEach(facts::feedback);
        } else if (eventReq.getCmd() == PushCmd.DELETE) {
            Map<String,
                List<String>> eventItems = events.stream()
                    .collect(Collectors.groupingBy(
                        event -> String.format(EVENT_KEY, event.getUserId(), event.getScene(), event.getType()),
                        Collectors.mapping(Event::getItemId, Collectors.toList())));
            for (Map.Entry<String, List<String>> entry : eventItems.entrySet()) {
                redisService.removeZSetValues(entry.getKey(), entry.getValue());
            }
            if (facts != null)
                events.forEach(facts::retract);
        }
    }
}
