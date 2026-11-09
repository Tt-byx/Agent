-- =============================================
-- 2026-11-09 · 会话摘要持久化
--
-- 背景：摘要原先是 Redis 里的一个 String（memory:short:{sessionId}:summary，TTL 24h）。
-- 短期记忆改成「Redis 热缓存 + MySQL 持久底座」后，摘要必须同样落库，否则：
--   用户今天聊了 30 轮（滑窗 10 轮 + 摘要压缩前 20 轮），三天后回来，
--   摘要已过期 → 只剩最近 10 轮，前 20 轮彻底消失。
--
-- 为什么单独建表而不是给 conversation 加列：
--   MySQL 8 的 ADD COLUMN 不支持 IF NOT EXISTS，加列必须手动 ALTER 且无法幂等重跑；
--   新表用 CREATE TABLE IF NOT EXISTS 可以反复执行，迁移风险为零。
--
-- 一个会话一份摘要（累积重写），所以 session_id 直接做主键。
-- =============================================

USE scenic_ai;

CREATE TABLE IF NOT EXISTS `conversation_summary` (
    `session_id` VARCHAR(64) NOT NULL COMMENT '会话ID（主键，一个会话一份摘要）',
    `summary`    TEXT        NOT NULL COMMENT '累积摘要：每次滑窗溢出后，基于旧摘要 + 新 drain 的消息重写',
    `updated_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`session_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='会话摘要（真相源，Redis 只是缓存）';
