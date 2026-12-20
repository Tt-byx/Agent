package com.scenic.ai.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.scenic.ai.dto.Result;
import com.scenic.ai.entity.ChatMessage;
import com.scenic.ai.entity.Conversation;
import com.scenic.ai.mapper.ChatMessageMapper;
import com.scenic.ai.mapper.ConversationMapper;
import com.scenic.ai.security.CurrentUser;
import com.scenic.ai.security.IdentityResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

    /** 侧边栏最多列出多少条历史会话：再多也不会有人翻，「更多」交给搜索 */
    private static final int MAX_HISTORY = 50;

    @Autowired
    private ConversationMapper conversationMapper;

    @Autowired
    private ChatMessageMapper chatMessageMapper;

    /**
     * 历史会话列表（供 H5 侧边栏用，2026-12-11）。
     *
     * <p><b>为什么单独加这个而不是改原来的 {@link #list()}</b>：
     * 原接口是管理/Web 端用的，游客调用直接 401；而 H5 侧边栏需要「游客也能打开、
     * 只看到他该看到的东西」——游客没有历史（会话表按 userId 归属），
     * 所以返回 {@code needLogin:true} 让前端给出登录引导，而不是抛一个错误让人以为坏了。
     *
     * <p>响应形状刻意固定为 {@code {needLogin, items[]}}：前端只判断一个布尔，
     * 不必从「空数组 + 401」里去猜当前是哪种状态。
     */
    @GetMapping
    public Result<Map<String, Object>> list(
            @RequestParam(value = "visitorToken", required = false) String visitorToken) {
        Long userId = CurrentUser.id();
        Map<String, Object> data = new LinkedHashMap<>();
        if (userId == null) {
            data.put("needLogin", true);
            data.put("items", List.of());
            return Result.success(data);
        }

        List<Conversation> conversations = conversationMapper.selectList(
                new LambdaQueryWrapper<Conversation>()
                        .eq(Conversation::getUserId, userId)
                        .eq(Conversation::getStatus, 1)
                        .orderByDesc(Conversation::getUpdatedAt)
                        .last("LIMIT " + MAX_HISTORY));
        if (conversations.isEmpty()) {
            data.put("needLogin", false);
            data.put("items", List.of());
            return Result.success(data);
        }

        // 一次查出这些会话的消息条数（不做 N+1：50 条会话逐个 count 是 50 次 DB 往返）
        List<Long> ids = conversations.stream().map(Conversation::getId).toList();
        Map<Long, Integer> counts = new HashMap<>();
        for (ChatMessage message : chatMessageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .in(ChatMessage::getConversationId, ids)
                        .select(ChatMessage::getConversationId))) {
            counts.merge(message.getConversationId(), 1, Integer::sum);
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (Conversation conversation : conversations) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", conversation.getId());
            item.put("sessionId", conversation.getSessionId());
            item.put("title", conversation.getTitle());
            item.put("updatedAt", conversation.getUpdatedAt());
            item.put("messageCount", counts.getOrDefault(conversation.getId(), 0));
            items.add(item);
        }
        data.put("needLogin", false);
        data.put("items", items);
        return Result.success(data);
    }

    /**
     * 某个会话的全部消息（H5 点历史会话时回放）。
     *
     * <p><b>只说文本</b>：卡片（订单/一码通/导航图）不进这张表 —— 它们是工具产出的
     * 结构化数据，回放需要连订单状态一起重建。这一版先做到「对话文字可回看」，
     * 卡片缺失在 UI 上明确告诉游客（「卡片需在当时的对话里查看」），不假装有。
     */
    @GetMapping("/{id}/messages")
    public Result<Map<String, Object>> messages(
            @PathVariable Long id,
            @RequestParam(value = "visitorToken", required = false) String visitorToken) {
        Long userId = CurrentUser.id();
        if (userId == null) {
            return Result.error(401, "未登录");
        }

        Conversation conversation = conversationMapper.selectById(id);
        if (conversation == null || !userId.equals(conversation.getUserId())) {
            return Result.error(403, "无权访问");
        }

        List<Map<String, Object>> messages = chatMessageMapper.selectList(
                        new LambdaQueryWrapper<ChatMessage>()
                                .eq(ChatMessage::getConversationId, id)
                                .orderByAsc(ChatMessage::getId))
                .stream()
                .map(message -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", message.getId());
                    item.put("role", message.getRole());
                    item.put("content", message.getContent());
                    item.put("createdAt", message.getCreatedAt());
                    return item;
                })
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", conversation.getId());
        data.put("sessionId", conversation.getSessionId());
        data.put("title", conversation.getTitle());
        data.put("updatedAt", conversation.getUpdatedAt());
        data.put("messages", messages);
        return Result.success(data);
    }

    /**
     * 删除对话（软删除）。
     *
     * <p>2026-12-11：H5 抽屉里每一行都能删。软删除（{@code status=0}）而不是物理删 ——
     * 消息还留着，管理端做质检/回溯时不会因为游客删过一条就断档；
     * 游客侧与 {@code search} 都只认 {@code status=1}，删掉就真的看不见了。
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(
            @PathVariable Long id) {
        Long userId = CurrentUser.id();
        if (userId == null) return Result.error(401, "未登录");

        Conversation conv = conversationMapper.selectById(id);
        if (conv == null || !userId.equals(conv.getUserId())) {
            return Result.error(403, "无权访问");
        }
        if (conv.getStatus() != null && conv.getStatus() == 0) {
            // 连点两次删除：第二次直接成功，不报「找不到」让人以为出了问题
            return Result.success(null);
        }

        conv.setStatus(0);
        conv.setUpdatedAt(LocalDateTime.now());
        conversationMapper.updateById(conv);
        return Result.success(null);
    }

    /** 重命名对话 */
    @PutMapping("/{id}/title")
    public Result<Void> rename(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) {
        Long userId = CurrentUser.id();
        if (userId == null) return Result.error(401, "未登录");

        Conversation conv = conversationMapper.selectById(id);
        if (conv == null || !userId.equals(conv.getUserId())) {
            return Result.error(403, "无权访问");
        }

        String newTitle = body.get("title");
        if (newTitle == null || newTitle.isBlank()) {
            return Result.error(400, "标题不能为空");
        }

        conv.setTitle(newTitle.trim());
        conv.setUpdatedAt(LocalDateTime.now());
        conversationMapper.updateById(conv);
        return Result.success(null);
    }

    /** 搜索对话历史（关键词 + 时间范围） */
    @GetMapping("/search")
    public Result<List<Map<String, Object>>> search(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        Long userId = CurrentUser.id();
        if (userId == null) return Result.error(401, "未登录");

        boolean hasKeyword = keyword != null && !keyword.isBlank();
        String kw = hasKeyword ? keyword.trim() : null;

        // 1. 按标题搜索匹配的对话
        LambdaQueryWrapper<Conversation> titleQuery = new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getUserId, userId)
                .eq(Conversation::getStatus, 1);
        if (hasKeyword) {
            titleQuery.like(Conversation::getTitle, kw);
        }
        if (startDate != null && !startDate.isBlank()) {
            titleQuery.ge(Conversation::getCreatedAt, LocalDate.parse(startDate).atStartOfDay());
        }
        if (endDate != null && !endDate.isBlank()) {
            titleQuery.le(Conversation::getCreatedAt, LocalDate.parse(endDate).atTime(23, 59, 59));
        }
        titleQuery.orderByDesc(Conversation::getUpdatedAt);
        List<Conversation> titleMatches = conversationMapper.selectList(titleQuery);

        // 2. 按消息内容搜索匹配的对话（补充标题未匹配的）
        Set<Long> titleMatchIds = titleMatches.stream().map(Conversation::getId).collect(Collectors.toSet());
        List<Conversation> contentMatches = new ArrayList<>();
        if (hasKeyword) {
            // 2026-10-29（D31）· 先把范围收窄到「这个用户的会话」，再 like 消息内容。
            // 原实现直接对 chat_message **全表** like（没有任何 userId 条件），
            // 拿到命中消息的 conversationId 之后才按 userId 过滤会话。
            // 功能上结果是对的，但代价是：① 每次搜索全表扫描，数据量上来后必然拖垮；
            // ② 把别人的 conversationId 临时带进了内存 —— 虽然不会返回给前端，但没有必要。
            List<Long> myConvIds = conversationMapper.selectList(
                            new LambdaQueryWrapper<Conversation>()
                                    .eq(Conversation::getUserId, userId)
                                    .eq(Conversation::getStatus, 1)
                                    .select(Conversation::getId))
                    .stream().map(Conversation::getId).toList();

            List<Long> msgConvIds = myConvIds.isEmpty() ? List.of()
                    : chatMessageMapper.selectList(
                            new LambdaQueryWrapper<ChatMessage>()
                                    .in(ChatMessage::getConversationId, myConvIds)
                                    .like(ChatMessage::getContent, kw)
                                    .select(ChatMessage::getConversationId))
                    .stream().map(ChatMessage::getConversationId).distinct().toList();

            if (!msgConvIds.isEmpty()) {
                List<Long> newIds = msgConvIds.stream().filter(id -> !titleMatchIds.contains(id)).collect(Collectors.toList());
                if (!newIds.isEmpty()) {
                    LambdaQueryWrapper<Conversation> convQuery = new LambdaQueryWrapper<Conversation>()
                            .in(Conversation::getId, newIds)
                            .eq(Conversation::getUserId, userId)
                            .eq(Conversation::getStatus, 1);
                    if (startDate != null && !startDate.isBlank()) {
                        convQuery.ge(Conversation::getCreatedAt, LocalDate.parse(startDate).atStartOfDay());
                    }
                    if (endDate != null && !endDate.isBlank()) {
                        convQuery.le(Conversation::getCreatedAt, LocalDate.parse(endDate).atTime(23, 59, 59));
                    }
                    contentMatches = conversationMapper.selectList(convQuery);
                }
            }
        }

        // 3. 合并结果并按更新时间排序
        List<Conversation> allConvs = new ArrayList<>(titleMatches);
        allConvs.addAll(contentMatches);
        allConvs.sort((a, b) -> b.getUpdatedAt().compareTo(a.getUpdatedAt()));

        // 4. 获取每条对话的匹配消息片段
        List<Long> convIds = allConvs.stream().map(Conversation::getId).collect(Collectors.toList());
        Map<Long, String> snippetMap = new HashMap<>();
        if (hasKeyword && !convIds.isEmpty()) {
            LambdaQueryWrapper<ChatMessage> snippetQuery = new LambdaQueryWrapper<ChatMessage>()
                    .in(ChatMessage::getConversationId, convIds)
                    .like(ChatMessage::getContent, kw)
                    .orderByAsc(ChatMessage::getId)
                    .select(ChatMessage::getConversationId, ChatMessage::getContent);
            List<ChatMessage> snippets = chatMessageMapper.selectList(snippetQuery);
            for (ChatMessage msg : snippets) {
                snippetMap.putIfAbsent(msg.getConversationId(), msg.getContent());
            }
        }

        // 5. 组装返回结果
        List<Map<String, Object>> results = new ArrayList<>();
        for (Conversation conv : allConvs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", conv.getId());
            item.put("title", conv.getTitle());
            item.put("sessionId", conv.getSessionId());
            item.put("createdAt", conv.getCreatedAt());
            item.put("updatedAt", conv.getUpdatedAt());
            String snippet = snippetMap.get(conv.getId());
            if (snippet != null && snippet.length() > 100) {
                snippet = snippet.substring(0, 100) + "...";
            }
            item.put("matchedSnippet", snippet);
            results.add(item);
        }

        return Result.success(results);
    }
}
