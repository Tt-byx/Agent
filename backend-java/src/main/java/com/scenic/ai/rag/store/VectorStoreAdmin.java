package com.scenic.ai.rag.store;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PreDestroy;

/**
 * Wave 2 · 向量库运维通道（直连 PostgreSQL）。
 *
 * 为什么需要它：LangChain4j 的 {@code EmbeddingStore} 只暴露「写入 / 按过滤条件删除 / 相似度检索」，
 * 拿不到「某个文档当前有哪些向量 ID」、「某文档实际存了多少条」这类**对账与快照**信息。
 * 而 Wave 2 的两件事都要用到：
 *
 *   1. **先把新向量写进去、再按旧 ID 精确删除**（替代原先「先删后写」的不可逆流程，见 B2）；
 *   2. **对账**：比对业务表记录的 chunk 数与向量库实际条数，发现「删了没写」这类残缺状态。
 *
 * 连接采用独立的 Hikari 小池，且 **Hikari 是懒连接的** —— pgvector 没启动时不影响应用启动，
 * 与该模块其它组件（向量库 bean 标 @Lazy）的容错原则保持一致。
 */
@Component
@Slf4j
public class VectorStoreAdmin {

    private final JdbcTemplate jdbcTemplate;
    private final HikariDataSource dataSource;
    private final String table;

    public VectorStoreAdmin(@Value("${pgvector.host}") String host,
                            @Value("${pgvector.port:5432}") int port,
                            @Value("${pgvector.database}") String database,
                            @Value("${pgvector.user}") String user,
                            @Value("${pgvector.password}") String password,
                            @Value("${pgvector.table:scenic_embeddings}") String table) {
        this.table = table;

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + database);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.setPoolName("pgvector-admin");
        config.setInitializationFailTimeout(-1);   // 跳过启动时的连接检查（pgvector 没起来也能启动应用）
        this.dataSource = new HikariDataSource(config);
        this.jdbcTemplate = new JdbcTemplate(dataSource);

