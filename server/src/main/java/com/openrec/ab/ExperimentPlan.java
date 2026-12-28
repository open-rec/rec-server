package com.openrec.ab;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.openrec.proto.biz.recommend.RecommendReq;
import com.openrec.proto.biz.recommend.RecommendationContext;

/** A revision pins both runtime publications. Allocation stays stable across restarts and ordinary revisions. */
public record ExperimentPlan(String ab_id, int revision, String name, String scene, String placement, String attribute,
    String value, int trafficBps, int bWeightBps, Arm a, Arm b, boolean promoted) {

    public record Arm(String runtime, String version, String checksum) {
        public Arm {
            if (runtime == null || !runtime.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || version == null
                || version.isBlank() || checksum == null || checksum.isBlank())
                throw new IllegalArgumentException("invalid runtime reference");
        }
    }

    public ExperimentPlan {
        if (!RecommendationContext.isValidAbId(ab_id) || revision < 1 || name == null || name.isBlank()
            || name.length() > 80 || scene == null || !scene.matches("[A-Za-z0-9_-]{1,64}")
            || !"guess".equals(placement) || a == null || b == null || trafficBps < 1 || trafficBps > 10000
            || bWeightBps < 1 || bWeightBps >= 10000)
            throw new IllegalArgumentException("invalid experiment plan");
        attribute = Objects.requireNonNullElse(attribute, "");
        value = Objects.requireNonNullElse(value, "");
        if (attribute.isEmpty() != value.isEmpty() || (!attribute.isEmpty()
            && (!attribute.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || value.isBlank() || value.length() > 128
                || Set.of("targetType", "ab", "placement", "ab_id", "group_id").contains(attribute))))
            throw new IllegalArgumentException("invalid audience");
    }

    boolean sameAllocation(ExperimentPlan other) {
        return ab_id.equals(other.ab_id) && revision == other.revision && scene.equals(other.scene)
            && placement.equals(other.placement) && attribute.equals(other.attribute) && value.equals(other.value)
            && trafficBps == other.trafficBps && bWeightBps == other.bWeightBps && a.equals(other.a)
            && b.equals(other.b) && promoted == other.promoted;
    }

    public boolean overlaps(ExperimentPlan other) {
        return scene.equals(other.scene) && placement.equals(other.placement)
            && (attribute.isEmpty() || !attribute.equals(other.attribute) || value.equals(other.value));
    }

    public boolean eligible(RecommendReq req) {
        Map<String, Object> params = req.getParams();
        return scene.equals(req.getScene()) && params != null && placement.equals(params.get("placement"))
            && req.getUserId() != null && !req.getUserId().isBlank()
            && (attribute.isEmpty() || value.equals(params.get(attribute)));
    }

    public String group(String user, boolean preview) {
        if (promoted)
            return "B";
        if (!preview && bucket("traffic", user) >= trafficBps)
            return null;
        return bucket("arm", user) < bWeightBps ? "B" : "A";
    }

    private int bucket(String namespace, String user) {
        byte[] bytes = digest("v1\0" + namespace + "\0" + ab_id + "\0item\0" + scene + "\0" + placement + "\0" + user);
        return Integer.remainderUnsigned(ByteBuffer.wrap(bytes).getInt(), 10000);
    }

    static byte[] digest(String input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
