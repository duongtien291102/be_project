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
import org.springframework.data.mongodb.core.FindAndModifyOptions;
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
        String id = HotelDomainUtils.generateUniqueId("RF-", refundRequestRepository::existsById);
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

        RefundRequest saved = refundRequestRepository.save(refund);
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

    public RefundRequest completeRefund(String id, RefundActionRequest req, UserPrincipal actor) {
        RefundRequest rf = refundRequestRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy yêu cầu hoàn tiền: " + id));

        boolean canApprove = HotelDomainUtils.hasAnyAuthority(
                actor, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "approve_refund");
        String previousStatus = rf.getStatus();
        if (STATUS_PENDING.equals(previousStatus)) {
            if (!canApprove) {
                throw new AccessDeniedException(
                        "Yêu cầu hoàn tiền cần được Quản lý duyệt (APPROVED) trước khi thu ngân xác nhận chi hoàn.");
            }
        } else if (!STATUS_APPROVED.equals(previousStatus)) {
            throw new IllegalStateException(
                    "Chỉ có thể hoàn tất yêu cầu hoàn tiền đã được duyệt (hiện tại: " + previousStatus + ").");
        }

        String requestedMethod = req != null && !HotelDomainUtils.isBlank(req.getRefundMethod())
                ? req.getRefundMethod().trim()
                : (!HotelDomainUtils.isBlank(rf.getRefundMethod()) ? rf.getRefundMethod() : "VietQR");
        java.util.Set<String> validRefundMethods = java.util.Set.of(
                "VietQR", "Chuyển khoản", "Tiền mặt", "Thẻ tín dụng", METHOD_CREDIT_VOUCHER
        );
        if (!validRefundMethods.contains(requestedMethod)) {
            throw new IllegalArgumentException("Phương thức hoàn tiền không hợp lệ: " + requestedMethod);
        }

        String actorName = resolveActorName(actor);
        Instant now = Instant.now();
        String transferRef = req != null ? trimToNull(req.getBankTransferRef()) : null;

        List<String> claimableStatuses = canApprove
                ? List.of(STATUS_APPROVED, STATUS_PENDING)
                : List.of(STATUS_APPROVED);
        Query claimQuery = Query.query(Criteria.where("_id").is(id).and("status").in(claimableStatuses));
        Update claimUpdate = new Update()
                .set("status", STATUS_PROCESSING)
                .set("processedBy", actorName)
                .set("updatedAt", now);
        if (STATUS_PENDING.equals(previousStatus) && canApprove) {
            claimUpdate.set("approvedBy", actorName).set("approvedAt", now);
        }
        RefundRequest claimed = mongoTemplate.findAndModify(
                claimQuery,
                claimUpdate,
                FindAndModifyOptions.options().returnNew(true),
                RefundRequest.class);
        if (claimed == null) {
            throw new IllegalStateException(
                    "Yêu cầu hoàn tiền đang được nhân viên khác xử lý hoặc đã hoàn tất. Vui lòng tải lại trang.");
        }

        boolean payoutCommitted = false;
        try {
            double amount = claimed.getRefundableAmount() != null ? Math.max(0.0, claimed.getRefundableAmount()) : 0.0;
            Transaction savedTx = null;
            if (METHOD_CREDIT_VOUCHER.equalsIgnoreCase(requestedMethod)) {
                claimed.setRefundMethod(METHOD_CREDIT_VOUCHER);
                Optional<Booking> bookingOpt = bookingRepository.findById(claimed.getBookingId());
                if (bookingOpt.isPresent()) {
                    Booking b = bookingOpt.get();
                    double existingCredit = b.getCreditBalance() != null ? Math.max(0.0, b.getCreditBalance()) : 0.0;
                    b.setCreditBalance(existingCredit + amount);
                    b.setRefundStatus("CREDIT_HELD");
                    bookingRepository.save(b);
                    payoutCommitted = true;
                }
            } else {
                claimed.setRefundMethod(requestedMethod);
                if (amount > 0.0) {
                    if (transactionRepository.existsByRefundRequestId(claimed.getId())) {
                        throw new IllegalStateException("Yêu cầu hoàn tiền này đã có giao dịch chi hoàn trước đó.");
                    }
                    var zoned = now.atZone(RoomAvailabilityService.HOTEL_ZONE);
                    Transaction outflow = Transaction.builder()
                            .id(HotelDomainUtils.generateUniqueId("TX-", transactionRepository::existsById))
                            .bookingId(claimed.getBookingId())
                            .customerName(claimed.getCustomerName() != null ? claimed.getCustomerName() : "Khách hàng")
                            .type("Hoàn tiền đơn " + claimed.getBookingId())
                            .category("REFUND")
                            .direction("OUT")
                            .method(requestedMethod)
                            .amount(amount)
                            .date(TX_DATE_FORMATTER.format(now))
                            .year(zoned.getYear())
                            .month(zoned.getMonthValue())
                            .staff(actorName)
                            .status("Đã hoàn tất")
                            .refundRequestId(claimed.getId())
                            .referenceCode(transferRef)
                            .createdAtInstant(now)
                            .build();
                    try {
                        savedTx = transactionRepository.save(outflow);
                        payoutCommitted = true;
                    } catch (DuplicateKeyException ex) {
                        throw new IllegalStateException("Yêu cầu hoàn tiền đã được chi hoàn bởi thao tác khác.", ex);
                    }
                    claimed.setRefundTransactionId(savedTx.getId());
                    broadcastTransactionCreated(savedTx);
                }
                bookingRepository.findById(claimed.getBookingId()).ifPresent(b -> {
                    b.setRefundStatus(STATUS_COMPLETED);
                    bookingRepository.save(b);
                });
            }

            claimed.setStatus(STATUS_COMPLETED);
            claimed.setProcessedBy(actorName);
            claimed.setProcessedAt(now);
            claimed.setBankTransferRef(transferRef);
            claimed.setPayoutNote(req != null ? trimToNull(req.getNote()) : null);
            claimed.setUpdatedAt(now);

            RefundRequest saved = refundRequestRepository.save(claimed);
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
        } catch (Exception ex) {
            if (!payoutCommitted) {
                try {
                    Query rollbackQuery = Query.query(Criteria.where("_id").is(id).and("status").is(STATUS_PROCESSING));
                    Update rollbackUpdate = new Update()
                            .set("status", previousStatus)
                            .unset("processedBy")
                            .set("updatedAt", Instant.now());
                    if (STATUS_PENDING.equals(previousStatus) && canApprove) {
                        rollbackUpdate.unset("approvedBy").unset("approvedAt");
                    }
                    mongoTemplate.updateFirst(rollbackQuery, rollbackUpdate, RefundRequest.class);
                } catch (Exception rollbackEx) {
                    log.warn("Failed to revert RefundRequest {} from PROCESSING to {}: {}",
                            id, previousStatus, rollbackEx.getMessage());
                }
            }
            throw ex;
        }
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
