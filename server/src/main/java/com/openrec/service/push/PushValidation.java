package com.openrec.service.push;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.openrec.proto.biz.push.AbstractPushReq;
import com.openrec.proto.biz.push.PushCmd;
import com.openrec.proto.model.Event;
import com.openrec.proto.model.Item;
import com.openrec.proto.model.User;

/** Validate the complete batch before either backend performs its first write. */
final class PushValidation {
    private PushValidation() {}

    static <T> List<T> records(AbstractPushReq<T> request) {
        if (request == null || request.getCmd() == null)
            throw invalid("push command is required");
        if (request.getData() == null || request.getData().isEmpty())
            throw invalid("push data is required");
        for (T record : request.getData()) {
            if (record == null)
                throw invalid("null push record");
            if (record instanceof User user)
                require(user.getId(), "user id");
            if (record instanceof Item item)
                require(item.getId(), "item id");
            if (record instanceof Event event) {
                require(event.getUserId(), "event user id");
                require(event.getItemId(), "event item id");
                require(event.getScene(), "event scene");
                require(event.getType(), "event type");
                if (request.getCmd() != PushCmd.DELETE) {
                    try {
                        Long.parseLong(event.getTime());
                        if ("dislike".equalsIgnoreCase(event.getType()))
                            DislikeRules.parse(event.getValue());
                    } catch (IllegalArgumentException ex) {
                        throw invalid("invalid event time or dislike value");
                    }
                }
            }
        }
        return request.getData();
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank())
            throw invalid(name + " is required");
    }

    static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
