package com.openrec.service.redis;

import java.util.UUID;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.IfProfileValue;
import org.springframework.test.context.junit4.SpringRunner;

import com.openrec.RecServer;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = RecServer.class)
@IfProfileValue(name = "openrec.live.stores", value = "true")
public class RedisServiceTest {

    @Autowired
    private RedisService redisService;

    @Test
    public void writeReadAndDelete() {
        String key = "openrec-redis-it-" + UUID.randomUUID();
        try {
            redisService.addKv(key, "testV");
            Assert.assertEquals("testV", redisService.getV(key));
        } finally {
            redisService.removeK(key);
        }
        Assert.assertNull(redisService.getV(key));
    }
}
