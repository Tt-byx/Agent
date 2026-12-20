package com.scenic.ai.integration.http;

import com.scenic.ai.integration.DiningGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 餐饮预约系统的 HTTP 适配器骨架（默认不启用）。
 *
 * <p>外部契约：
 * <pre>
 * GET  /dining/restaurants                       -> Restaurant[]
 * GET  /dining/slots?restaurantId=&date=          -> Slot[]
 * POST /dining/holds       {restaurantId,date,time,partySize} -> Availability
 * POST /dining/reservations {holdId,customerKey,contactName,contactPhone} -> Reservation
 * POST /dining/reservations/{id}/cancel {customerKey,reason} -> Reservation
 * GET  /dining/reservations?customerKey=          -> Reservation[]
 * </pre>
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "http")
@Slf4j
public class HttpDiningGateway implements DiningGateway {

    private final RestClient client;

    public HttpDiningGateway(ExternalGatewayProperties properties) {
        this.client = HttpGatewaySupport.build(properties, properties.getDiningBaseUrl(), "dining");
        log.info("[DINING-GATEWAY] HTTP 模式：{}", properties.getDiningBaseUrl());
    }

    @Override
    public List<Restaurant> listRestaurants() {
        Restaurant[] list = client.get().uri("/dining/restaurants")
                .retrieve().body(Restaurant[].class);
        return list == null ? List.of() : List.of(list);
    }

    @Override
    public List<Slot> listSlots(String restaurantId, LocalDate date) {
        Slot[] list = client.get()
                .uri("/dining/slots?restaurantId={id}&date={date}", restaurantId, date)
                .retrieve().body(Slot[].class);
        return list == null ? List.of() : List.of(list);
    }

    @Override
    public Availability hold(String restaurantId, LocalDate date, String time, int partySize) {
        return client.post().uri("/dining/holds")
                .body(new HoldRequest(restaurantId, date, time, partySize))
                .retrieve().body(Availability.class);
    }

    @Override
    public Reservation reserve(ReserveRequest request) {
        return client.post().uri("/dining/reservations")
                .body(request).retrieve().body(Reservation.class);
    }

    @Override
    public Reservation cancel(String reservationId, String customerKey, String reason) {
        return client.post().uri("/dining/reservations/{id}/cancel", reservationId)
                .body(new CancelRequest(customerKey, reason))
                .retrieve().body(Reservation.class);
    }

    @Override
    public Optional<Reservation> findReservation(String reservationId) {
        return Optional.ofNullable(
                client.get().uri("/dining/reservations/{id}", reservationId)
                        .retrieve().body(Reservation.class));
    }

    @Override
    public List<Reservation> listReservations(String customerKey) {
        Reservation[] list = client.get()
                .uri("/dining/reservations?customerKey={key}", customerKey)
                .retrieve().body(Reservation[].class);
        return list == null ? List.of() : List.of(list);
    }

    private record HoldRequest(String restaurantId, LocalDate date, String time, int partySize) {}
    private record CancelRequest(String customerKey, String reason) {}
}