        log.info("[VECTOR-ADMIN] 向量库运维通道就绪：{}:{}/{}（table={}）", host, port, database, table);
    }

    /**
     * 某文档当前的向量 ID 快照。
     * 用于「先写新后删旧」：写入前先记下旧 ID，写入成功后按这些 ID 精确删除，
     * 这样新旧数据不会互相误删。
     */
    public List<String> findEmbeddingIds(long docId) {
        try {
            List<String> ids = jdbcTemplate.queryForList(
                    "SELECT embedding_id::text FROM " + table + " WHERE metadata->>'doc_id' = ?",
                    String.class, String.valueOf(docId));
            return new ArrayList<>(ids);
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("[VECTOR-ADMIN] 查询文档 {} 的向量 ID 失败（按「无旧数据」处理）: {}", docId, e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 按 doc_id 统计向量条数 —— 对账用 */
    public Map<Long, Long> countByDocId() {
        Map<Long, Long> result = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT metadata->>'doc_id' AS doc_id, count(*) AS cnt FROM " + table
                            + " WHERE metadata->>'doc_id' IS NOT NULL GROUP BY 1");
            for (Map<String, Object> row : rows) {
                try {
                    result.put(Long.valueOf(String.valueOf(row.get("doc_id"))),
                            ((Number) row.get("cnt")).longValue());
                } catch (NumberFormatException ignored) {
                    // doc_id 非数字（历史脏数据）跳过
                }
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("[VECTOR-ADMIN] 按文档统计向量条数失败: {}", e.getMessage());
            throw new IllegalStateException("向量库不可用：" + e.getMessage(), e);
        }
        return result;
    }

    /** 全表条数 */
    public long countAll() {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    /** 向量库是否可达（对账/健康检查用） */
    public boolean isReachable() {
        try {
            countAll();
            return true;
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            return false;
        }
    }

    /**
     * Wave 4 · 通用：某表的条目数（不限于知识库向量表，语义缓存表也用）
     */
    public long countTable(String tableName) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + tableName, Long.class);
        return count == null ? 0 : count;
    }

    /**
     * Wave 4 · 通用：按时间字段清理最旧条目，保留 keepCount 条。
     * 用于给语义缓存做**容量上限**（近似的 LRU：按写入时间淘汰）。
     * 没有时间字段的历史条目视为最旧、优先清理（`NULLS FIRST`）。
     *
     * @return 实际删除条数
     */
    public int deleteOldestEntries(String tableName, String timestampKey, int keepCount) {
        long total = countTable(tableName);
        long excess = total - keepCount;
        if (excess <= 0) {
            return 0;
        }
        // timestampKey 是内部常量（非用户输入），此处拼接无注入风险
        int deleted = jdbcTemplate.update(
                "DELETE FROM " + tableName + " WHERE embedding_id IN ("
                        + "SELECT embedding_id FROM " + tableName
                        + " ORDER BY (metadata->>'" + timestampKey + "') ASC NULLS FIRST LIMIT ?)",
                excess);
        log.info("[VECTOR-ADMIN] 表 {} 超出容量上限，已清理最旧 {} 条", tableName, deleted);
        return deleted;
    }

    /**
     * 2026-10-29（D18）· 按 metadata 某个键统计条数。
     *
     * <p>长期记忆（{@code visitor_memory} 表）需要「这个游客存了多少条偏好」，
     * 而 {@code EmbeddingStore} 只暴露「写 / 按条件删 / 相似度检索」，
     * 拿不到这种聚合信息 —— 所以走这条直连通道。
     *
     * <p>{@code key} 是内部常量（非用户输入），此处拼接无注入风险，与
     * {@link #deleteOldestEntries} 的处理方式保持一致。
     */
    public long countByMetadata(String tableName, String key, String value) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + tableName + " WHERE metadata->>'" + key + "' = ?",
                Long.class, value);
        return count == null ? 0 : count;
    }

    /**
     * 2026-10-29（D18）· 在某个 metadata 分组内，按时间字段淘汰最旧条目。
     *
     * <p>与 {@link #deleteOldestEntries} 的区别是**带分组条件**：
     * 长期记忆的容量上限是「每个游客 N 条」，不是「全表 N 条」，
     * 所以必须限定 {@code memory_key}。
     *
     * @param filterKey   分组键（如 {@code memory_key}）
     * @param filterValue 分组值（如 {@code guest-xxx}）
     * @param timestampKey 时间字段（如 {@code created_at}），无该字段的历史条目按最旧处理
     * @param keepCount   该分组保留多少条
     * @return 实际删除条数
     */
    public int deleteOldestByMetadata(String tableName, String filterKey, String filterValue,
                                      String timestampKey, int keepCount) {
        long total = countByMetadata(tableName, filterKey, filterValue);
        long excess = total - keepCount;
        if (excess <= 0) {
            return 0;
        }
        int deleted = jdbcTemplate.update(
                "DELETE FROM " + tableName + " WHERE embedding_id IN ("
                        + "SELECT embedding_id FROM " + tableName
                        + " WHERE metadata->>'" + filterKey + "' = ?"
                        + " ORDER BY (metadata->>'" + timestampKey + "') ASC NULLS FIRST LIMIT ?)",
                filterValue, excess);
        log.info("[VECTOR-ADMIN] 表 {} 分组 {}={} 超出上限，已清理最旧 {} 条",
                tableName, filterKey, filterValue, deleted);
        return deleted;
    }

    // ─────────────────────── 2026-12-10 · 长期记忆读出口（方案 §4.4） ───────────────────────

    /**
     * 一条落库记录（只读投影）。
     *
     * @param id        向量主键 {@code embedding_id}（uuid 字符串）
     * @param text      原文（长期记忆里就是那条偏好）
     * @param createdAt 时间字段原值（长期记忆存的是 epoch 毫秒字符串），可能为 null（历史数据）
     */
    public record StoredEntry(String id, String text, String createdAt) {}

    /**
     * 按 metadata 分组列出全部条目，按时间字段倒序。
     *
     * <p><b>为什么不用 {@code EmbeddingStore.search}：</b>检索是按**相似度**取 top-k，
     * 而「我的偏好」页面要的是「这个人的全部偏好，最新的在前」——
     * 传什么 query 都不对：传空字符串会得到一堆随机结果，传固定的「兴趣偏好」
     * 又会让与这句话不像的偏好永远显示不出来。这是查询语义的问题，不是参数问题，
     * 所以只能走这条直连通道（与 {@code countByMetadata} 是同一个理由）。
     *
     * <p><b>为什么按字符串排序而不是 {@code ::bigint}：</b>{@code created_at} 存的是
     * 13 位 epoch 毫秒（定长），字典序等价于数值序；强转 bigint 遇到历史脏数据
     * （非法值/NULL）会直接抛错，把「能看一部分」变成「一条都看不到」。
     *
     * <p>{@code key}/{@code timestampKey} 均为内部常量（非用户输入），拼接无注入风险，
     * 与 {@link #deleteOldestByMetadata} 的处理保持一致。
     */
    public List<StoredEntry> listByMetadata(String tableName, String filterKey, String filterValue,
                                           String timestampKey) {
        List<StoredEntry> entries = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT embedding_id::text AS id, text AS text, metadata->>'" + timestampKey
                            + "' AS ts FROM " + tableName
                            + " WHERE metadata->>'" + filterKey + "' = ?"
                            + " ORDER BY metadata->>'" + timestampKey + "' DESC NULLS LAST",
                    filterValue);
            for (Map<String, Object> row : rows) {
                entries.add(new StoredEntry(
                        row.get("id") == null ? null : String.valueOf(row.get("id")),
                        row.get("text") == null ? "" : String.valueOf(row.get("text")),
                        row.get("ts") == null ? null : String.valueOf(row.get("ts"))));
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            // 记忆是「增强」不是「必需」：列表读不出来时返回空，让页面显示「还没有偏好」，
            // 而不是把整个「我的」页打成 500
            log.warn("[VECTOR-ADMIN] 按 metadata 列出 {} 失败（降级为空列表）: {}",
                    tableName, e.getMessage());
            return new ArrayList<>();
        }
        return entries;
    }

    /**
     * 按向量主键删除**且**限定 metadata 分组。
     *
     * <p>第二个条件不是冗余的：只按 {@code embedding_id} 删，等于「知道 id 就能删别人的记忆」——
     * 虽然 id 是 uuid 猜不到，但把归属校验交给 SQL 一次做完，比在 Java 层
     * 「先查再删」（两次往返之间还有竞态）更可靠。
     *
     * @return 是否真的删掉了一条
     */
    public boolean deleteById(String tableName, String filterKey, String filterValue, String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        String key = id.strip();
        if (!isUuid(key)) {
            // embedding_id 是 uuid 列：非法值直接当「不存在」，
            // 否则 PostgreSQL 会抛 invalid input syntax，把 400 变成 500
            return false;
        }
        try {
            int deleted = jdbcTemplate.update(
                    "DELETE FROM " + tableName
                            + " WHERE embedding_id = ?::uuid AND metadata->>'" + filterKey + "' = ?",
                    key, filterValue);
            return deleted > 0;
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("[VECTOR-ADMIN] 删除 {} 条目 {} 失败: {}", tableName, key, e.getMessage());
            return false;
        }
    }

    private boolean isUuid(String value) {
        try {
            java.util.UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @PreDestroy
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
