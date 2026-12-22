package com.hotel.backend.services.saga;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentSagaService {

    private static final DateTimeFormatter TX_DATE_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private final TransactionRepository transactionRepository;

    public void initializePaymentStep(Booking booking, boolean simulateFailure) {
        if (simulateFailure) {
            throw new IllegalStateException("Mô phỏng lỗi cổng thanh toán để kiểm thử Saga Compensation");
        }
        if (booking != null && "Đang giữ chỗ".equals(booking.getStatus())) {
            log.info("Booking {} is in VietQR hold state awaiting customer payment until {}",
                    booking.getId(), booking.getHoldExpiresAt());
        }
    }

    public Transaction confirmCustomerQrPayment(Booking booking, Transaction txInput, UserPrincipal currentUser) {
        if (booking == null) {
            throw new IllegalArgumentException("Không tìm thấy đơn đặt phòng liên kết.");
        }
        String status = booking.getStatus();
        if ("Hết hạn giữ chỗ".equals(status)) {
            throw new IllegalArgumentException("Đơn đặt phòng đã hết thời gian giữ chỗ VietQR. Vui lòng đặt lại phòng.");
        }
        if ("Đã hủy".equals(status)) {
            throw new IllegalArgumentException("Đơn đặt phòng đã bị hủy, không thể xác nhận thanh toán.");
        }
        if (!"Đang giữ chỗ".equals(status)) {
            throw new IllegalArgumentException(
                    "Đơn đặt phòng không ở trạng thái đang giữ chỗ thanh toán (trạng thái hiện tại: " + status + ").");
        }

        Instant now = Instant.now();
        if (booking.getHoldExpiresAt() != null && booking.getHoldExpiresAt().isBefore(now)) {
            throw new IllegalArgumentException("Đã hết thời gian giữ chỗ thanh toán VietQR.");
        }

        double totalAmount = booking.getTotalAmount() != null ? booking.getTotalAmount() : 0.0;
        double expectedDeposit = (booking.getDepositAmount() != null && booking.getDepositAmount() > 0)
                ? booking.getDepositAmount()
                : totalAmount;
        double rawAmount;
        if (txInput != null && txInput.getAmount() != null) {
            HotelDomainUtils.validateFiniteAmount(txInput.getAmount(), 0.0, 10_000_000_000.0, "Số tiền thanh toán");
            if (txInput.getAmount() > 0) {
                if (txInput.getAmount() + 1.0 < expectedDeposit) {
                    throw new IllegalArgumentException(
                            "Số tiền thanh toán (" + Math.round(txInput.getAmount()) + "đ) thấp hơn tiền cọc yêu cầu (" + Math.round(expectedDeposit) + "đ).");
                }
                rawAmount = txInput.getAmount();
            } else {
                rawAmount = expectedDeposit;
            }
        } else {
            rawAmount = expectedDeposit;
        }
        double clampedAmount = Math.min(Math.max(expectedDeposit, rawAmount), totalAmount);

        if (txInput != null && txInput.getCustomerName() != null && txInput.getCustomerName().trim().length() > 120) {
            throw new IllegalArgumentException("Tên khách hàng trên giao dịch không được vượt quá 120 ký tự.");
        }
        String customerName = (txInput != null && txInput.getCustomerName() != null && !txInput.getCustomerName().isBlank())
                ? txInput.getCustomerName().trim()
                : booking.getCustomerName();
        if (customerName == null || customerName.isBlank()) {
            if (currentUser != null && currentUser.getFullName() != null && !currentUser.getFullName().isBlank()) {
                customerName = currentUser.getFullName();
            } else if (currentUser != null && currentUser.getUsername() != null) {
                customerName = currentUser.getUsername();
            } else {
                customerName = "Khách hàng";
            }
        }

        if (txInput != null && txInput.getType() != null && txInput.getType().trim().length() > 200) {
            throw new IllegalArgumentException("Nội dung giao dịch không được vượt quá 200 ký tự.");
        }
        String txType = (txInput != null && txInput.getType() != null && !txInput.getType().isBlank())
                ? txInput.getType().trim()
                : "Đặt cọc giữ phòng VietQR";

        ZonedDateTime nowZoned = now.atZone(RoomAvailabilityService.HOTEL_ZONE);
        String txDate = (txInput != null && txInput.getDate() != null && !txInput.getDate().isBlank())
                ? txInput.getDate().trim()
                : nowZoned.format(TX_DATE_FORMATTER);
        Integer txYear = (txInput != null && txInput.getYear() != null) ? txInput.getYear() : nowZoned.getYear();
        Integer txMonth = (txInput != null && txInput.getMonth() != null) ? txInput.getMonth() : nowZoned.getMonthValue();
        if (txYear < 1900 || txYear > 2200) {
            throw new IllegalArgumentException("Năm giao dịch không hợp lệ.");
        }
        if (txMonth < 1 || txMonth > 12) {
            throw new IllegalArgumentException("Tháng giao dịch phải từ 1 đến 12.");
        }

        String txId = (txInput != null && txInput.getId() != null && !txInput.getId().isBlank()
                && !transactionRepository.existsById(txInput.getId()))
                ? txInput.getId().trim()
                : HotelDomainUtils.generateUniqueId("TX-", transactionRepository::existsById);

        Transaction transaction = Transaction.builder()
                .id(txId)
                .bookingId(booking.getId())
                .customerName(customerName)
                .type(txType)
                .method("VietQR")
                .amount(clampedAmount)
                .date(txDate)
                .year(txYear)
                .month(txMonth)
                .staff("Cổng Online VietQR")
                .status("Chờ xác nhận")
                .createdAtInstant(now)
                .build();

        return transactionRepository.save(transaction);
    }

    public double sumPendingTransactionAmount(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return 0.0;
        }
        return transactionRepository.findByBookingId(bookingId).stream()
                .filter(tx -> tx != null && "Chờ xác nhận".equals(tx.getStatus()))
                .mapToDouble(tx -> tx.getAmount() != null ? Math.max(0.0, tx.getAmount()) : 0.0)
                .sum();
    }

    public int compensateCancelPendingTransactions(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return 0;
        }
        List<Transaction> linkedTxs = transactionRepository.findByBookingId(bookingId);
        int cancelledCount = 0;
        for (Transaction tx : linkedTxs) {
            if ("Chờ xác nhận".equals(tx.getStatus()) || "Chờ thanh toán".equals(tx.getStatus())) {
                tx.setStatus("Đã hủy");
                transactionRepository.save(tx);
                cancelledCount++;
            }
        }
        return cancelledCount;
    }
}
