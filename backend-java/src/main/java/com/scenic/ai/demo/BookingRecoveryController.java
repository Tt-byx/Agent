package com.scenic.ai.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.agent.tools.DiningTools;
import com.scenic.ai.agent.tools.TicketBookingTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.dto.Result;
import com.scenic.ai.gateway.resilience.RateLimiter;
import com.scenic.ai.security.IdentityResolver;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/demo")
@ConditionalOnProperty(name="demo.gateway.mode", havingValue="mock", matchIfMissing=true)
public class BookingRecoveryController {
    public record Retry(UUID id, String kind, String name, LocalDate date, String time, int count, String visitorToken) {}
    private record Key(String owner, UUID id) {}
    private record Completed(JsonNode card, Instant expires) {}
    private final Map<Key, Completed> completed = new LinkedHashMap<>();
    private final DiningTools dining;
    private final TicketBookingTools tickets;
    private final IdentityResolver identity;
    private final ObjectMapper mapper;
    private final RateLimiter limiter;

    public BookingRecoveryController(DiningTools dining, TicketBookingTools tickets, IdentityResolver identity,
                                     ObjectMapper mapper, RateLimiter limiter) {
        this.dining=dining;
        this.tickets=tickets;
        this.identity=identity;
        this.mapper=mapper;
        this.limiter=limiter;
    }

    // 只允许生成单项预览，绝不确认订单。与内存模拟网关同生命周期。
    @PostMapping("/retry-preview")
    public Result<JsonNode> retry(@RequestBody Retry input) {
        String owner=identity.memoryKey(input.visitorToken());
        if (owner==null || owner.isBlank()) return Result.error(400,"请刷新游客身份后重试");
        if (input.id()==null || input.count()<1 || input.count()>20 || input.date()==null
                || input.date().isBefore(LocalDate.now(ZoneId.of("Asia/Shanghai")))
                || input.name()==null || input.name().isBlank() || input.name().length()>60
                || !("ticket".equals(input.kind()) || "dining".equals(input.kind()))
                || ("dining".equals(input.kind()) && (input.time()==null || !input.time().matches("[0-9]{2}:[0-9]{2}"))))
            return Result.error(400,"请检查日期、时段及人数");
        if (!limiter.allow("preview:"+owner,"visitor")) return Result.error(429,"操作频繁，请稍后重试");
        return preview(new Key(owner,input.id()),input);
    }

    private synchronized Result<JsonNode> preview(Key key, Retry input) {
        Instant now=Instant.now();
        completed.values().removeIf(entry -> !entry.expires().isAfter(now));
        if (completed.containsKey(key)) return Result.success(completed.get(key).card());
        if (completed.size()>=4096) return Result.error(429,"预约繁忙，请稍后再试");
        String raw="ticket".equals(input.kind())
                ? tickets.previewTicketOrder(key.owner(),input.name(),input.count(),input.date().toString())
                : dining.previewRestaurantReservation(key.owner(),input.name(),input.date().toString(),input.time(),input.count());
        String json=ToolCards.cardJsonPart(raw);
        if (json==null) return Result.error(400, ToolCards.textPart(raw));
        try {
            JsonNode card=mapper.readTree(json);
            if (!Set.of("ticket_preview","dining_preview","booking_issue").contains(card.path("type").asText()))
                return Result.error(400,"未找到可用的预订信息，请重新选择");
            completed.put(key,new Completed(card,now.plusSeconds(900)));
            return Result.success(card);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return Result.error(500,"预览暂不可用");
        }
    }
}
