package com.openrec.graph;

import com.openrec.proto.biz.recommend.RecommendReq;

public interface RecParams {

    String SCENE = "scene";
    String SIZE = "size";
    String USER_ID = "userId";
    String DEVICE_ID = "deviceId";
    String SESSION_ID = "sessionId";
    String ITEM_IDS = "itemIds";
    String TYPE = "type";
    /** Natural-language trigger used by text and title-vector recall. */
    String QUERY = "query";
    /** Dense representation of the current request query. */
    String QUERY_EMBEDDING = "queryEmbedding";

    /** Keep the request used for routing and attribution authoritative for every node. */
    static void bind(GraphEngine engine, RecommendReq request, boolean preview) {
        if (request.getParams() != null)
            request.getParams().forEach(engine::addParam);
        engine.addParam(USER_ID, request.getUserId());
        engine.addParam(SCENE, request.getScene());
        engine.addParam(SIZE, request.getSize());
        engine.addParam(DEVICE_ID, request.getDeviceId());
        engine.addParam(SESSION_ID, request.getSessionId());
        engine.addParam(ITEM_IDS, request.getItemIds());
        engine.addParam(TYPE, request.getType());
        engine.addParam("targetType", request.getTargetType());
        engine.addParam("debug", request.isDebug());
        engine.addParam("params", request.getParams());
        engine.addParam("_openrecPreview", preview);
    }
}
