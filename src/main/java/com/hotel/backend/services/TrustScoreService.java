package com.hotel.backend.services;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class TrustScoreService {

    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final Set<String> CONFIRMED_BOOKING_STATUSES = Set.of(
            "Chờ check-in", "Đã check-in", "Đã hoàn thành"
    );

    private record CachedScore(int score, long expiresAtMs) {}

    private final ConcurrentHashMap<String, CachedScore> trustScoreCache = new ConcurrentHashMap<>();
    private final UserRepository userRepository;
    private final BookingRepository bookingRepository;

    public int getEffectiveExpiredCount24h(User user, Instant now) {
        if (user == null || user.getHoldExpiredCount24h() == null || user.getHoldExpiredCount24h() <= 0) {
            return 0;
        }
        Instant windowStart = user.getHoldExpiredWindowStart();
        if (windowStart == null || windowStart.isBefore(now.minus(24, ChronoUnit.HOURS))) {
            return 0;
        }
        return user.getHoldExpiredCount24h();
    }

    public int calculateTrustScore(User user) {
        if (user == null) {
            return 30;
        }
        Instant now = Instant.now();
        int score = 30;

        if (user.isPhoneVerified()) {
            score += 20;
        }
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            score += 10;
        }
        if (user.getCreatedAt() != null) {
            long ageDays = ChronoUnit.DAYS.between(user.getCreatedAt(), now);
            if (ageDays >= 30) {
                score += 25;
            } else if (ageDays >= 7) {
                score += 15;
            }
        }
        if (user.getId() != null) {
            List<Booking> userBookings = bookingRepository.findByUserId(user.getId());
            boolean hasConfirmed = userBookings.stream()
                    .anyMatch(b -> b.getStatus() != null && CONFIRMED_BOOKING_STATUSES.contains(b.getStatus()));
            if (hasConfirmed) {
                score += 25;
            }
            long noShowCount = userBookings.stream()
                    .filter(b -> "Không đến".equals(b.getStatus()))
                    .count();
            if (noShowCount > 0) {
                score -= (int) Math.min(60L, noShowCount * 20L);
            }
        }

        int expired24h = getEffectiveExpiredCount24h(user, now);
        score -= expired24h * 15;

        return Math.max(0, Math.min(100, score));
    }

    public int resolveAndRefreshTrustScore(String userId) {
        if (userId == null || userId.isBlank()) {
            return 30;
        }
        long nowMs = System.currentTimeMillis();
        CachedScore cached = trustScoreCache.get(userId);
        if (cached != null && cached.expiresAtMs() > nowMs) {
            return cached.score();
        }
        return userRepository.findById(userId).map(user -> {
            int score = calculateTrustScore(user);
            if (user.getTrustScore() == null || user.getTrustScore() != score) {
                user.setTrustScore(score);
                user.setUpdatedAt(Instant.now());
                userRepository.save(user);
            }
            trustScoreCache.put(userId, new CachedScore(score, nowMs + CACHE_TTL_MS));
            return score;
        }).orElse(30);
    }

    public void invalidateCache(String userId) {
        if (userId != null) {
            trustScoreCache.remove(userId);
        }
    }

    public User recordNoShowPenalty(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return userRepository.findById(userId).map(user -> {
            int updatedScore = calculateTrustScore(user);
            user.setTrustScore(updatedScore);
            user.setUpdatedAt(Instant.now());
            User saved = userRepository.save(user);
            trustScoreCache.put(userId, new CachedScore(updatedScore, System.currentTimeMillis() + CACHE_TTL_MS));
            log.warn("Recorded no-show penalty for user {}: trustScore={}", userId, updatedScore);
            return saved;
        }).orElse(null);
    }

    public User recordExpiredHoldPenalty(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        return userRepository.findById(userId).map(user -> {
            Instant now = Instant.now();
            Instant windowStart = user.getHoldExpiredWindowStart();
            int currentCount = (windowStart == null || windowStart.isBefore(now.minus(24, ChronoUnit.HOURS)))
                    ? 0
                    : (user.getHoldExpiredCount24h() != null ? user.getHoldExpiredCount24h() : 0);

            int nextCount = currentCount + 1;
            if (currentCount == 0) {
                user.setHoldExpiredWindowStart(now);
            }
            user.setHoldExpiredCount24h(nextCount);

            if (nextCount >= 10) {
                user.setHoldBannedUntil(now.plus(2, ChronoUnit.HOURS));
            } else if (nextCount >= 3) {
                Instant banUntil = now.plus(30, ChronoUnit.MINUTES);
                if (user.getHoldBannedUntil() == null || user.getHoldBannedUntil().isBefore(banUntil)) {
                    user.setHoldBannedUntil(banUntil);
                }
            }

            int updatedScore = calculateTrustScore(user);
            user.setTrustScore(updatedScore);
            user.setUpdatedAt(now);
            User saved = userRepository.save(user);
            trustScoreCache.put(userId, new CachedScore(updatedScore, System.currentTimeMillis() + CACHE_TTL_MS));
            log.warn("Recorded expired HOLD penalty for user {}: count24h={}, trustScore={}, bannedUntil={}",
                    userId, nextCount, updatedScore, saved.getHoldBannedUntil());
            return saved;
        }).orElse(null);
    }

    public long getHoldTtlSeconds(int trustScore, long configuredDefaultTtlSeconds) {
        if (configuredDefaultTtlSeconds > 0 && configuredDefaultTtlSeconds <= 60) {
            return configuredDefaultTtlSeconds;
        }
        if (trustScore >= 70) {
            return 900L; // 15 phút
        }
        if (trustScore >= 40) {
            return 600L; // 10 phút
        }
        return 240L; // 4 phút
    }

    public int getMaxConcurrentHeldNightsPerUser(int trustScore) {
        if (trustScore >= 70) {
            return 6;
        }
        if (trustScore >= 40) {
            return 4;
        }
        return 2;
    }

    public int getMaxHourlyAttemptsPerUser(int trustScore) {
        if (trustScore >= 70) {
            return 10;
        }
        if (trustScore >= 40) {
            return 5;
        }
        return 2;
    }

    public boolean canSelfExtendHold(int trustScore) {
        return trustScore >= 40;
    }

    public boolean requiresCaptcha(User user, int trustScore, long recentUserAttempts, Instant now) {
        if (trustScore < 30) {
            return true;
        }
        if (user == null || user.getCreatedAt() == null
                || user.getCreatedAt().isAfter(now.minus(24, ChronoUnit.HOURS))) {
            return true;
        }
        if (getEffectiveExpiredCount24h(user, now) >= 1) {
            return true;
        }
        int maxHourly = getMaxHourlyAttemptsPerUser(trustScore);
        return recentUserAttempts >= Math.max(1, maxHourly - 1);
    }
}
