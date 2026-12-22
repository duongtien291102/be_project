package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.saga.BookingSagaOrchestrator;
import com.hotel.backend.services.saga.InventoryLockService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class TransactionManagementService {

    public record TransactionConfirmResult(Transaction transaction, String message) {
    }

    private final TransactionRepository transactionRepository;
    private final BookingRepository bookingRepository;
    private final UserRepository userRepository;
    private final BookingSagaOrchestrator bookingSagaOrchestrator;
    private final InventoryLockService inventoryLockService;
    private final RoomAvailabilityService roomAvailabilityService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    public boolean isConfirmedTransaction(Transaction tx) {
        return tx != null
                && !"Chờ xác nhận".equals(tx.getStatus())
                && !"Chờ thanh toán".equals(tx.getStatus())
                && !"Đã hủy".equals(tx.getStatus());
    }

    public static boolean isOutflowTransaction(Transaction tx) {
        if (tx == null) {
            return false;
        }
        return "OUT".equalsIgnoreCase(tx.getDirection())
                || "REFUND".equalsIgnoreCase(tx.getCategory());
    }

    public double calculateConfirmedTransactionsPaid(String bookingId) {
        if (HotelDomainUtils.isBlank(bookingId)) {
            return 0.0;
        }
        return transactionRepository.findByBookingId(bookingId).stream()
                .filter(this::isConfirmedTransaction)
                .filter(tx -> !isOutflowTransaction(tx))
                .filter(tx -> !FinancialSummaryService.isServiceTransaction(tx))
                .mapToDouble(tx -> tx.getAmount() != null ? Math.max(0.0, tx.getAmount()) : 0.0)
                .sum();
    }

    public List<Transaction> getTransactions(Integer page, Integer size) {
        int safePage = page != null ? Math.max(0, page) : 0;
        int safeSize = size != null ? Math.min(Math.max(1, size), 200) : 500;
        var pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAtInstant"));
        return transactionRepository.findAllByOrderByCreatedAtInstantDesc(pageable).getContent();
    }

    public Optional<TransactionConfirmResult> confirmTransaction(String id, UserPrincipal currentUser) {
        return transactionRepository.findById(id).map(tx -> {
            if ("Đã hủy".equals(tx.getStatus())) {
                throw new IllegalArgumentException("Không thể xác nhận giao dịch đã bị hủy.");
            }
            if (!"Chờ xác nhận".equals(tx.getStatus())) {
                return new TransactionConfirmResult(tx, "Giao dịch đã được xác nhận trước đó");
            }

            String confirmerName = resolveConfirmerName(currentUser);
            tx.setStatus("Đã hoàn tất");
            if (HotelDomainUtils.isBlank(tx.getStaff()) || "Cổng Online VietQR".equals(tx.getStaff())) {
                tx.setStaff("VietQR (Duyệt: " + confirmerName + ")");
            }
            Transaction savedTx = transactionRepository.save(tx);

            applyConfirmedTxToBooking(tx);
            broadcastTransactionConfirmed(savedTx);
            auditLogService.log(
                    "APPROVE_TRANSACTION",
                    "TRANSACTION",
                    savedTx.getId(),
                    "Duyệt giao dịch " + savedTx.getId()
                            + (savedTx.getBookingId() != null ? " (Đơn " + savedTx.getBookingId() + ")" : "")
                            + " · " + HotelDomainUtils.formatVnd(savedTx.getAmount())
            );
            return new TransactionConfirmResult(savedTx, "Đã xác nhận nhận tiền cọc thành công");
        });
    }

    private static final java.util.Set<String> VALID_TX_METHODS = java.util.Set.of(
            "VietQR", "Tiền mặt", "Thẻ tín dụng", "Thẻ POS", "POS", "Chuyển khoản"
    );
    private static final java.util.Set<String> VALID_TX_STATUSES = java.util.Set.of(
            "Đã hoàn tất", "Chờ xác nhận", "Chờ thanh toán", "Đã hủy", "Thành công"
    );
    private static final java.util.Set<String> VALID_TX_CATEGORIES = java.util.Set.of(
            "SERVICE", "ROOM", "DEPOSIT", "REFUND", "PENALTY", "ADJUSTMENT"
    );

    public Transaction createTransaction(Transaction tx, UserPrincipal currentUser) {
        HotelDomainUtils.validateFiniteAmount(tx.getAmount(), 1.0, 10_000_000_000.0, "Số tiền giao dịch");
        HotelDomainUtils.validateHumanName(tx.getCustomerName(), "Tên khách hàng");
        if (HotelDomainUtils.isBlank(tx.getMethod()) || !VALID_TX_METHODS.contains(tx.getMethod().trim())) {
            throw new IllegalArgumentException("Phương thức thanh toán không hợp lệ: " + tx.getMethod());
        }
        tx.setMethod(tx.getMethod().trim());

        boolean hasFinanceAuthority = HotelDomainUtils.hasAnyAuthority(currentUser,
                "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "ROLE_RECEPTIONIST", "ROLE_CASHIER",
                "manage_finances", "room_checkin_checkout");

        if (!hasFinanceAuthority) {
            if (HotelDomainUtils.isBlank(tx.getBookingId())) {
                throw new AccessDeniedException("Chỉ nhân viên thu ngân mới được tạo giao dịch thủ công.");
            }
            Booking linkedBooking = bookingRepository.findById(tx.getBookingId())
                    .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy đơn đặt phòng liên kết."));
            if (!HotelDomainUtils.isBookingOwnedBy(linkedBooking, currentUser)) {
                throw new AccessDeniedException("Bạn không có quyền ghi nhận giao dịch cho đơn của khách hàng khác.");
            }
            if ("Đã hủy".equals(linkedBooking.getStatus())
                    || "Hết hạn giữ chỗ".equals(linkedBooking.getStatus())
                    || "Đã hoàn thành".equals(linkedBooking.getStatus())
                    || "Không đến".equals(linkedBooking.getStatus())) {
                throw new IllegalArgumentException("Đơn đặt phòng không ở trạng thái cho phép tạo giao dịch thanh toán.");
            }
            if ("Đang giữ chỗ".equals(linkedBooking.getStatus())) {
                Map<String, Object> confirmResult = bookingSagaOrchestrator.confirmCustomerQrPaymentSaga(
                        linkedBooking.getId(), tx, currentUser);
                return (Transaction) confirmResult.get("transaction");
            }
            // Self-reported online VietQR transfers must be verified by staff before counting as completed
            tx.setMethod("VietQR");
            tx.setDirection("IN");
            tx.setCategory("ROOM");
            tx.setStatus("Chờ xác nhận");
            double maxAllowed = linkedBooking.getTotalAmount() != null ? linkedBooking.getTotalAmount() : 0.0;
            tx.setAmount(Math.min(Math.max(0.0, tx.getAmount()), maxAllowed));
            tx.setStaff("Cổng Online VietQR");
        } else if (HotelDomainUtils.isBlank(tx.getStatus())) {
            tx.setStatus("Đã hoàn tất");
        } else {
            String trimmedStatus = tx.getStatus().trim();
            if (!VALID_TX_STATUSES.contains(trimmedStatus)) {
                throw new IllegalArgumentException("Trạng thái giao dịch không hợp lệ: " + tx.getStatus());
            }
            tx.setStatus(trimmedStatus);
        }

        normalizeTransactionMetadata(tx);
        tx.setCreatedAtInstant(Instant.now());
        Transaction saved = transactionRepository.save(tx);
        reconcileBookingPaidAmount(saved);
        broadcastTransactionCreated(saved);
        auditLogService.log(
                "CREATE_TRANSACTION",
                "TRANSACTION",
                saved.getId(),
                "Tạo giao dịch " + saved.getType() + " · " + HotelDomainUtils.formatVnd(saved.getAmount()) + " (" + saved.getMethod() + ")"
        );
        return saved;
    }

    private String resolveConfirmerName(UserPrincipal currentUser) {
        return userRepository.findById(currentUser.getId())
                .map(u -> {
                    if (!HotelDomainUtils.isBlank(u.getFullName())) return u.getFullName();
                    if (!HotelDomainUtils.isBlank(u.getName())) return u.getName();
                    return u.getUsername();
                })
                .orElse(currentUser.getUsername() != null ? currentUser.getUsername() : "Nhân viên");
    }

    private void applyConfirmedTxToBooking(Transaction tx) {
        if (HotelDomainUtils.isBlank(tx.getBookingId()) || isOutflowTransaction(tx)) {
            return;
        }
        bookingRepository.findById(tx.getBookingId()).ifPresent(booking -> {
            if (!"Đã hủy".equals(booking.getStatus())
                    && !"Hết hạn giữ chỗ".equals(booking.getStatus())
                    && !"Không đến".equals(booking.getStatus())) {
                double total = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;
                double currentPaid = booking.getPaidAmount() != null ? booking.getPaidAmount() : 0.0;
                double txAmt = tx.getAmount() != null ? tx.getAmount() : 0.0;
                double newPaid = Math.min(total, currentPaid + txAmt);
                booking.setPaidAmount(newPaid);
                booking.setRemainingAmount(Math.max(0.0, total - newPaid));
                if ("Đang giữ chỗ".equals(booking.getStatus()) || "Chờ xác nhận thanh toán".equals(booking.getStatus())) {
                    inventoryLockService.confirmRoomNights(booking.getId());
                    booking.setStatus("Chờ check-in");
                    booking.setHoldExpiresAt(null);
                    roomAvailabilityService.recomputeTodayRoomStatus(booking.getRoomId());
                }
                bookingRepository.save(booking);
            }
        });
    }

    private void normalizeTransactionMetadata(Transaction tx) {
        if (!HotelDomainUtils.isBlank(tx.getCategory())) {
            String normalizedCat = tx.getCategory().trim().toUpperCase();
            if (!VALID_TX_CATEGORIES.contains(normalizedCat)) {
                throw new IllegalArgumentException("Danh mục giao dịch không hợp lệ: " + tx.getCategory());
            }
            tx.setCategory(normalizedCat);
        } else {
            tx.setCategory(null);
        }
        if (!HotelDomainUtils.isBlank(tx.getDirection())) {
            String normalizedDir = tx.getDirection().trim().toUpperCase();
            if (!"IN".equals(normalizedDir) && !"OUT".equals(normalizedDir)) {
                throw new IllegalArgumentException("Chiều giao dịch không hợp lệ (chấp nhận: IN hoặc OUT).");
            }
            tx.setDirection("REFUND".equalsIgnoreCase(tx.getCategory()) ? "OUT" : normalizedDir);
        } else {
            tx.setDirection("REFUND".equalsIgnoreCase(tx.getCategory()) ? "OUT" : "IN");
        }
        if (HotelDomainUtils.isBlank(tx.getId()) || transactionRepository.existsById(tx.getId())) {
            tx.setId(HotelDomainUtils.generateUniqueId("TX-", transactionRepository::existsById));
        }
        if (tx.getCreatedAtInstant() == null) {
            tx.setCreatedAtInstant(Instant.now());
        }
        var txZoned = tx.getCreatedAtInstant().atZone(RoomAvailabilityService.HOTEL_ZONE);
        if (tx.getYear() == null) {
            tx.setYear(txZoned.getYear());
        }
        if (tx.getMonth() == null) {
            tx.setMonth(txZoned.getMonthValue());
        }
    }

    private void reconcileBookingPaidAmount(Transaction saved) {
        if (!isConfirmedTransaction(saved)
                || isOutflowTransaction(saved)
                || FinancialSummaryService.isServiceTransaction(saved)
                || HotelDomainUtils.isBlank(saved.getBookingId())) {
            return;
        }
        bookingRepository.findById(saved.getBookingId().trim()).ifPresent(linkedBooking -> {
            if ("Đã hủy".equals(linkedBooking.getStatus())
                    || "Hết hạn giữ chỗ".equals(linkedBooking.getStatus())
                    || "Không đến".equals(linkedBooking.getStatus())) {
                return;
            }
            double total = linkedBooking.getTotalAmount() != null ? Math.max(0.0, linkedBooking.getTotalAmount()) : 0.0;
            double existingPaid = linkedBooking.getPaidAmount() != null ? Math.max(0.0, linkedBooking.getPaidAmount()) : 0.0;
            double confirmedTxPaid = calculateConfirmedTransactionsPaid(linkedBooking.getId());
            if (confirmedTxPaid > existingPaid) {
                double nextPaid = Math.min(total, confirmedTxPaid);
                linkedBooking.setPaidAmount(nextPaid);
                linkedBooking.setRemainingAmount(Math.max(0.0, total - nextPaid));
                bookingRepository.save(linkedBooking);
            }
        });
    }

    private void broadcastTransactionConfirmed(Transaction savedTx) {
        Map<String, Object> confirmPayload = new LinkedHashMap<>();
        confirmPayload.put("id", savedTx.getId());
        confirmPayload.put("bookingId", savedTx.getBookingId());
        confirmPayload.put("customerName", savedTx.getCustomerName());
        confirmPayload.put("amount", savedTx.getAmount());
        confirmPayload.put("method", savedTx.getMethod());
        confirmPayload.put("status", savedTx.getStatus());
        realtimeNotificationService.broadcast("TRANSACTION_CONFIRMED", confirmPayload);
    }

    private void broadcastTransactionCreated(Transaction saved) {
        Map<String, Object> txPayload = new LinkedHashMap<>();
        txPayload.put("id", saved.getId());
        txPayload.put("bookingId", saved.getBookingId());
        txPayload.put("customerName", saved.getCustomerName());
        txPayload.put("amount", saved.getAmount());
        txPayload.put("method", saved.getMethod());
        txPayload.put("status", saved.getStatus());
        txPayload.put("type", saved.getType());
        txPayload.put("date", saved.getDate());
        realtimeNotificationService.broadcast("TRANSACTION_CREATED", txPayload);
    }
}
