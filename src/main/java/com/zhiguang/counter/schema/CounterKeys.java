package com.zhiguang.counter.schema;

import com.zhiguang.counter.model.CounterType;
public final class CounterKeys {
    private CounterKeys() {}

    /** 已缓存计数器的索引 ZSet：member=postId:type，score=最近登记/对账时间，对账按 score 升序轮询 */
    public static final String INDEX = "cnt:index";

    /** 索引条目：postId:type */
    public static String indexEntry(long postId, CounterType type) {
        return postId + ":" + type.value();
    }

    /** 知文维度计数键：cnt:knowpost:{postId}:like */
    public static String knowpost(long postId, CounterType type) {
        return "cnt:" + "knowpost" + ":" + postId + ":" + type.value();
    }

    /** 位图分片键：bitmap:{etype}:{eid}:{metric}:{chunk} */
    public static String bitmap(String metric, String entityType, String entityId, long chunk) {
        return "bitmap:" + entityType + ":" + entityId + ":" + metric + ":" + chunk;
    }

    /** 位图已加载标记：bm:ready:{etype}:{eid}:{metric} */
    public static String bitmapReady(String entityType, String entityId, String metric) {
        return "bm:ready:" + entityType + ":" + entityId + ":" + metric;
    }
}
