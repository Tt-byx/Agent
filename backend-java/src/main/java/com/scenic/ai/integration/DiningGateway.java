package com.scenic.ai.integration;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 景区餐饮预约系统的外部接缝。
 *
 * <p>与门票同一套两阶段语义：{@link #hold} 只锁一个时间段（不落正式预约），
 * {@link #reserve} 才生成预约单。这样 Agent 可以先说「12:00 还有位，2 位，
 * 灵山素食馆，确认吗？」，游客确认后再落单。
 */
public interface DiningGateway {

    record Restaurant(String id, String name, String area, String cuisine,
                      int avgPrice, String openHours, String feature, double rating) {}

    record Slot(String time, int remaining) {}

    /** 锁位结果。available=false 时 holdId 为 null，remaining 是当前剩余位数。 */
    record Availability(String holdId, String restaurantId, String restaurantName,
                        LocalDate date, String time, int partySize, int remaining, boolean available) {}

    record ReserveRequest(String holdId, String customerKey, String contactName, String contactPhone) {}

    /** 预约单。status: CONFIRMED / CANCELLED。 */
    record Reservation(String reservationId, String holdId, String customerKey,
                       String restaurantId, String restaurantName,
                       LocalDate date, String time, int partySize,
                       String status, String createdAt) {}

    List<Restaurant> listRestaurants();

    List<Slot> listSlots(String restaurantId, LocalDate date);

    Availability hold(String restaurantId, LocalDate date, String time, int partySize);

    Reservation reserve(ReserveRequest request);

    Reservation cancel(String reservationId, String customerKey, String reason);

    Optional<Reservation> findReservation(String reservationId);

    List<Reservation> listReservations(String customerKey);
}
