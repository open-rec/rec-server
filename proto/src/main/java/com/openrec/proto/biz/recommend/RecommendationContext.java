package com.openrec.proto.biz.recommend;

import java.util.regex.Pattern;

import lombok.Data;

/** Server-selected list identity. Clients echo traceId, requestId and original one-based positions on feedback. */
@Data
public class RecommendationContext {
    private static final Pattern AB_ID = Pattern.compile("[0-9a-f]{8}|EX-[0-9a-f]{32}");

    /** Existing experiments retain their original ID for stable assignment and attribution. */
    public static boolean isValidAbId(String id) {
        return id != null && AB_ID.matcher(id).matches();
    }

    private String traceId;
    private String requestId;
    private String targetType;
    private String scene;
    private String placement;
    private String ab_id;
    private Integer revision;
    private String group_id;
    private String runtime;
    private String graphVersion;
    private String checksum;
    private String source;
    private boolean degraded;
    private boolean timedOut;
}
