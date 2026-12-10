package com.zhiguang.counter.schema;

/** 位图分片：把"谁对谁做了什么"的事实按用户 ID 分片存位图*/
public final class BitmapShard {
    /** 每个分片的位数：32768 位 = 4096 字节 = 4KB */
    public static final int CHUNK_SIZE = 32_768;
    /** 用户 ID → 分片号 */
    public static long chunkOf(long userId) {
        return userId / CHUNK_SIZE;
    }
    /** 用户 ID → 分片内的位偏移 */
    public static long bitOf(long userId) {
        return userId % CHUNK_SIZE;
    }
    private BitmapShard() {}
}