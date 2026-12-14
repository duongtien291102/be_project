package com.hotel.backend.services;

import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor
public class HoldCircuitBreakerService {

    public enum CircuitState {
        NORMAL,
        ELEVATED,
        CRITICAL
    }

    public record CircuitSnapshot(CircuitState state, double holdRatio, long activeHoldNights, long capacityNights, long expiresAtMs) {}

    private static final long SNAPSHOT_TTL_MS = 5_000L;
    private static final long CIRCUIT_MAX_TTL_SECONDS = 180L; // 3 phút

    private final RoomRepository roomRepository;
    private final RoomNightLockRepository roomNightLockRepository;

    @Value("${app.booking.circuit-breaker.window-days:30}")
    private long windowDays;

    @Value("${app.booking.circuit-breaker.elevated-threshold:0.30}")
    private double elevatedThreshold;

    @Value("${app.booking.circuit-breaker.critical-threshold:0.60}")
    private double criticalThreshold;

    private volatile CircuitSnapshot cachedSnapshot;
    private volatile CircuitState testOverrideState;

    public CircuitSnapshot getSnapshot() {
        if (testOverrideState != null) {
            return new CircuitSnapshot(testOverrideState, -1.0, 0L, 0L, Long.MAX_VALUE);
        }
        long nowMs = System.currentTimeMillis();
        CircuitSnapshot current = cachedSnapshot;
        if (current != null && current.expiresAtMs() > nowMs) {
            return current;
        }
        return refreshSnapshot();
    }

    public CircuitSnapshot refreshSnapshot() {
        long nowMs = System.currentTimeMillis();
        long totalRooms = Math.max(1L, roomRepository.count());
        long effectiveWindowDays = Math.max(1L, windowDays);
        long capacityNights = totalRooms * effectiveWindowDays;
        long activeHoldNights = roomNightLockRepository.countByLockTypeAndExpiresAtAfter("HOLD", Instant.now());
        double ratio = (double) activeHoldNights / (double) capacityNights;
        CircuitState state = evaluateRatio(ratio);

        CircuitSnapshot next = new CircuitSnapshot(state, ratio, activeHoldNights, capacityNights, nowMs + SNAPSHOT_TTL_MS);
        cachedSnapshot = next;
        if (state != CircuitState.NORMAL) {
            log.warn("Hold Circuit Breaker state={} (ratio={}%, activeHoldNights={}, capacityNights={})",
                    state, String.format("%.1f", ratio * 100.0), activeHoldNights, capacityNights);
        }
        return next;
    }

    public CircuitState evaluateRatio(double holdRatio) {
        if (holdRatio > criticalThreshold) {
            return CircuitState.CRITICAL;
        }
        if (holdRatio >= elevatedThreshold) {
            return CircuitState.ELEVATED;
        }
        return CircuitState.NORMAL;
    }

    public long getEffectiveHoldTtlSeconds(CircuitState state, long baseTtlSeconds) {
        if (state == CircuitState.ELEVATED || state == CircuitState.CRITICAL) {
            return Math.min(baseTtlSeconds, CIRCUIT_MAX_TTL_SECONDS);
        }
        return baseTtlSeconds;
    }

    public int getEffectiveMaxUserHeldNights(CircuitState state, int baseMaxNights) {
        if (state == CircuitState.CRITICAL) {
            return Math.min(baseMaxNights, 2);
        }
        return baseMaxNights;
    }

    public boolean requiresCaptcha(CircuitState state) {
        return state == CircuitState.ELEVATED || state == CircuitState.CRITICAL;
    }

    public boolean allowsUserTrust(CircuitState state, int trustScore) {
        return state != CircuitState.CRITICAL || trustScore >= 50;
    }

    public void setTestOverrideState(CircuitState overrideState) {
        this.testOverrideState = overrideState;
        this.cachedSnapshot = null;
    }
}
