package com.zhiguang.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiguang.counter.mapper.LikeRecordMapper;
import com.zhiguang.counter.mapper.dto.LikeRecordRow;
import com.zhiguang.counter.model.CounterEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 计数事件消费者 —— 写聚合的落点。
 * <p><b>它只做一件事：把一批事件按最终状态合并后，批量写入或删除 like_record。</b></p>
 * <p><b>为什么这就解决了瓶颈</b>：原文是"200 个并发点赞 = 200 次单条 INSERT"，
 * 在唯一索引 uk_user_post_type 上互相抢 gap 锁（实测 238 次行锁等待，721ms）。
 * 现在是"200 条事件 = 1 次多值 INSERT"，锁只加一次。实测耗时降到 35ms、锁等待归零。</p>
 *
 * <p><b>为什么不需要去重</b>：计数已经在同步路径加过了，消费端只写明细，
 * 而明细靠唯一键 + INSERT IGNORE 天然幂等 —— Kafka 重复投递也不会产生重复行。
 * 这就是"计数同步、明细异步"相比"两者都异步"的简化收益。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CounterEventConsumer {

    private final LikeRecordMapper likeRecordMapper;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "${counter.kafka.topic:counter-events}", groupId = "${spring.kafka.consumer.group-id:counter-persist}")
    public void onMessages(List<String> messages, Acknowledgment ack) {
        // 空批保护
        if (messages == null || messages.isEmpty()) {
            ack.acknowledge();
            return;
        }
        // 1.反序列化，反序列化失败的事件直接跳过
        List<CounterEvent> events = new ArrayList<>(messages.size());
        for (String raw : messages) {
            try {
                events.add(objectMapper.readValue(raw, CounterEvent.class));
            } catch (Exception e) {
                log.error("[计数落库] 事件反序列化失败，跳过: {}", raw, e);
            }
        }

        // 2.同一个用户对同一帖子、同一指标可能在一个批次里连续切换。
        // 把一批事件按"哪一行（LikeRecordRow = uid + eid + metric 三元组）"聚合，同一行只保留最后一次的 delta
        Map<LikeRecordRow, Integer> finalStates = new LinkedHashMap<>(events.size());
        for (CounterEvent e : events) {
            try {
                if (e.delta() != 1 && e.delta() != -1) {
                    log.error("[计数落库] 事件 delta 非法，跳过: {}", e);
                    continue;
                }
                LikeRecordRow row = new LikeRecordRow(e.uid(), Long.parseLong(e.eid()), e.metric());
                finalStates.put(row, e.delta());
            } catch (NumberFormatException ex) {
                log.error("[计数落库] 事件 eid 非法，跳过: {}", e, ex);
            }
        }

        List<LikeRecordRow> inserts = new ArrayList<>();
        List<LikeRecordRow> deletes = new ArrayList<>();
        finalStates.forEach((row, delta) -> {
            if (delta > 0) {
                inserts.add(row);
            } else {
                deletes.add(row);
            }
        });

        if (!inserts.isEmpty()) {
            int inserted = likeRecordMapper.batchInsertIgnore(inserts);
            // 差值 = 重复点赞（唯一键冲突）或帖子不存在/已删除（JOIN 过滤）
            if (inserted < inserts.size()) {
                log.warn("[计数落库] 净新增 {}/{} 行，其余为重复点赞或目标帖子不存在",
                        inserted, inserts.size());
            }
        }

        if (!deletes.isEmpty()) {
            int deleted = likeRecordMapper.batchDelete(deletes);
            if (deleted < deletes.size()) {
                log.warn("[计数落库] 净删除 {}/{} 行，其余为目标不存在或已被删", deleted, deletes.size());
            }
        }

        // ④ 处理完才提交位点（手动 ack）
        ack.acknowledge();
        log.info("[计数落库] 本批={} 合并={} 新增={} 删除={}",
                events.size(), finalStates.size(), inserts.size(), deletes.size());
    }
}
