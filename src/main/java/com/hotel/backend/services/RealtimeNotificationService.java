package com.hotel.backend.services;

import com.hotel.backend.models.Room;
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

    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public RealtimeNotificationService() {
        heartbeatScheduler.scheduleAtFixedRate(this::sendHeartbeat, 25, 25, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        heartbeatScheduler.shutdownNow();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
        emitters.clear();
    }

    public SseEmitter subscribe() {
        while (emitters.size() >= MAX_EMITTERS) {
            SseEmitter oldest = emitters.remove(0);
            try {
                oldest.complete();
            } catch (Exception ignored) {
            }
        }
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitters.add(emitter);

        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> {
            emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(ex -> emitters.remove(emitter));

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of(
                            "type", "CONNECTED",
                            "timestamp", Instant.now().toString()
                    )));
        } catch (IOException | IllegalStateException ex) {
            emitters.remove(emitter);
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
        eventBody.put("data", payload);

        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .id(eventId)
                        .name("notification")
                        .data(eventBody));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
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
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("ping")
                        .data("keepalive"));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(emitter);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
