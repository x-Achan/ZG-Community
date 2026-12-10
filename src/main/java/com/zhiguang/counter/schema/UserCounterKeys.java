package com.zhiguang.counter.schema;

import com.zhiguang.counter.model.UserCounterType;

/** 用户维度计数的 Redis 键 例：{ucnt:10001:followings} */
public final class UserCounterKeys {
    private UserCounterKeys() {}
    /**我的关注量/粉丝量 */
    public static String user(long userId, UserCounterType type) {
        return "ucnt:" + userId + ":" + type.value();
    }
    /** 对账抽样索引（Set）*/
    public static final String INDEX = "ucnt:index";

    /** 索引条目：{@code userId:metric} */
    public static String indexEntry(long userId, UserCounterType type) {
        return userId + ":" + type.value();
    }
}