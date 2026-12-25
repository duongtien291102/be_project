package com.hotel.backend;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CancelBookingRequest;
import com.hotel.backend.dto.NoShowRequest;
import com.hotel.backend.dto.RefundActionRequest;
import com.hotel.backend.dto.RescheduleBookingRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.BookingSaga;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.BookingSagaRepository;
import com.hotel.backend.repositories.RefundRequestRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.TransactionRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.CancellationPolicyService;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RefundManagementService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.TrustScoreService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.services.saga.BookingCancellationSagaHandler;
import com.hotel.backend.services.saga.BookingCommandService;
import com.hotel.backend.services.saga.BookingModificationSagaHandler;
import com.hotel.backend.services.saga.BookingNoShowSagaHandler;
import com.hotel.backend.services.saga.BookingRescheduleSagaHandler;
import com.hotel.backend.services.saga.InventoryLockService;
import com.hotel.backend.services.saga.PaymentSagaService;
import com.hotel.backend.services.saga.SagaEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BookingLifecycleAndRefundUnitTest {

    @Mock private BookingRepository bookingRepository;
    @Mock private BookingSagaRepository bookingSagaRepository;
    @Mock private RoomRepository roomRepository;
    @Mock private RefundRequestRepository refundRequestRepository;
    @Mock private TransactionRepository transactionRepository;
    @Mock private UserRepository userRepository;
    @Mock private PaymentSagaService paymentSagaService;
    @Mock private InventoryLockService inventoryLockService;
    @Mock private RoomAvailabilityService roomAvailabilityService;
    @Mock private WaitlistService waitlistService;
    @Mock private CustomerCrmService customerCrmService;
    @Mock private TrustScoreService trustScoreService;
    @Mock private RealtimeNotificationService realtimeNotificationService;
    @Mock private AuditLogService auditLogService;
    @Mock private SagaEventPublisher sagaEventPublisher;
    @Mock private MongoTemplate mongoTemplate;

    private CancellationPolicyService policyService;
    private BookingCommandService commandService;
    private RefundManagementService refundService;
    private BookingCancellationSagaHandler cancelHandler;
    private BookingRescheduleSagaHandler rescheduleHandler;
    private BookingNoShowSagaHandler noShowHandler;
    private BookingModificationSagaHandler modificationHandler;

    private UserPrincipal managerPrincipal;
    private UserPrincipal cashierPrincipal;
    private UserPrincipal guestPrincipal;
    private Room deluxeRoom;

    @BeforeEach
    void setUp() {
        policyService = new CancellationPolicyService();
        commandService = new BookingCommandService(bookingRepository);
        refundService = new RefundManagementService(
                refundRequestRepository, bookingRepository, transactionRepository,
                userRepository, realtimeNotificationService, auditLogService, mongoTemplate);
        cancelHandler = new BookingCancellationSagaHandler(
                bookingRepository, bookingSagaRepository, roomRepository, policyService,
                refundService, paymentSagaService, inventoryLockService,
                roomAvailabilityService, waitlistService, customerCrmService, sagaEventPublisher);
        rescheduleHandler = new BookingRescheduleSagaHandler(
                bookingRepository, bookingSagaRepository, roomRepository, policyService,
                commandService, refundService, inventoryLockService,
                roomAvailabilityService, waitlistService, sagaEventPublisher);
        noShowHandler = new BookingNoShowSagaHandler(
                bookingRepository, bookingSagaRepository, roomRepository, policyService,
                refundService, paymentSagaService, inventoryLockService,
                roomAvailabilityService, waitlistService, trustScoreService,
                customerCrmService, sagaEventPublisher);
        modificationHandler = new BookingModificationSagaHandler(
                roomRepository, bookingRepository, bookingSagaRepository,
                roomAvailabilityService, inventoryLockService, commandService,
                paymentSagaService, sagaEventPublisher, customerCrmService);

        managerPrincipal = new UserPrincipal(
                "mgr-1", "manager", "pw", "manager@hotel.vn", "Manager", true,
                List.of(new SimpleGrantedAuthority("ROLE_MANAGER"), new SimpleGrantedAuthority("approve_refund")));
        cashierPrincipal = new UserPrincipal(
                "csh-1", "cashier", "pw", "cashier@hotel.vn", "Cashier", true,
                List.of(new SimpleGrantedAuthority("ROLE_CASHIER"), new SimpleGrantedAuthority("process_refund")));
        guestPrincipal = new UserPrincipal(
                "usr-1", "guest", "pw", "guest@hotel.vn", "Guest", true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        deluxeRoom = Room.builder().id("R-101").name("Deluxe Ocean").price(2_000_000.0).status("Trống").maxGuests(2).build();

        lenient().when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(bookingSagaRepository.save(any(BookingSaga.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(refundRequestRepository.save(any(RefundRequest.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(refundRequestRepository.insert(any(RefundRequest.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(transactionRepository.insert(any(Transaction.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(roomRepository.findById("R-101")).thenReturn(Optional.of(deluxeRoom));
        lenient().when(userRepository.findById(any())).thenReturn(Optional.empty());
    }

    @Test
    void paidCancellationCreatesRefundRequestAndReleasesLocks() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(5);
        Booking booking = Booking.builder()
                .id("BK-CXL-1").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString()).nights(2)
                .totalAmount(4_000_000.0).paidAmount(2_000_000.0).remainingAmount(2_000_000.0)
                .status("Chờ check-in").cancellationPolicyCode("FLEXIBLE_72H").build();
        when(bookingRepository.findById("BK-CXL-1")).thenReturn(Optional.of(booking));

        CancelBookingRequest req = CancelBookingRequest.builder()
                .reason("Đổi kế hoạch công tác").resolution("REFUND")
                .bankName("MB Bank").bankAccountNo("0123456789").bankAccountName("NGUYEN VAN A").build();

        when(refundRequestRepository.insert(any(RefundRequest.class)))
                .thenThrow(new IllegalStateException("Database unavailable"))
                .thenAnswer(inv -> inv.getArgument(0));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> cancelHandler.cancelBookingWithPolicySaga("BK-CXL-1", req, guestPrincipal, false));
        assertThat(booking.getStatus()).isEqualTo("Chờ check-in");
        verify(bookingRepository, never()).save(any());
        verify(inventoryLockService, never()).releaseRoomNights("BK-CXL-1");

        Booking result = cancelHandler.cancelBookingWithPolicySaga("BK-CXL-1", req, guestPrincipal, false);

        assertThat(result.getStatus()).isEqualTo("Đã hủy");
        assertThat(result.getCancellationFee()).isEqualTo(0.0);
        assertThat(result.getRefundAmount()).isEqualTo(2_000_000.0);
        assertThat(result.getRefundStatus()).isEqualTo("PENDING_APPROVAL");
        verify(inventoryLockService).releaseRoomNights("BK-CXL-1");

        ArgumentCaptor<RefundRequest> rfCap = ArgumentCaptor.forClass(RefundRequest.class);
        verify(refundRequestRepository, org.mockito.Mockito.times(2)).insert(rfCap.capture());
        assertThat(rfCap.getValue().getRefundableAmount()).isEqualTo(2_000_000.0);
        assertThat(rfCap.getValue().getBankAccountNo()).isEqualTo("0123456789");
    }

    @Test
    void cancellationKeepCreditStoresCreditWithoutRefundRequest() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(5);
        Booking booking = Booking.builder()
                .id("BK-CXL-2").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString()).nights(2)
                .totalAmount(4_000_000.0).paidAmount(2_000_000.0).creditBalance(0.0)
                .status("Chờ check-in").cancellationPolicyCode("FLEXIBLE_72H").build();
        when(bookingRepository.findById("BK-CXL-2")).thenReturn(Optional.of(booking));

        CancelBookingRequest req = CancelBookingRequest.builder()
                .reason("Muốn bảo lưu").resolution("KEEP_CREDIT").build();

        Booking result = cancelHandler.cancelBookingWithPolicySaga("BK-CXL-2", req, guestPrincipal, false);

        assertThat(result.getRefundStatus()).isEqualTo("CREDIT_HELD");
        assertThat(result.getCreditBalance()).isEqualTo(2_000_000.0);
        verify(refundRequestRepository, never()).save(any());
    }

    @Test
    void rescheduleOverlappingSameRoomSwapsOnlyDeltaNightsAndHandlesOverpayment() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(5);
        // Old: [D+5, D+6, D+7] (3 nights, 6M paid). New: [D+6, D+7] (2 nights, 4M total => 2M overpaid)
        Booking booking = Booking.builder()
                .id("BK-RS-1").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(3).toString()).nights(3)
                .totalAmount(6_000_000.0).paidAmount(6_000_000.0).remainingAmount(0.0)
                .status("Chờ check-in").rescheduleCount(0).loyaltyDiscountPercent(0).build();
        when(bookingRepository.findById("BK-RS-1")).thenReturn(Optional.of(booking));

        RescheduleBookingRequest req = RescheduleBookingRequest.builder()
                .newCheckIn(checkIn.plusDays(1).toString())
                .newCheckOut(checkIn.plusDays(3).toString())
                .overpaymentAction("REFUND")
                .bankName("Vietcombank").bankAccountNo("999888").bankAccountName("TRAN B").build();

        Booking result = rescheduleHandler.rescheduleBookingSaga("BK-RS-1", req, guestPrincipal, false);

        assertThat(result.getNights()).isEqualTo(2);
        assertThat(result.getTotalAmount()).isEqualTo(4_000_000.0);
        assertThat(result.getPaidAmount()).isEqualTo(4_000_000.0);
        assertThat(result.getRefundAmount()).isEqualTo(2_000_000.0);
        assertThat(result.getRefundStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(result.getRescheduleCount()).isEqualTo(1);

        verify(inventoryLockService, never()).acquireSpecificRoomNights(any(), any(), any(), anyList(), any(), any());
        verify(inventoryLockService).releaseSpecificRoomNights(eq("BK-RS-1"), eq("R-101"), eq(List.of(checkIn.toString())));
        verify(refundRequestRepository).save(any(RefundRequest.class));
    }

    @Test
    void noShowCreatesRefundForMultiNightPrepaidAndReinstateCancelsOpenRefunds() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        Booking booking = Booking.builder()
                .id("BK-NS-1").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(3).toString()).nights(3)
                .totalAmount(6_000_000.0).paidAmount(6_000_000.0)
                .status("Chờ check-in").guaranteeType("GUARANTEED").cancellationPolicyCode("FLEXIBLE_72H").build();
        when(bookingRepository.findById("BK-NS-1")).thenReturn(Optional.of(booking));

        Booking noShow = noShowHandler.markNoShowSaga("BK-NS-1", NoShowRequest.builder().note("Không nghe máy").build(), managerPrincipal);

        assertThat(noShow.getStatus()).isEqualTo("Không đến");
        assertThat(noShow.getCancellationFee()).isEqualTo(2_000_000.0);
        assertThat(noShow.getRefundAmount()).isEqualTo(4_000_000.0);
        assertThat(noShow.getRefundStatus()).isEqualTo("PENDING_APPROVAL");
        verify(trustScoreService).recordNoShowPenalty("usr-1");
        verify(customerCrmService).recordNoShowAndSync(noShow);

        RefundRequest openRf = RefundRequest.builder()
                .id("RF-1").bookingId("BK-NS-1").status("PENDING_APPROVAL").refundableAmount(4_000_000.0).build();
        when(refundRequestRepository.findByBookingIdOrderByCreatedAtDesc("BK-NS-1")).thenReturn(List.of(openRf));

        Booking reinstated = noShowHandler.reinstateNoShowSaga("BK-NS-1", managerPrincipal);

        assertThat(reinstated.getStatus()).isEqualTo("Chờ check-in");
        assertThat(reinstated.getRefundStatus()).isEqualTo("NONE");
        assertThat(reinstated.getNoShowAt()).isNull();
        assertThat(openRf.getStatus()).isEqualTo("CANCELLED");
    }

    @Test
    void twoStepRefundApproveWithOverrideAndCompleteCreatesOutflowTransaction() {
        Booking booking = Booking.builder()
                .id("BK-RF-1").roomId("R-101").refundStatus("PENDING_APPROVAL").build();
        RefundRequest rf = RefundRequest.builder()
                .id("RF-100").bookingId("BK-RF-1").customerName("Nguyen A")
                .originalPaidAmount(3_000_000.0).penaltyAmount(1_000_000.0).refundableAmount(2_000_000.0)
                .status("PENDING_APPROVAL").refundMethod("VietQR").build();
        when(refundRequestRepository.findById("RF-100")).thenReturn(Optional.of(rf));
        when(bookingRepository.findById("BK-RF-1")).thenReturn(Optional.of(booking));

        RefundRequest approved = refundService.approveRefund("RF-100",
                RefundActionRequest.builder()
                        .overrideFeeAmount(500_000.0)
                        .overrideReason("Khách có giấy nhập viện")
                        .build(),
                managerPrincipal);

        assertThat(approved.getStatus()).isEqualTo("APPROVED");
        assertThat(approved.getPenaltyAmount()).isEqualTo(500_000.0);
        assertThat(approved.getRefundableAmount()).isEqualTo(2_500_000.0);
        assertThat(approved.isOverrideApplied()).isTrue();
        assertThat(booking.getRefundStatus()).isEqualTo("APPROVED");

        RefundRequest completed = refundService.completeRefund("RF-100",
                RefundActionRequest.builder()
                        .refundMethod("VietQR")
                        .bankTransferRef("UNC-20261221-88")
                        .build(),
                cashierPrincipal);

        assertThat(completed.getStatus()).isEqualTo("COMPLETED");
        assertThat(completed.getBankTransferRef()).isEqualTo("UNC-20261221-88");
        assertThat(booking.getRefundStatus()).isEqualTo("COMPLETED");

        assertThat(refundService.completeRefund("RF-100", null, cashierPrincipal)).isSameAs(completed);

        ArgumentCaptor<Transaction> txCap = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionRepository).insert(txCap.capture());
        Transaction outflow = txCap.getValue();
        assertThat(outflow.getDirection()).isEqualTo("OUT");
        assertThat(outflow.getCategory()).isEqualTo("REFUND");
        assertThat(outflow.getAmount()).isEqualTo(2_500_000.0);
        assertThat(outflow.getReferenceCode()).isEqualTo("UNC-20261221-88");
        assertThat(outflow.getRefundRequestId()).isEqualTo("RF-100");
    }

    @Test
    void cancellationAbortsWithoutSavingBookingOrReleasingLocksWhenRefundCreationFails() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(5);
        Booking booking = Booking.builder()
                .id("BK-CXL-FAIL-1").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString()).nights(2)
                .totalAmount(4_000_000.0).paidAmount(2_000_000.0).remainingAmount(2_000_000.0)
                .status("Chờ check-in").cancellationPolicyCode("FLEXIBLE_72H").build();
        when(bookingRepository.findById("BK-CXL-FAIL-1")).thenReturn(Optional.of(booking));
        when(refundRequestRepository.insert(any(RefundRequest.class)))
                .thenThrow(new RuntimeException("Mongo write failure"));

        CancelBookingRequest req = CancelBookingRequest.builder()
                .reason("Đổi kế hoạch").resolution("REFUND")
                .bankName("MB Bank").bankAccountNo("0123456789").bankAccountName("NGUYEN VAN A").build();

        assertThatThrownBy(() -> cancelHandler.cancelBookingWithPolicySaga("BK-CXL-FAIL-1", req, guestPrincipal, false))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Mongo write failure");

        verify(bookingRepository, never()).save(any(Booking.class));
        verify(inventoryLockService, never()).releaseRoomNights("BK-CXL-FAIL-1");
    }

    @Test
    void cancellationRollsBackCreatedRefundWhenSavingBookingFails() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(5);
        Booking booking = Booking.builder()
                .id("BK-CXL-FAIL-2").userId("usr-1").roomId("R-101").roomName("Deluxe Ocean")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString()).nights(2)
                .totalAmount(4_000_000.0).paidAmount(2_000_000.0).remainingAmount(2_000_000.0)
                .status("Chờ check-in").cancellationPolicyCode("FLEXIBLE_72H").build();
        when(bookingRepository.findById("BK-CXL-FAIL-2")).thenReturn(Optional.of(booking));

        java.util.concurrent.atomic.AtomicReference<RefundRequest> createdRef = new java.util.concurrent.atomic.AtomicReference<>();
        when(refundRequestRepository.insert(any(RefundRequest.class))).thenAnswer(inv -> {
            RefundRequest r = inv.getArgument(0);
            createdRef.set(r);
            return r;
        });
        when(bookingRepository.save(any(Booking.class)))
                .thenThrow(new RuntimeException("Booking save failure"));

        CancelBookingRequest req = CancelBookingRequest.builder()
                .reason("Đổi kế hoạch").resolution("REFUND")
                .bankName("MB Bank").bankAccountNo("0123456789").bankAccountName("NGUYEN VAN A").build();

        lenient().when(refundRequestRepository.findById(any()))
                .thenAnswer(inv -> {
                    RefundRequest created = createdRef.get();
                    return created != null && created.getId().equals(inv.getArgument(0))
                            ? Optional.of(created)
                            : Optional.empty();
                });

        assertThatThrownBy(() -> cancelHandler.cancelBookingWithPolicySaga("BK-CXL-FAIL-2", req, guestPrincipal, false))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Booking save failure");

        verify(refundRequestRepository).deleteById(createdRef.get().getId());
        verify(inventoryLockService, never()).releaseRoomNights("BK-CXL-FAIL-2");
    }

    @Test
    void completeRefundRejectsConcurrentClaimWithoutCreatingDuplicateTransaction() {
        RefundRequest rf = RefundRequest.builder()
                .id("RF-DUP-1").bookingId("BK-RF-DUP").customerName("Nguyen B")
                .originalPaidAmount(2_000_000.0).penaltyAmount(0.0).refundableAmount(2_000_000.0)
                .status("APPROVED").refundMethod("VietQR").build();
        when(refundRequestRepository.findById("RF-DUP-1")).thenReturn(Optional.of(rf));
        when(refundRequestRepository.save(any(RefundRequest.class)))
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("stale version"));

        assertThatThrownBy(() -> refundService.completeRefund(
                "RF-DUP-1",
                RefundActionRequest.builder().refundMethod("VietQR").build(),
                cashierPrincipal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("vừa được cập nhật");

        verify(transactionRepository, never()).insert(any(Transaction.class));
    }

    @Test
    void transitionToCompletedRejectsUnpaidBalanceAndSucceedsWhenFullyPaid() {
        LocalDate checkIn = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE);
        Booking unpaid = Booking.builder()
                .id("BK-CO-1").roomId("R-101").status("Đã check-in")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString())
                .totalAmount(4_000_000.0).paidAmount(2_000_000.0).remainingAmount(2_000_000.0)
                .build();
        when(bookingRepository.findById("BK-CO-1")).thenReturn(Optional.of(unpaid));

        assertThatThrownBy(() -> modificationHandler.transitionBookingStatus(
                "BK-CO-1", "Đã hoàn thành", 2_000_000.0, 2_000_000.0, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("còn số dư chưa thanh toán");
        verify(bookingRepository, never()).save(any(Booking.class));

        Booking paid = Booking.builder()
                .id("BK-CO-2").roomId("R-101").status("Đã check-in")
                .checkIn(checkIn.toString()).checkOut(checkIn.plusDays(2).toString())
                .totalAmount(4_000_000.0).paidAmount(4_000_000.0).remainingAmount(0.0)
                .build();
        when(bookingRepository.findById("BK-CO-2")).thenReturn(Optional.of(paid));

        Booking completed = modificationHandler.transitionBookingStatus(
                "BK-CO-2", "Đã hoàn thành", 4_000_000.0, 0.0, true);
        assertThat(completed.getStatus()).isEqualTo("Đã hoàn thành");
        assertThat(completed.getPaidAmount()).isEqualTo(4_000_000.0);
        assertThat(completed.getRemainingAmount()).isEqualTo(0.0);
    }
}
