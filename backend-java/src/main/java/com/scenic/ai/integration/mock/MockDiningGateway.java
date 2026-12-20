package com.scenic.ai.integration.mock;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.integration.DiningGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 餐饮预约网关的演示实现（内存态）。
 *
 * <p>真实餐厅系统最容易被演示忽略的两件事，这里都做了：
 * <ul>
 *   <li><b>锁位</b>：hold 先占住一个时段，避免「游客还在犹豫，位子被别的请求抢走」；</li>
 *   <li><b>容量</b>：每个时段 24 位，预约会扣减；超过容量直接拒绝，而不是先答应再道歉。</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "mock", matchIfMissing = true)
@Slf4j
public class MockDiningGateway implements DiningGateway {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int CAPACITY_PER_SLOT = 24;
    private static final List<String> SLOT_TIMES = List.of(
            "11:00", "11:30", "12:00", "12:30", "13:00", "13:30", "14:00");

    private static final List<Restaurant> RESTAURANTS = List.of(
            new Restaurant("R001", "灵山素食馆", "梵宫东侧", "禅意素斋",
                    68, "11:00-14:00 / 17:00-19:30", "临湖窗景，推荐素面与罗汉斋", 4.8),
            new Restaurant("R002", "祥符禅寺素面馆", "祥符禅寺山门旁", "素面 / 小吃",
                    32, "10:30-16:00", "快速简餐，适合赶行程", 4.6),
            new Restaurant("R003", "拈花湾·禅食坊", "拈花湾香月花街", "创意禅食",
                    98, "11:00-14:00 / 17:00-21:00", "环境安静，适合家庭聚餐", 4.7)
    );

    private record Hold(String holdId, String restaurantId, LocalDate date, String time,
                        int partySize, LocalDateTime expiresAt) {}

    private final ConcurrentHashMap<String, Hold> holds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Reservation> reservations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> reservationByHold = new ConcurrentHashMap<>();
    private final DemoIdGenerator idGenerator;

