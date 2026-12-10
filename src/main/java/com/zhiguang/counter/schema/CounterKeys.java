package com.zhiguang.counter.schema;

import com.zhiguang.counter.model.CounterType;
public final class CounterKeys {
    private CounterKeys() {}

    /** 已缓存计数器的索引集合：成员形如 "12345:like"。用于对账抽样，避免 KEYS/SCAN 全库扫描。 */
    public static final String INDEX = "cnt:index";

    /** 通用格式：cnt:{实体类型}:{实体ID}:{指标} */
    public static String count(String entityType, String entityId, CounterType type) {
        return "cnt:" + entityType + ":" + entityId + ":" + type.value();
    }

    /** 知文维度计数键：cnt:knowpost:{postId}:like */
    public static String knowpost(long postId, CounterType type) {
        return count("knowpost", String.valueOf(postId), type);
    }

    /** 索引条目：postId:type */
    public static String indexEntry(long postId, CounterType type) {
        return postId + ":" + type.value();
    }

    /** 位图事实层键：bm:{metric}:{etype}:{eid}:{chunk} */
    public static String bitmap(String metric, String entityType, String entityId, long chunk) {
        return "bitmap:" + entityType + ":" + entityId + ":" + metric + ":" + chunk;
    }
}
