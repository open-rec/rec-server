package com.openrec.config;

import org.springframework.boot.jackson.JacksonMixin;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.openrec.proto.model.Event;

/** Accept the SDK field name alongside the JavaBean name without changing response serialization. */
@JacksonMixin(Event.class)
abstract class EventJsonMixin {
    @JsonAlias("isLogin")
    abstract void setLogin(boolean login);
}
