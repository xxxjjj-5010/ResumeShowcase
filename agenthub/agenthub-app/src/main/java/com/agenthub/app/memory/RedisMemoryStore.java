package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis 版的会话记忆存储：重启不失忆、多实例共享。
 *
 * <h2>与语义缓存相反的一个选择：这里容忍未知字段</h2>
 * 语义缓存解析失败时是"删掉重来"，因为缓存丢数据的代价是重算一次。
 * 会话记忆不同：它解析失败意味着<b>丢对话历史</b>，而历史是用户实际积累出来的东西，
 * 丢了无法补。所以这里显式关掉 {@code FAIL_ON_UNKNOWN_PROPERTIES}：
 * 灰度发布期间新旧版本同时读写同一个 key 时，新版本多写一个字段不应该让
 * 旧版本把整段历史判为损坏。宁可忽略一个不认识的字段，也不要丢用户的历史。
 *
 * <p>两个组件对同一个问题给出相反的答案，不是不一致，是<b>代价不对称</b>：
 * 一个是可再生的、一个不是。
 *
 * <h2>key 里必须有租户维度</h2>
 * 见 {@code SessionMemoryManager}：会话 ID 由客户端传入（或服务端生成的 UUID），
 * 两个租户偶然撞上同一个会话 ID 是完全可能的。key 里只有会话 ID 的话，
 * 撞上就意味着 A 租户的用户能看到 B 租户的对话历史 —— 这是安全事故，
 * 而它的触发条件（ID 碰撞）在测试环境里永远不会出现。
 */
public class RedisMemoryStore implements MemoryStore {

    private static final Logger log = LoggerFactory.getLogger(RedisMemoryStore.class);

    private static final String PREFIX = "mem:";

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final Duration ttl;

    /**
     * 不注入 Spring 那个 ObjectMapper：这里的 JSON 只在读写记忆的两端使用，
     * 不希望它被全局配置（命名策略、时间格式、是否写类型信息）改变形态。
     * 记忆一旦被用另一种配置写回，旧版本就读不出来了。
     */
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final AtomicBoolean warned = new AtomicBoolean();

    public RedisMemoryStore(StringRedisTemplate redis, String keyPrefix, Duration ttl) {
        if (redis == null) {
            throw new IllegalArgumentException("redis must not be null");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl 必须为正，收到 " + ttl);
        }
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        this.ttl = ttl;
    }

    @Override
    public Optional<ConversationMemory.State> load(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return Optional.empty();
        }
        // redis 的异常不在这里吞：由 SessionMemoryManager 兜住，并在日志里区分
        // "没有记忆"（正常）与"存储不可用"（要告警）。在这里静默返回 empty
        // 会把两者抹平成同一个结果，而它们的运维含义完全不同。
        String json = redis.opsForValue().get(key(sessionKey));
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            ConversationMemory.State state = mapper.readValue(json, ConversationMemory.State.class);
            return Optional.of(state);
        } catch (Exception e) {
            // 解析不了说明格式变了或数据坏了，留着它只会让每次读都白解析一遍。
            warnOnce("解析会话记忆（将删除该会话的历史）", e);
            try {
                redis.delete(key(sessionKey));
            } catch (RuntimeException ignored) {
                // 删不掉只影响性能，功能不受影响。
            }
            return Optional.empty();
        }
    }

    @Override
    public void save(String sessionKey, ConversationMemory.State state) {
        if (sessionKey == null || sessionKey.isBlank() || state == null) {
            throw new IllegalArgumentException("sessionKey/state 均不可为空");
        }
        String json;
        try {
            json = mapper.writeValueAsString(state);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 核心层的 State 全是 String / List / 基本类型，正常走不到这里。
            // 转成运行时异常让上层记录并降级，而不是静默丢弃这一轮历史。
            throw new IllegalStateException("会话记忆序列化失败 session=" + sessionKey, e);
        }
        redis.opsForValue().set(key(sessionKey), json, ttl);
    }

    @Override
    public void delete(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return;
        }
        try {
            redis.delete(key(sessionKey));
        } catch (RuntimeException e) {
            warnOnce("删除会话记忆", e);
        }
    }

    private String key(String sessionKey) {
        return keyPrefix + PREFIX + sessionKey;
    }

    private void warnOnce(String action, Exception e) {
        if (warned.compareAndSet(false, true)) {
            log.warn("{} 失败，该会话将退化为无历史（后续同类失败不再重复告警）: {}", action, e.toString());
        }
    }
}
