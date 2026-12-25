package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Room;
import com.hotel.backend.utils.HotelDomainUtils;
import com.hotel.backend.models.User;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class RealtimeNotificationService {

    private static final int MAX_EMITTERS = 200;
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;

    private record Subscription(SseEmitter emitter, String id, String username, long tokenVersion) {}

    private final CustomUserDetailsService userDetailsService;
    private final CopyOnWriteArrayList<Subscription> emitters = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public RealtimeNotificationService(CustomUserDetailsService userDetailsService) {
        this.userDetailsService = userDetailsService;
        heartbeatScheduler.scheduleAtFixedRate(this::sendHeartbeat, 25, 25, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        heartbeatScheduler.shutdownNow();
        for (Subscription subscription : emitters) {
            SseEmitter emitter = subscription.emitter();
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
        emitters.clear();
    }

    public synchronized SseEmitter subscribe(UserPrincipal user) {
        if (emitters.size() >= MAX_EMITTERS) {
            emitters.stream().findFirst().ifPresent(oldest -> {
                if (emitters.remove(oldest)) oldest.emitter().complete();
            });
        }
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        Subscription subscription = new Subscription(emitter, user.getId(), user.getUsername(), user.getTokenVersion());
        emitters.add(subscription);

        emitter.onCompletion(() -> emitters.remove(subscription));
        emitter.onTimeout(() -> {
            emitters.remove(subscription);
            emitter.complete();
        });
        emitter.onError(ex -> emitters.remove(subscription));

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of(
                            "type", "CONNECTED",
                            "timestamp", Instant.now().toString()
                    )));
        } catch (IOException | IllegalStateException ex) {
            emitters.remove(subscription);
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    public void broadcast(String eventType, Map<String, Object> payload) {
        if (emitters.isEmpty()) {
            return;
        }
        String eventId = UUID.randomUUID().toString();
        Map<String, Object> eventBody = new LinkedHashMap<>();
        eventBody.put("eventId", eventId);
        eventBody.put("type", eventType);
        eventBody.put("timestamp", Instant.now().toString());
        Map<String, Object> safePayload = new LinkedHashMap<>(payload);
        safePayload.keySet().removeAll(java.util.Set.of("phone", "customerName", "currentGuest", "email", "fullName"));
        eventBody.put("data", safePayload);
        Map<String, UserPrincipal> recipients = new java.util.HashMap<>();

        for (Subscription subscription : emitters) {
            SseEmitter emitter = subscription.emitter();
            UserPrincipal recipient = recipients.computeIfAbsent(subscription.id(), id -> reloadRecipient(subscription));
            if (recipient == null || subscription.tokenVersion() != recipient.getTokenVersion()) {
                emitters.remove(subscription);
                emitter.complete();
                continue;
            }
            if (!canReceive(eventType, payload, recipient)) continue;
            try {
                emitter.send(SseEmitter.event()
                        .id(eventId)
                        .name("notification")
                        .data(eventBody));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(subscription);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private UserPrincipal reloadRecipient(Subscription subscription) {
        try {
            UserPrincipal current = (UserPrincipal) userDetailsService.loadUserByUsername(subscription.username());
            return current.isEnabled() && subscription.id().equals(current.getId()) ? current : null;
        } catch (RuntimeException ex) {
            log.debug("Unable to refresh SSE recipient permissions", ex);
            return null;
        }
    }

    static boolean canReceive(String eventType, Map<String, Object> payload, UserPrincipal user) {
        boolean admin = HotelDomainUtils.hasAnyAuthority(user, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER");
        return switch (eventType) {
            case "ROOM_UPDATED", "ROOM_DELETED" -> HotelDomainUtils.hasAnyAuthority(
                    user, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_HOUSEKEEPING",
                    "manage_rooms", "room_cleaning", "room_checkin_checkout", "manage_bookings");
            case "BOOKING_CREATED", "BOOKING_HELD", "BOOKING_UPDATED", "BOOKING_EXPIRED",
                    "BOOKING_DELETED", "NO_SHOW_CANDIDATE_REMINDER" -> admin || HotelDomainUtils.hasAnyAuthority(
                    user, "ROLE_RECEPTIONIST", "manage_bookings", "room_checkin_checkout");
            case "TRANSACTION_CREATED", "TRANSACTION_CONFIRMED", "PAYMENT_VERIFICATION_REMINDER" ->
                    admin || HotelDomainUtils.hasAnyAuthority(user, "ROLE_CASHIER", "manage_finances", "view_revenue");
            case "REFUND_UPDATED" -> admin || HotelDomainUtils.hasAnyAuthority(
                    user, "ROLE_CASHIER", "approve_refund", "process_refund", "manage_finances");
            case "CUSTOMER_UPDATED" -> admin || HotelDomainUtils.hasAnyAuthority(user, "view_customers");
            case "STAFF_UPDATED", "STAFF_DELETED", "ROLES_UPDATED" -> admin || HotelDomainUtils.hasAnyAuthority(
                    user, "view_staff", "manage_staff", "config_permissions");
            case "SAGA_COMPENSATED" -> admin || HotelDomainUtils.hasAnyAuthority(user, "config_permissions");
            case "WAITLIST_SLOT_AVAILABLE" -> user.getId().equals(payload.get("userId"));
            default -> false;
        };
    }

    public void broadcastRoomUpdated(Room room) {
        if (room == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", room.getId());
        payload.put("name", room.getName());
        payload.put("status", room.getStatus());
        payload.put("currentGuest", room.getCurrentGuest());
        broadcast("ROOM_UPDATED", payload);
    }

    public void broadcastStaffUpdated(User user) {
        if (user == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", user.getId());
        payload.put("name", user.getName() != null ? user.getName() : user.getUsername());
        payload.put("roleId", user.getRoleId());
        payload.put("status", user.getStatus());
        broadcast("STAFF_UPDATED", payload);
    }

    private void sendHeartbeat() {
        if (emitters.isEmpty()) {
            return;
        }
        for (Subscription subscription : emitters) {
            SseEmitter emitter = subscription.emitter();
            try {
                emitter.send(SseEmitter.event()
                        .name("ping")
                        .data("keepalive"));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(subscription);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
