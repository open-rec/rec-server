package com.openrec.service.push;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.test.util.ReflectionTestUtils;

import com.openrec.proto.biz.push.EventReq;
import com.openrec.proto.biz.push.ItemReq;
import com.openrec.proto.biz.push.PushCmd;
import com.openrec.proto.model.Event;
import com.openrec.proto.model.Item;
import com.openrec.service.redis.RedisService;

@RunWith(MockitoJUnitRunner.class)
public class PushRedisServiceTest {

    @Mock
    private RedisService redisService;

    private PushRedisService service;

    @Before
    public void setUp() {
        service = new PushRedisService();
        ReflectionTestUtils.setField(service, "redisService", redisService);
    }

    private Item item(String id, String scene, String pubTime) {
        Item item = new Item();
        item.setId(id);
        item.setScene(scene);
        item.setPubTime(pubTime);
        item.setStatus(1);
        return item;
    }

    @Test
    public void upsertOnlyWritesLastRedisEntity() {
        Item newItem = item("item-1", "scene-1", "20");
        ItemReq request = new ItemReq();
        request.setCmd(PushCmd.UPDATE);
        request.setData(Arrays.asList(item("item-1", "old", "10"), newItem));
        service.pushItem(request);
        verify(redisService).addKvs(Collections.singletonMap("item:{item-1}", newItem));
        verify(redisService, never()).addZSets(org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    public void idOnlyDeleteRemovesEntity() {
        ItemReq request = new ItemReq();
        request.setCmd(PushCmd.DELETE);
        request.setData(Collections.singletonList(item("item-1", null, null)));
        service.pushItem(request);
        verify(redisService).removeKs(Collections.singletonList("item:{item-1}"));
    }

    @Test
    public void standaloneAcceptsAnEntityWithoutPublicationTime() {
        ItemReq request = new ItemReq();
        Item entity = item("item-1", "home", null);
        request.setData(Collections.singletonList(entity));
        service.pushItem(request);
        verify(redisService).addKvs(Collections.singletonMap("item:{item-1}", entity));
        org.mockito.Mockito.verifyNoMoreInteractions(redisService);
    }

    @Test
    public void deleteEventRemovesItemsFromTheCorrectEventKey() {
        Event first = new Event();
        first.setUserId("user-1");
        first.setScene("scene-1");
        first.setType("click");
        first.setItemId("item-1");
        Event second = new Event();
        second.setUserId("user-1");
        second.setScene("scene-1");
        second.setType("click");
        second.setItemId("item-2");

        EventReq request = new EventReq();
        request.setCmd(PushCmd.DELETE);
        request.setData(Arrays.asList(first, second));
        service.pushEvent(request);

        verify(redisService).removeZSetValues(eq("event:{user-1}:scene-1:click"),
            eq(Arrays.asList("item-1", "item-2")));
    }
}
