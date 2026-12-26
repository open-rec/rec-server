package com.openrec.service.push;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import com.openrec.proto.biz.push.EventReq;
import com.openrec.proto.biz.push.ItemReq;
import com.openrec.proto.biz.push.UserReq;
import com.openrec.proto.model.Event;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.User;
import com.openrec.service.kafka.KafkaService;

@Service
@Profile("cluster")
public class PushKafkaService implements PushService {

    @Autowired
    private KafkaService kafkaService;

    @Autowired
    private EventItemContextEnricher eventItemContextEnricher;

    @Override
    public void pushItem(ItemReq itemReq) {
        for (Item item : PushValidation.records(itemReq)) {
            kafkaService.writeItem(itemReq.getCmd(), item);
        }
    }

    @Override
    public void pushUser(UserReq userReq) {
        for (User user : PushValidation.records(userReq)) {
            kafkaService.writeUser(userReq.getCmd(), user);
        }
    }

    @Override
    public void pushEvent(EventReq eventReq) {
        var events = PushValidation.records(eventReq);
        if (eventReq.getCmd() == com.openrec.proto.biz.push.PushCmd.DELETE) {
            throw PushValidation.invalid("event DELETE is not supported");
        }
        for (Event event : events) {
            eventItemContextEnricher.enrich(event);
            kafkaService.writeEvent(eventReq.getCmd(), event);
        }
    }
}