    /** 生产构造器：锁位号与预约号与门票/支付/预览共用同一个全局序号 */
    @Autowired
    public MockDiningGateway(DemoIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    /** 单测便捷构造器：不起 Spring 容器时自带一个生成器 */
    public MockDiningGateway() {
        this(new DemoIdGenerator());
    }

    @Override
    public List<Restaurant> listRestaurants() {
        return RESTAURANTS;
    }

    @Override
    public List<Slot> listSlots(String restaurantId, LocalDate date) {
        List<Slot> slots = new ArrayList<>();
        for (String time : SLOT_TIMES) {
            int used = usedCount(restaurantId, date, time);
            slots.add(new Slot(time, Math.max(0, CAPACITY_PER_SLOT - used)));
        }
        return slots;
    }

    @Override
    public synchronized Availability hold(String restaurantId, LocalDate date, String time, int partySize) {
        Restaurant restaurant = findRestaurant(restaurantId);
        if (restaurant == null) {
            throw new IllegalArgumentException("餐厅不存在：" + restaurantId);
        }
        if (!SLOT_TIMES.contains(time)) {
            throw new IllegalArgumentException("该餐厅只接受 " + String.join("、", SLOT_TIMES) + " 的预约");
        }
        int used = usedCount(restaurantId, date, time);
        int remaining = Math.max(0, CAPACITY_PER_SLOT - used);
        boolean available = remaining >= partySize;
        if (!available) {
            return new Availability(null, restaurantId, restaurant.name(), date, time,
                    partySize, remaining, false);
        }
        // 单据号前缀见 DemoIdGenerator：DH=锁位，DR=餐厅预约（沿用改造前的 DH，
        // 前端已有按前缀识别的逻辑，合并计数器不改前缀）
        String holdId = idGenerator.next("DH");
        Hold hold = new Hold(holdId, restaurantId, date, time, partySize, LocalDateTime.now().plusMinutes(15));
        holds.put(holdId, hold);
        log.info("[MOCK-DINING] hold {} {} {} {} {}人 remaining={}",
                holdId, restaurant.name(), date, time, partySize, remaining);
        return new Availability(holdId, restaurantId, restaurant.name(), date, time,
                partySize, remaining, true);
    }

    @Override
    public synchronized Reservation reserve(ReserveRequest request) {
        Hold hold = holds.get(request.holdId());
        if (hold == null) {
            throw new IllegalArgumentException("锁位不存在或已过期，请重新选择时段");
        }
        if (hold.expiresAt().isBefore(LocalDateTime.now())) {
            holds.remove(request.holdId());
            throw new IllegalStateException("锁位已过期，请重新选择时段");
        }
        String existingId = reservationByHold.get(request.holdId());
        if (existingId != null) {
            return reservations.get(existingId);
        }
        // usedCount 里包含当前这张锁位，校验容量时要先把自己减掉，否则会「自己挤掉自己」
        int usedByOthers = usedCount(hold.restaurantId(), hold.date(), hold.time()) - hold.partySize();
        if (CAPACITY_PER_SLOT - usedByOthers < hold.partySize()) {
            throw new IllegalStateException("该时段刚刚被订满，请换一个时间");
        }
        Restaurant restaurant = findRestaurant(hold.restaurantId());
        String reservationId = idGenerator.next("DR");
        Reservation reservation = new Reservation(reservationId, hold.holdId(), request.customerKey(),
                hold.restaurantId(), restaurant == null ? hold.restaurantId() : restaurant.name(),
                hold.date(), hold.time(), hold.partySize(), "CONFIRMED",
                LocalDateTime.now().format(TS));
        reservations.put(reservationId, reservation);
        reservationByHold.put(hold.holdId(), reservationId);
        log.info("[MOCK-DINING] reserve {} -> {}", hold.holdId(), reservationId);
        return reservation;
    }

    @Override
    public synchronized Reservation cancel(String reservationId, String customerKey, String reason) {
        Reservation reservation = reservations.get(reservationId);
        if (reservation == null) {
            throw new IllegalArgumentException("预约不存在：" + reservationId);
        }
        if (reservation.customerKey() == null || !reservation.customerKey().equals(customerKey)) {
            throw new IllegalStateException("无权取消该预约（预约归属不匹配）");
        }
        if ("CANCELLED".equals(reservation.status())) {
            return reservation;
        }
        Reservation cancelled = new Reservation(reservation.reservationId(), reservation.holdId(),
                reservation.customerKey(), reservation.restaurantId(), reservation.restaurantName(),
                reservation.date(), reservation.time(), reservation.partySize(),
                "CANCELLED", reservation.createdAt());
        reservations.put(reservationId, cancelled);
        log.info("[MOCK-DINING] cancel {} reason={}", reservationId, reason);
        return cancelled;
    }

    @Override
    public Optional<Reservation> findReservation(String reservationId) {
        return Optional.ofNullable(reservations.get(reservationId));
    }

    @Override
    public List<Reservation> listReservations(String customerKey) {
        return reservations.values().stream()
                .filter(r -> customerKey != null && customerKey.equals(r.customerKey()))
                .sorted(Comparator.comparing(Reservation::createdAt).reversed())
                .toList();
    }

    private int confirmedCount(String restaurantId, LocalDate date, String time) {
        return (int) reservations.values().stream()
                .filter(r -> "CONFIRMED".equals(r.status()))
                .filter(r -> r.restaurantId().equals(restaurantId))
                .filter(r -> r.date().equals(date))
                .filter(r -> r.time().equals(time))
                .mapToInt(Reservation::partySize)
                .sum();
    }

    /**
     * 已占用容量 = 已确认预约 + 未过期且尚未转成预约的锁位。
     *
     * <p>不把锁位算进去的话，「先锁位再落单」之间会出现窗口：
     * 两个游客同时各锁 20 位都能成功，第二个人落单时才报满 —— 体验很差。
     * 转成预约后的锁位要排除，否则同一批人会被算两次。
     */
    private int usedCount(String restaurantId, LocalDate date, String time) {
        int held = holds.values().stream()
                .filter(h -> !reservationByHold.containsKey(h.holdId()))
                .filter(h -> h.expiresAt().isAfter(LocalDateTime.now()))
                .filter(h -> h.restaurantId().equals(restaurantId))
                .filter(h -> h.date().equals(date))
                .filter(h -> h.time().equals(time))
                .mapToInt(Hold::partySize)
                .sum();
        return confirmedCount(restaurantId, date, time) + held;
    }

    private Restaurant findRestaurant(String id) {
        return RESTAURANTS.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }
}
