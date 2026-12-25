package com.hotel.backend.services.saga;

import com.hotel.backend.models.Booking;
import com.hotel.backend.models.HoldAttempt;
import com.hotel.backend.models.User;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.HoldAttemptRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.HoldCircuitBreakerService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.TurnstileVerificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingHoldPolicyService {

    private static final int MAX_CONCURRENT_HELD_NIGHTS_PER_IP = 10;
    private static final int MAX_HOURLY_ATTEMPTS_PER_IP = 20;
    private static final int MAX_ACTIVE_NON_GUARANTEED_BOOKINGS_PER_USER = 2;

    private final UserRepository userRepository;
    private final BookingRepository bookingRepository;
    private final RoomNightLockRepository roomNightLockRepository;
    private final HoldAttemptRepository holdAttemptRepository;
    private final TrustScoreService trustScoreService;
    private final TurnstileVerificationService turnstileVerificationService;
    private final HoldCircuitBreakerService holdCircuitBreakerService;

    @Value("${app.booking.hold-ttl-seconds:600}")
    private long holdTtlSeconds;

    public record HoldPolicyResult(int trustScore, long effectiveHoldTtlSeconds) {}

    public HoldPolicyResult evaluateCreateBookingPolicy(
            boolean isVietQrHold,
            boolean isStaff,
            String userId,
            String clientIp,
            String captchaToken,
            String roomId,
            LocalDate checkInDate,
            LocalDate checkOutDate,
            long nights,
            String bookingId,
            Instant now) {
        int trustScore = 30;
        long effectiveHoldTtl = holdTtlSeconds;

        if (isVietQrHold) {
            User userEntity = (userId != null && !userId.isBlank())
                    ? userRepository.findById(userId).orElse(null)
                    : null;
            trustScore = userEntity != null ? trustScoreService.resolveAndRefreshTrustScore(userId) : 30;
            HoldCircuitBreakerService.CircuitState circuitState = holdCircuitBreakerService.getSnapshot().state();
            if (!holdCircuitBreakerService.allowsUserTrust(circuitState, trustScore)) {
                recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CIRCUIT_BREAKER", "Circuit Breaker CRITICAL chặn user trust < 50", trustScore, now);
                throw new IllegalArgumentException(
                        "Hệ thống đang có lượng giữ phòng cao. Hiện chỉ tài khoản có điểm tin cậy >= 50 mới có thể giữ chỗ VietQR.");
            }
            effectiveHoldTtl = holdCircuitBreakerService.getEffectiveHoldTtlSeconds(
                    circuitState, trustScoreService.getHoldTtlSeconds(trustScore, holdTtlSeconds));
            Instant oneHourAgo = now.minus(1, ChronoUnit.HOURS);

            if (userEntity != null && userEntity.getHoldBannedUntil() != null
                    && userEntity.getHoldBannedUntil().isAfter(now)) {
                recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "BANNED", "Tài khoản đang bị tạm khóa giữ phòng", trustScore, now);
                throw new IllegalArgumentException(
                        "Tài khoản của bạn đang bị tạm hạn chế giữ phòng do nhiều lần hết hạn giữ chỗ. Vui lòng thử lại sau.");
            }

            long recentUserAttempts = 0;
            if (userId != null && !userId.isBlank()) {
                long activeUserHeldNights = roomNightLockRepository
                        .countByLockTypeAndUserIdAndExpiresAtAfter("HOLD", userId, now);
                int maxUserHeldNights = holdCircuitBreakerService.getEffectiveMaxUserHeldNights(
                        circuitState, trustScoreService.getMaxConcurrentHeldNightsPerUser(trustScore));
                if (activeUserHeldNights + nights > maxUserHeldNights) {
                    recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "CONCURRENT_LIMIT", "Vượt giới hạn đêm phòng giữ chỗ đồng thời theo tài khoản", trustScore, now);
                    throw new IllegalArgumentException(
                            "Bạn chỉ được giữ chỗ đồng thời tối đa " + maxUserHeldNights + " đêm phòng. Vui lòng hoàn tất hoặc hủy đơn đang giữ trước.");
                }

                recentUserAttempts = holdAttemptRepository.countByUserIdAndCreatedAtAfter(userId, oneHourAgo);
                int maxHourlyUser = trustScoreService.getMaxHourlyAttemptsPerUser(trustScore);
                if (recentUserAttempts >= maxHourlyUser) {
                    recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "RATE_LIMITED", "Vượt giới hạn số lần giữ phòng/giờ theo tài khoản", trustScore, now);
                    throw new IllegalArgumentException(
                            "Bạn đã vượt quá số lần giữ chỗ cho phép trong 1 giờ (" + maxHourlyUser + " lần). Vui lòng thử lại sau.");
                }
            }

            if (clientIp != null && !clientIp.isBlank()) {
                long activeIpHeldNights = roomNightLockRepository
                        .countByLockTypeAndClientIpAndExpiresAtAfter("HOLD", clientIp, now);
                if (activeIpHeldNights + nights > MAX_CONCURRENT_HELD_NIGHTS_PER_IP) {
                    recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "CONCURRENT_LIMIT", "Vượt giới hạn đêm phòng giữ chỗ đồng thời theo IP", trustScore, now);
                    throw new IllegalArgumentException(
                            "Địa chỉ mạng này đang giữ quá nhiều đêm phòng cùng lúc. Vui lòng thử lại sau.");
                }

                long recentIpAttempts = holdAttemptRepository.countByIpAddressAndCreatedAtAfter(clientIp, oneHourAgo);
                if (recentIpAttempts >= MAX_HOURLY_ATTEMPTS_PER_IP) {
                    recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                            bookingId, "RATE_LIMITED", "Vượt giới hạn số lần giữ phòng/giờ theo IP", trustScore, now);
                    throw new IllegalArgumentException(
                            "Địa chỉ mạng này đã gửi quá nhiều yêu cầu giữ chỗ trong 1 giờ. Vui lòng thử lại sau.");
                }
            }

            boolean captchaNeeded = trustScoreService.requiresCaptcha(userEntity, trustScore, recentUserAttempts, now)
                    || holdCircuitBreakerService.requiresCaptcha(circuitState);
            if (turnstileVerificationService.isEnabled()
                    && captchaNeeded
                    && !turnstileVerificationService.verifyToken(captchaToken, clientIp)) {
                recordHoldAttempt(userId, clientIp, roomId, checkInDate.toString(), checkOutDate.toString(),
                        bookingId, "CAPTCHA_REQUIRED", "Thiếu hoặc sai mã xác minh Turnstile CAPTCHA", trustScore, now);
                throw new IllegalArgumentException("Vui lòng hoàn tất xác minh CAPTCHA trước khi giữ chỗ phòng.");
            }
        } else if (!isStaff) {
            User userEntity = (userId != null && !userId.isBlank())
                    ? userRepository.findById(userId).orElse(null)
                    : null;
            trustScore = userEntity != null ? trustScoreService.resolveAndRefreshTrustScore(userId) : 30;

            if (userEntity != null && userEntity.getHoldBannedUntil() != null
                    && userEntity.getHoldBannedUntil().isAfter(now)) {
                throw new IllegalArgumentException(
                        "Tài khoản của bạn đang bị tạm hạn chế đặt phòng do nhiều lần hết hạn giữ chỗ. Vui lòng thử lại sau.");
            }

            if (userId != null && !userId.isBlank()) {
                long activeNonGuaranteedCount = bookingRepository.findByUserIdAndStatus(userId, "Chờ check-in").stream()
                        .filter(this::isNonGuaranteedBooking)
                        .count();
                if (activeNonGuaranteedCount >= MAX_ACTIVE_NON_GUARANTEED_BOOKINGS_PER_USER) {
                    throw new IllegalArgumentException(
                            "Bạn đã có tối đa 2 đơn đặt phòng không cọc đang chờ check-in. Vui lòng hoàn tất hoặc chọn đặt cọc VietQR để đặt thêm.");
                }
            }

            boolean isNewAccount = userEntity == null
                    || userEntity.getCreatedAt() == null
                    || userEntity.getCreatedAt().isAfter(now.minus(24, ChronoUnit.HOURS));
            boolean captchaNeeded = trustScore < 30 || isNewAccount;
            if (turnstileVerificationService.isEnabled()
                    && captchaNeeded
                    && !turnstileVerificationService.verifyToken(captchaToken, clientIp)) {
                throw new IllegalArgumentException("Vui lòng hoàn tất xác minh CAPTCHA trước khi đặt phòng.");
            }
        }

        return new HoldPolicyResult(trustScore, effectiveHoldTtl);
    }

    public String formatHoldDuration(long ttlSeconds) {
        if (ttlSeconds >= 60 && ttlSeconds % 60 == 0) {
            return ttlSeconds + " giây (" + (ttlSeconds / 60) + " phút)";
        }
        if (ttlSeconds >= 60) {
            return ttlSeconds + " giây (" + (ttlSeconds / 60) + " phút " + (ttlSeconds % 60) + " giây)";
        }
        return ttlSeconds + " giây";
    }

    public boolean isNonGuaranteedBooking(Booking booking) {
        if (booking == null) {
            return false;
        }
        if (BookingCommandService.GUARANTEE_NON_GUARANTEED.equalsIgnoreCase(booking.getGuaranteeType())) {
            return true;
        }
        if (BookingCommandService.GUARANTEE_GUARANTEED.equalsIgnoreCase(booking.getGuaranteeType())) {
            return false;
        }
        return booking.getDepositAmount() == null || booking.getDepositAmount() <= 0.0;
    }

    public void recordHoldAttempt(
            String userId,
            String ipAddress,
            String roomId,
            String checkIn,
            String checkOut,
            String bookingId,
            String outcome,
            String reason,
            int trustScore,
            Instant now) {
        try {
            HoldAttempt attempt = HoldAttempt.builder()
                    .id("HA-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase())
                    .userId(userId)
                    .ipAddress(ipAddress)
                    .roomId(roomId)
                    .checkIn(checkIn)
                    .checkOut(checkOut)
                    .bookingId(bookingId)
                    .outcome(outcome)
                    .reason(reason)
                    .trustScoreAtAttempt(trustScore)
                    .createdAt(now)
                    .build();
            holdAttemptRepository.save(attempt);
        } catch (Exception ex) {
            log.warn("Failed to record HoldAttempt for booking {}: {}", bookingId, ex.getMessage());
        }
    }
}
