package com.scenic.ai.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link IdentityResolver.Identity#memoryKey()} 的归属键测试。
 *
 * <p><b>这个测试锁的是什么</b>：2026-11-09 删掉了「无可信身份时退化为 sessionId」这一级。
 * 删除的理由不是「没用」，而是它同时踩了两条线：
 *
 * <ol>
 *   <li><b>安全</b>：{@code sessionId} 是 {@code ChatRequest} 里的客户端字段（只校验字符集），
 *       而匿名会话的 {@code user_id} 为 null、{@code assertConversationOwnership} 直接放行 ——
 *       于是「指定别人的 sessionId」就能读到对方会话写下的长期偏好，与 B5（伪造 visitorId）
 *       是同一类问题。</li>
 *   <li><b>有效性</b>：前端 sessionId 只存内存（{@code stores/chat.js} 里 {@code ref(null)}），
 *       刷新即丢；客户端不传时服务端每次生成新 UUID。写进这个键的偏好下次基本召回不到，
 *       纯属白烧一次 embedding 调用。</li>
 * </ol>
 *
 * <p>所以现在的约定是：<b>拿不到可信身份就返回 null，长期记忆明确关闭</b>，
 * 而不是发明一个假身份。这与另外两条链路一致 ——
 * {@link IdentityResolver.Identity#rateLimitKey()} 返 null 由调用方退 IP，
 * {@link IdentityResolver.Identity#idempotencyScope()} 返 null 表示「放弃幂等」（D17）。
 *
 * <p>测试只碰 record 本身（纯函数，无 Spring 上下文），跑得快且不会因为环境变化而假绿。
 */
class IdentityResolverTest {

    @Test
    @DisplayName("登录用户：user:{id}")
    void loggedInUser() {
        IdentityResolver.Identity identity = new IdentityResolver.Identity(42L, null);

        assertEquals("user:42", identity.memoryKey());
        assertTrue(identity.isLoggedIn());
        assertFalse(identity.isGuest());
        assertFalse(identity.isAnonymous());
    }

    @Test
    @DisplayName("游客：原样返回 visitorId，不加前缀（历史数据兼容）")
    void guestKeepsRawVisitorId() {
        IdentityResolver.Identity identity =
                new IdentityResolver.Identity(null, "guest-51007d0a20f8453b");

        // 关键：**不能**加 "visitor:" 前缀 —— pgvector 里存量记忆的 memory_key
        // 就是裸的 guest-xxx，加前缀会让所有历史偏好瞬间读不到。
        assertEquals("guest-51007d0a20f8453b", identity.memoryKey());
        assertTrue(identity.isGuest());
        assertFalse(identity.isLoggedIn());
    }

    @Test
    @DisplayName("匿名：返回 null（长期记忆关闭），绝不退化成 sessionId")
    void anonymousReturnsNull() {
        IdentityResolver.Identity identity = new IdentityResolver.Identity(null, null);

        // 这是本次删除的那一级。返回 null 后：
        //   LongTermMemory.remember / recall 的入口守卫直接 return（不写不读）
        //   MemoryTools 明确提示「无法识别游客身份，偏好未保存」
        // 而短期记忆/摘要按 sessionId 读写，不受影响 —— 删的只是跨会话偏好。
        assertNull(identity.memoryKey());
        assertTrue(identity.isAnonymous());
        assertFalse(identity.isLoggedIn());
        assertFalse(identity.isGuest());
    }

    @Test
    @DisplayName("同时有 userId 和 visitorId 时，登录身份优先")
    void userIdWinsOverVisitorId() {
        IdentityResolver.Identity identity = new IdentityResolver.Identity(7L, "guest-abc");

        // 正常流程里这两个字段是互斥的（resolve 时登录就忽略游客凭证），
        // 这里只是防止将来有人手工构造出两者皆有的对象。
        assertEquals("user:7", identity.memoryKey());
    }

    @Test
    @DisplayName("三条链路对「无可信身份」的处理一致：全部返回 null")
    void allScopesAgreeOnAnonymous() {
        IdentityResolver.Identity anonymous = new IdentityResolver.Identity(null, null);

        // 记忆：null = 长期记忆关闭
        assertNull(anonymous.memoryKey());
        // 限流：null = 调用方退化到 IP（ChatController#resolveRateLimitSubject）
        assertNull(anonymous.rateLimitKey());
        // 幂等：null = 放弃幂等，绝不能退化到某个共享默认值（D17）
        assertNull(anonymous.idempotencyScope());

        // 维度标签必须给一个具体值，因为它是 metrics label（取值基数必须很小）
        assertEquals("ip", anonymous.rateLimitDimension());
    }
}
