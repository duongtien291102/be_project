package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.RefundActionRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RefundRequestRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefundManagementService {

    public static final String STATUS_PENDING = "PENDING_APPROVAL";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String METHOD_CREDIT_VOUCHER = "CREDIT_VOUCHER";
    private static final DateTimeFormatter TX_DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(RoomAvailabilityService.HOTEL_ZONE);
    private static final Set<String> OPEN_REFUND_STATUSES = Set.of(STATUS_PENDING, STATUS_APPROVED);

    private final RefundRequestRepository refundRequestRepository;
    private final BookingRepository bookingRepository;
    private final TransactionRepository transactionRepository;
    private final UserRepository userRepository;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;
    private final MongoTemplate mongoTemplate;

    public java.util.Optional<RefundRequest> findPreparedCancellationRefund(String bookingId) {
        return refundRequestRepository.findById("RF-CXL-" + bookingId);
    }

    public RefundRequest createRefundRequest(
            Booking booking,
            String reasonType,
            String policyCode,
            double originalPaidAmount,
            double penaltyAmount,
            double refundableAmount,
            boolean overrideApplied,
            String overrideReason,
            String bankName,
            String bankAccountNo,
            String bankAccountName,
            String requestNote,
            UserPrincipal actor) {
        if (booking == null || refundableAmount <= 0.0) {
            return null;
        }
        Instant now = Instant.now();
        boolean cancellation = "CANCELLATION".equals(reasonType);
        String id = cancellation ? "RF-CXL-" + booking.getId()
                : HotelDomainUtils.generateUniqueId("RF-", refundRequestRepository::existsById);
        if (cancellation) {
            var existing = findPreparedCancellationRefund(booking.getId());
            if (existing.isPresent()) return existing.get();
        }
        String actorName = resolveActorName(actor);

        RefundRequest refund = RefundRequest.builder()
                .id(id)
                .bookingId(booking.getId())
                .userId(booking.getUserId())
                .customerName(booking.getCustomerName())
                .phone(booking.getPhone())
                .roomId(booking.getRoomId())
                .roomName(booking.getRoomName())
                .reasonType(reasonType)
                .policyCode(policyCode)
                .originalPaidAmount(Math.max(0.0, originalPaidAmount))
                .penaltyAmount(Math.max(0.0, penaltyAmount))
                .refundableAmount(Math.max(0.0, refundableAmount))
                .overrideApplied(overrideApplied)
                .overrideReason(overrideReason)
                .refundMethod("VietQR")
                .bankName(trimToNull(bankName))
                .bankAccountNo(trimToNull(bankAccountNo))
                .bankAccountName(trimToNull(bankAccountName))
                .status(STATUS_PENDING)
                .requestedBy(actorName)
                .requestedAt(now)
                .requestNote(trimToNull(requestNote))
                .createdAt(now)
                .updatedAt(now)
                .build();

        RefundRequest saved;
        try {
            saved = cancellation ? refundRequestRepository.insert(refund) : refundRequestRepository.save(refund);
        } catch (DuplicateKeyException e) {
            if (!cancellation) throw e;
            return refundRequestRepository.findById(id).orElseThrow(() -> e);
        }
        broadcastRefundUpdated(saved);
        auditLogService.log(
                "CREATE_REFUND_REQUEST",
                "REFUND",
                saved.getId(),
                "Tạo yêu cầu hoàn tiền " + saved.getId()
                        + " cho đơn " + saved.getBookingId()
                        + " · Lý do: " + reasonType
                        + " · Hoàn: " + HotelDomainUtils.formatVnd(saved.getRefundableAmount())
        );
        return saved;
    }

    public List<RefundRequest> listRefunds(String status, UserPrincipal currentUser) {
        boolean isStaff = HotelDomainUtils.isStaffBookingHandler(currentUser);
        if (!isStaff) {
            if (currentUser == null || HotelDomainUtils.isBlank(currentUser.getId())) {
                return List.of();
            }
            List<RefundRequest> own = refundRequestRepository.findByUserIdOrderByCreatedAtDesc(currentUser.getId());
            if (HotelDomainUtils.isBlank(status) || "ALL".equalsIgnoreCase(status.trim())) {
                return own;
            }
            String norm = status.trim().toUpperCase();
            return own.stream().filter(r -> norm.equalsIgnoreCase(r.getStatus())).toList();
        }

        if (HotelDomainUtils.isBlank(status) || "ALL".equalsIgnoreCase(status.trim())) {
            return refundRequestRepository.findAllByOrderByCreatedAtDesc();
        }
        return refundRequestRepository.findByStatusOrderByCreatedAtDesc(status.trim().toUpperCase());
    }

    public RefundRequest approveRefund(String id, RefundActionRequest req, UserPrincipal actor) {
        RefundRequest rf = refundRequestRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu hoàn tiền: " + id));
        ensureCancellationCommitted(rf);
        if (!STATUS_PENDING.equals(rf.getStatus())) {
            throw new IllegalStateException("Chỉ có thể duyệt yêu cầu đang ở trạng thái PENDING_APPROVAL (hiện tại: " + rf.getStatus() + ").");
        }

        if (req != null && req.getOverrideFeeAmount() != null) {
            if (HotelDomainUtils.isBlank(req.getOverrideReason())) {
                throw new IllegalArgumentException("Vui lòng nhập lý do điều chỉnh phí phạt khi duyệt hoàn tiền.");
            }
            double originalPaid = rf.getOriginalPaidAmount() != null ? rf.getOriginalPaidAmount() : 0.0;
            HotelDomainUtils.validateFiniteAmount(
                    req.getOverrideFeeAmount(), 0.0, originalPaid, "Phí khấu trừ điều chỉnh");
            double newPenalty = req.getOverrideFeeAmount();
            rf.setPenaltyAmount(newPenalty);
            rf.setRefundableAmount(Math.max(0.0, originalPaid - newPenalty));
            rf.setOverrideApplied(true);
            rf.setOverrideReason(req.getOverrideReason().trim());
        }

        Instant now = Instant.now();
        rf.setStatus(STATUS_APPROVED);
        rf.setApprovedBy(resolveActorName(actor));
        rf.setApprovedAt(now);
        rf.setApprovalNote(req != null ? trimToNull(req.getNote()) : null);
        rf.setUpdatedAt(now);

        RefundRequest saved = refundRequestRepository.save(rf);
        bookingRepository.findById(saved.getBookingId()).ifPresent(b -> {
            b.setCancellationFee(saved.getPenaltyAmount());
            b.setRefundAmount(saved.getRefundableAmount());
            b.setRefundStatus(STATUS_APPROVED);
            bookingRepository.save(b);
        });

        broadcastRefundUpdated(saved);
        auditLogService.log(
                "APPROVE_REFUND",
                "REFUND",
                saved.getId(),
                "Duyệt yêu cầu hoàn tiền " + saved.getId()
                        + " (Đơn " + saved.getBookingId() + ")"
                        + " · Số tiền hoàn: " + HotelDomainUtils.formatVnd(saved.getRefundableAmount())
                        + (saved.isOverrideApplied() ? " · Override: " + saved.getOverrideReason() : "")
        );
        return saved;
    }

    private void ensureCancellationCommitted(RefundRequest refund) {
        if ("CANCELLATION".equals(refund.getReasonType()) && bookingRepository.findById(refund.getBookingId())
                .filter(booking -> "Đã hủy".equals(booking.getStatus())).isEmpty()) {
            throw new IllegalStateException("Đơn đặt phòng chưa hoàn tất hủy.");
        }
    }

    private RefundRequest claimRefundCompletion(RefundRequest refund, RefundActionRequest request, UserPrincipal actor) {
        boolean pending = STATUS_PENDING.equals(refund.getStatus());
        if (pending && !HotelDomainUtils.hasAnyAuthority(
                actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "approve_refund")) {
            throw new AccessDeniedException("Yêu cầu hoàn tiền cần được Quản lý duyệt trước khi chi hoàn.");
        }
        if (!pending && !STATUS_APPROVED.equals(refund.getStatus())) {
            throw new IllegalStateException("Chỉ có thể hoàn tất yêu cầu đã được duyệt.");
        }

        String method = request != null && !HotelDomainUtils.isBlank(request.getRefundMethod())
                ? request.getRefundMethod().trim()
                : (!HotelDomainUtils.isBlank(refund.getRefundMethod()) ? refund.getRefundMethod() : "VietQR");
        if (!Set.of("VietQR", "Chuyển khoản", "Tiền mặt", "Thẻ tín dụng", METHOD_CREDIT_VOUCHER).contains(method)) {
            throw new IllegalArgumentException("Phương thức hoàn tiền không hợp lệ: " + method);
        }

        Instant now = Instant.now();
        String actorName = resolveActorName(actor);
        if (pending) {
            refund.setApprovedBy(actorName);
            refund.setApprovedAt(now);
        }
        refund.setStatus(STATUS_PROCESSING);
        refund.setRefundMethod(method);
        refund.setProcessedBy(actorName);
        refund.setProcessedAt(now);
        refund.setBankTransferRef(request != null ? trimToNull(request.getBankTransferRef()) : null);
        refund.setPayoutNote(request != null ? trimToNull(request.getNote()) : null);
        refund.setUpdatedAt(now);
        try {
            return refundRequestRepository.save(refund);
        } catch (OptimisticLockingFailureException e) {
            throw new IllegalStateException("Yêu cầu hoàn tiền vừa được cập nhật. Vui lòng tải lại.", e);
        }
    }

    public RefundRequest completeRefund(String id, RefundActionRequest req, UserPrincipal actor) {
        RefundRequest rf = refundRequestRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu hoàn tiền: " + id));

        if (STATUS_COMPLETED.equals(rf.getStatus())) return rf;
        ensureCancellationCommitted(rf);
        if (!STATUS_PROCESSING.equals(rf.getStatus())) {
            rf = claimRefundCompletion(rf, req, actor);
        }
        final RefundRequest processing = rf;
        String actorName = rf.getProcessedBy();
        Instant now = rf.getProcessedAt();
        String requestedMethod = rf.getRefundMethod();
        String transferRef = rf.getBankTransferRef();
        double amount = rf.getRefundableAmount() != null ? Math.max(0.0, rf.getRefundableAmount()) : 0.0;

        Transaction savedTx = null;
        if (METHOD_CREDIT_VOUCHER.equalsIgnoreCase(requestedMethod)) {
            rf.setRefundMethod(METHOD_CREDIT_VOUCHER);
            mongoTemplate.updateFirst(
                    Query.query(Criteria.where("_id").is(rf.getBookingId()).and("creditBalance").isNull()),
                    new Update().set("creditBalance", 0.0), Booking.class);
            mongoTemplate.updateFirst(
                    Query.query(
                            Criteria.where("_id").is(rf.getBookingId())
                                    .and("appliedRefundCredits").ne(rf.getId())),
                    new Update()
                            .addToSet("appliedRefundCredits", rf.getId())
                            .inc("creditBalance", amount).set("refundStatus", "CREDIT_HELD"),
                    Booking.class);
        } else {
            rf.setRefundMethod(requestedMethod);
            if (amount > 0.0) {
                var zoned = now.atZone(RoomAvailabilityService.HOTEL_ZONE);
                Transaction outflow = Transaction.builder()
                        .id("TX-REFUND-" + rf.getId())
                        .bookingId(rf.getBookingId())
                        .customerName(rf.getCustomerName() != null ? rf.getCustomerName() : "Khách hàng")
                        .type("Hoàn tiền đơn " + rf.getBookingId())
                        .category("REFUND")
                        .direction("OUT")
                        .method(requestedMethod)
                        .amount(amount)
                        .date(TX_DATE_FORMATTER.format(now))
                        .year(zoned.getYear())
                        .month(zoned.getMonthValue())
                        .staff(actorName)
                        .status("Đã hoàn tất")
                        .refundRequestId(rf.getId())
                        .referenceCode(transferRef)
                        .createdAtInstant(now)
                        .build();
                try {
                    savedTx = transactionRepository.insert(outflow);
                    broadcastTransactionCreated(savedTx);
                } catch (DuplicateKeyException e) {
                    savedTx = transactionRepository.findById(outflow.getId()).orElseThrow(() -> e);
                }
                rf.setRefundTransactionId(savedTx.getId());
            }
            bookingRepository.findById(rf.getBookingId()).ifPresent(b -> {
                b.setRefundStatus(STATUS_COMPLETED);
                bookingRepository.save(b);
            });
        }

        rf.setStatus(STATUS_COMPLETED);
        rf.setUpdatedAt(Instant.now());

        RefundRequest saved;
        try {
            saved = refundRequestRepository.save(rf);
        } catch (OptimisticLockingFailureException e) {
            return refundRequestRepository.findById(processing.getId())
                    .filter(current -> STATUS_COMPLETED.equals(current.getStatus()))
                    .orElseThrow(() -> e);
        }
        broadcastRefundUpdated(saved);
        auditLogService.log(
                "COMPLETE_REFUND",
                "REFUND",
                saved.getId(),
                "Hoàn tất chi hoàn tiền " + saved.getId()
                        + " (Đơn " + saved.getBookingId() + ")"
                        + " · " + HotelDomainUtils.formatVnd(amount)
                        + " · Kênh: " + saved.getRefundMethod()
                        + (transferRef != null ? " · UNC/Ref: " + transferRef : "")
        );
        return saved;

    }

    public void compensateRollbackRefundRequest(String refundId, String reason) {
        if (HotelDomainUtils.isBlank(refundId)) {
            return;
        }
        refundRequestRepository.findById(refundId).ifPresent(rf -> {
            if (!STATUS_PENDING.equals(rf.getStatus()) || !HotelDomainUtils.isBlank(rf.getRefundTransactionId())) {
                return;
            }
            try {
                refundRequestRepository.deleteById(refundId);
                log.warn("Rolled back (deleted) RefundRequest {} for booking {}: {}",
                        refundId, rf.getBookingId(), reason);
            } catch (Exception ex) {
                log.warn("Failed to delete RefundRequest {} during rollback ({}), marking CANCELLED: {}",
                        refundId, reason, ex.getMessage());
                rf.setStatus(STATUS_CANCELLED);
                rf.setRejectReason(trimToNull(reason));
                rf.setUpdatedAt(Instant.now());
                RefundRequest cancelled = refundRequestRepository.save(rf);
                broadcastRefundUpdated(cancelled);
            }
        });
    }

    public RefundRequest rejectRefund(String id, RefundActionRequest req, UserPrincipal actor) {
        RefundRequest rf = refundRequestRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu hoàn tiền: " + id));
        if (!OPEN_REFUND_STATUSES.contains(rf.getStatus())) {
            throw new IllegalStateException("Không thể từ chối yêu cầu ở trạng thái: " + rf.getStatus());
        }
        String rejectReason = req != null ? trimToNull(req.getRejectReason()) : null;
        if (rejectReason == null && req != null) {
            rejectReason = trimToNull(req.getNote());
        }
        if (rejectReason == null) {
            throw new IllegalArgumentException("Vui lòng nhập lý do từ chối hoàn tiền.");
        }

        Instant now = Instant.now();
        rf.setStatus(STATUS_REJECTED);
        rf.setRejectedBy(resolveActorName(actor));
        rf.setRejectedAt(now);
        rf.setRejectReason(rejectReason);
        rf.setUpdatedAt(now);

        RefundRequest saved = refundRequestRepository.save(rf);
        bookingRepository.findById(saved.getBookingId()).ifPresent(b -> {
            b.setRefundStatus(STATUS_REJECTED);
            bookingRepository.save(b);
        });

        broadcastRefundUpdated(saved);
        auditLogService.log(
                "REJECT_REFUND",
                "REFUND",
                saved.getId(),
                "Từ chối yêu cầu hoàn tiền " + saved.getId()
                        + " (Đơn " + saved.getBookingId() + ") · Lý do: " + rejectReason
        );
        return saved;
    }

    public int cancelOpenRefundsForBooking(String bookingId, String reason) {
        if (HotelDomainUtils.isBlank(bookingId)) {
            return 0;
        }
        List<RefundRequest> list = refundRequestRepository.findByBookingIdOrderByCreatedAtDesc(bookingId);
        int count = 0;
        Instant now = Instant.now();
        for (RefundRequest rf : list) {
            if (OPEN_REFUND_STATUSES.contains(rf.getStatus())) {
                rf.setStatus(STATUS_CANCELLED);
                rf.setRejectReason(trimToNull(reason));
                rf.setUpdatedAt(now);
                RefundRequest saved = refundRequestRepository.save(rf);
                broadcastRefundUpdated(saved);
                count++;
            }
        }
        return count;
    }

    private String resolveActorName(UserPrincipal actor) {
        if (actor == null) {
            return "Hệ thống";
        }
        if (!HotelDomainUtils.isBlank(actor.getId())) {
            return userRepository.findById(actor.getId())
                    .map(u -> {
                        if (!HotelDomainUtils.isBlank(u.getFullName())) return u.getFullName();
                        if (!HotelDomainUtils.isBlank(u.getName())) return u.getName();
                        return u.getUsername();
                    })
                    .orElse(actor.getUsername() != null ? actor.getUsername() : "Nhân viên");
        }
        return actor.getUsername() != null ? actor.getUsername() : "Nhân viên";
    }

    private String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private void broadcastRefundUpdated(RefundRequest rf) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", rf.getId());
        payload.put("bookingId", rf.getBookingId());
        payload.put("customerName", rf.getCustomerName());
        payload.put("roomId", rf.getRoomId());
        payload.put("reasonType", rf.getReasonType());
        payload.put("refundableAmount", rf.getRefundableAmount());
        payload.put("penaltyAmount", rf.getPenaltyAmount());
        payload.put("status", rf.getStatus());
        realtimeNotificationService.broadcast("REFUND_UPDATED", payload);
    }

    private void broadcastTransactionCreated(Transaction tx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", tx.getId());
        payload.put("bookingId", tx.getBookingId());
        payload.put("customerName", tx.getCustomerName());
        payload.put("amount", tx.getAmount());
        payload.put("method", tx.getMethod());
        payload.put("status", tx.getStatus());
        payload.put("type", tx.getType());
        payload.put("category", tx.getCategory());
        payload.put("direction", tx.getDirection());
        payload.put("date", tx.getDate());
        realtimeNotificationService.broadcast("TRANSACTION_CREATED", payload);
    }
}
