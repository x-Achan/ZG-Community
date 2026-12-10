package com.zhiguang.relation.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface OutboxMapper {
    /**
     * 写入一条待投递事件。
     * <p>id 由数据库自增生成，所以这里不传。</p>
     * @param aggregateType 聚合类型，如 following
     * @param aggregateId   聚合 ID（following 行 id），可为空
     * @param type          事件类型，如 FollowCreated
     * @param payload       事件体（JSON 字符串）
     */
    int insert(@Param("aggregateType") String aggregateType,
               @Param("aggregateId") Long aggregateId,
               @Param("type") String type,
               @Param("payload") String payload);
}