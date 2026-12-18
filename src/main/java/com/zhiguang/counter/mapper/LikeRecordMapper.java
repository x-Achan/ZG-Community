package com.zhiguang.counter.mapper;

import com.zhiguang.counter.mapper.dto.LikeRecordRow;
import com.zhiguang.counter.mapper.dto.PostCountRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 点赞/收藏明细表访问。
 */
@Mapper
public interface LikeRecordMapper {

    /** 单帖计数：从真相源算出真实数量（懒重建用） */
    long countByPostAndType(@Param("postId") long postId, @Param("type") String type);
    /** 单帖查出所有点赞/收藏用户：位图丢失时按 chunk 重建用 */
    List<Long> findUserIdsByPostAndType(@Param("postId") long postId, @Param("type") String type);
    /** 批量计数：一次 GROUP BY 拿回多个帖子的计数 */
    List<PostCountRow> countByPostIdsAndType(@Param("postIds") List<Long> postIds,
                                             @Param("type") String type);
    /** 批量查询：这批帖子中，该用户点过赞/收藏的有哪些*/
    List<Long> findPostIdsByUserAndType(@Param("userId") long userId,
                                        @Param("postIds") List<Long> postIds,
                                        @Param("type") String type);
    /** 批量插入点赞明细（写聚合落库用）：一次多值 INSERT 替 N 次单条 INSERT */
    int batchInsertIgnore(@Param("rows") List<LikeRecordRow> rows);
    /** 批量取消点赞 */
    int batchDelete(@Param("rows") List<LikeRecordRow> rows);


}
