package com.scenic.ai.agent.core;

import com.scenic.ai.memory.ShortTermMemory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentLoop#selectWindow} 的裁剪规则测试。
 *
 * <p><b>为什么这个测试重要</b>：近期对话从「拼进 system 文本」改成「结构化消息数组」后，
 * 裁剪逻辑是唯一保留分支的地方 —— 丢错一条，模型就看不到刚才说过什么；
 * 丢错了边界，会留下一段「导游先说一句、没有提问」的历史。
 *
 * <p>测试用一个假的计数器（按给定长度返回 token），
 * 这样可以精确控制预算，也能验证「按内容而不是按条数裁剪」这个核心变化。
 */
class AgentContextWindowTest {

    /** 假计数器：每个字符算 1 token，让用例里的数字一眼能对上 */
    private static final ToIntFunction<String> PER_CHAR = String::length;

    private static ShortTermMemory.Turn user(String text) {
        return new ShortTermMemory.Turn("user", text);
    }

    private static ShortTermMemory.Turn assistant(String text) {
        return new ShortTermMemory.Turn("assistant", text);
    }

    @Test
    @DisplayName("预算充足：全部保留，顺序不变")
    void keepsEverythingWhenBudgetIsEnough() {
        List<ShortTermMemory.Turn> turns = List.of(
                user("aaaaa"), assistant("bbbbb"),
                user("ccccc"), assistant("ddddd"));

        List<ShortTermMemory.Turn> window = AgentLoop.selectWindow(turns, 1000, PER_CHAR);

        assertEquals(4, window.size());
        assertEquals("aaaaa", window.get(0).content());
        assertEquals("ddddd", window.get(3).content());
    }

    @Test
    @DisplayName("预算不足：从最旧的开始丢，保留最近的")
    void dropsOldestFirst() {
        List<ShortTermMemory.Turn> turns = List.of(
                user("aaaaaaaaaa"), assistant("aaaaaaaaaa"),   // 10 字 = 10 token
                user("bbbbbbbbbb"), assistant("bbbbbbbbbb"),
                user("cccccccccc"), assistant("cccccccccc"));

        // 25 token：装不下 3 条（30），装得下 2 条（20）
        List<ShortTermMemory.Turn> window = AgentLoop.selectWindow(turns, 25, PER_CHAR);

        assertEquals(2, window.size());
        assertEquals("cccccccccc", window.get(0).content());
        assertEquals("cccccccccc", window.get(1).content());
    }

    @Test
    @DisplayName("预算为 0：仍保留最近 1 轮（2 条），否则追问会失去指代对象")
    void alwaysKeepsLastRound() {
        List<ShortTermMemory.Turn> turns = List.of(
                user("a"), assistant("b"),
                user("那它门票多少钱"), assistant("成人票210元"));

        List<ShortTermMemory.Turn> window = AgentLoop.selectWindow(turns, 0, PER_CHAR);

        // 「至少最近 2 条」是硬保底：预算再小也要让模型看到刚才问了什么、答了什么
        assertEquals(2, window.size());
        assertEquals("那它门票多少钱", window.get(0).content());
        assertEquals("成人票210元", window.get(1).content());
    }

    @Test
    @DisplayName("按内容裁剪：一条长回答会顶掉前面几轮短问答")
    void trimsByContentNotByCount() {
        List<ShortTermMemory.Turn> turns = List.of(
                user("你好"),                 // 2 token
                assistant("x".repeat(200)),   // 200 token —— 一条啰嗦的长回答
                user("门票多少"),              // 4 token
                assistant("210元"));          // 4 token

        // 30 token：长回答装不下，最近一轮短问答装得下
        List<ShortTermMemory.Turn> window = AgentLoop.selectWindow(turns, 30, PER_CHAR);

        assertEquals(2, window.size());
        assertEquals("门票多少", window.get(0).content());
        assertEquals("210元", window.get(1).content());
    }

    @Test
    @DisplayName("裁剪后的窗口必须以 user 开头：丢弃孤立的 assistant")
    void alignsToUserBoundary() {
        // 异常数据：两条连续的 assistant（Redis 抖动丢过一条 user，或模型空回复被挡掉）
        List<ShortTermMemory.Turn> turns = List.of(
                user("灵山大佛多高"),
                assistant("88米"),
                assistant("另外门票210元"));

        List<ShortTermMemory.Turn> window = AgentLoop.selectWindow(turns, 5, PER_CHAR);

        // 预算只够最近 2 条 → [assistant, assistant]，对齐后全部丢弃
        assertTrue(window.isEmpty(),
                "窗口不能以 assistant 开头，否则模型会看到一段没有提问的回答");
    }

    @Test
    @DisplayName("只有一条孤立 assistant：返回空，而不是返回它")
    void singleOrphanAssistantIsDropped() {
        List<ShortTermMemory.Turn> window =
                AgentLoop.selectWindow(List.of(assistant("88米")), 1000, PER_CHAR);

        assertTrue(window.isEmpty());
    }

    @Test
    @DisplayName("空列表与 null 都返回空，不抛异常")
    void emptyInputIsSafe() {
        assertTrue(AgentLoop.selectWindow(List.of(), 100, PER_CHAR).isEmpty());
        assertTrue(AgentLoop.selectWindow(null, 100, PER_CHAR).isEmpty());
    }
}
