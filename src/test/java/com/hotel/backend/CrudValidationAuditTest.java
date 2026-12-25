package com.hotel.backend;

import com.hotel.backend.config.GlobalExceptionHandler;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.CancelBookingRequest;
import com.hotel.backend.dto.CustomerCrmUpdateRequest;
import com.hotel.backend.dto.CustomerNoteRequest;
import com.hotel.backend.dto.NoShowRequest;
import com.hotel.backend.dto.RefundActionRequest;
import com.hotel.backend.dto.RegisterRequest;
import com.hotel.backend.dto.RescheduleBookingRequest;
import com.hotel.backend.dto.StaffRequest;
import com.hotel.backend.models.Booking;
import com.hotel.backend.models.CustomerProfile;
import com.hotel.backend.models.RefundRequest;
import com.hotel.backend.models.Room;
import com.hotel.backend.models.RoomNightLock;
import com.hotel.backend.models.Transaction;
import com.hotel.backend.models.User;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.CustomerProfileRepository;
import com.hotel.backend.repositories.RefundRequestRepository;
import com.hotel.backend.repositories.RoleRepository;
import com.hotel.backend.repositories.RoomNightLockRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.repositories.UserRepository;
import com.hotel.backend.repositories.WaitlistRepository;
import com.hotel.backend.services.AuditLogService;
import com.hotel.backend.services.CustomerCrmService;
import com.hotel.backend.services.RealtimeNotificationService;
import com.hotel.backend.services.RefundManagementService;
import com.hotel.backend.services.RoomAvailabilityService;
import com.hotel.backend.services.RoomManagementService;
import com.hotel.backend.services.StaffManagementService;
import com.hotel.backend.services.TransactionManagementService;
import com.hotel.backend.services.WaitlistService;
import com.hotel.backend.services.saga.BookingCancellationSagaHandler;
import com.hotel.backend.services.saga.BookingNoShowSagaHandler;
import com.hotel.backend.utils.HotelDomainUtils;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CrudValidationAuditTest {

    @Test
    void domainUtilsRejectsInvalidNamesPhonesDatesImagesAmountsAndBankDetails() {
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateHumanName("12345", "Họ và tên"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateHumanName("A", "Họ và tên"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateHumanName("Nguyễn Văn A", "Họ và tên"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhoneNotAllZeros("0000000000"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+84 1234567890"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+84 098761234"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+84 09876123456"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+1 123456789"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+1 12345678901"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+84 0000000000"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+1 0000000000"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("+84912345678"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validatePhone("1234567890"));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone("+84 0987612345"));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone("+1 4155552671"));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone("+1 0987612345"));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone("0987612345"));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone(""));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhone(null));
        assertDoesNotThrow(() -> HotelDomainUtils.validatePhoneNotAllZeros("0912345678"));
        assertEquals("+84 0987612345", HotelDomainUtils.canonicalizePhone("+84   0987612345"));
        assertTrue(HotelDomainUtils.phoneLookupCandidates("+84 0987612345").containsAll(Set.of("+84 0987612345", "0987612345", "+840987612345")));
        assertEquals("0987612345", CustomerCrmService.normalizePhone("+84 0987612345"));
        assertEquals("0988776601", CustomerCrmService.normalizePhone("+84 988 776 601"));
        assertEquals("14155552671", CustomerCrmService.normalizePhone("+1 4155552671"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateEmailStrict("a..b@example.com"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateEmailStrict("admin@test.local"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateGender("Alien"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateGender("Nam"));

        String tomorrow = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(1).toString();
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateDobAndCccdDate(tomorrow, null));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateDobAndCccdDate("2020-01-01", null));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateDobAndCccdDate("1995-05-10", "1990-01-01"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateDobAndCccdDate("1995-05-10", "2021-05-10"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateImagePayload("data:image/svg+xml;base64,PHN2Zz4=", 3000000, false, "Ảnh"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateImagePayload("javascript:alert(1)", 3000000, false, "Ảnh"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateImagePayload("plain random text", 3000000, false, "Ảnh"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateImagePayload("N", 500000, true, "Ảnh đại diện"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateImagePayload("https://example.com/room.jpg", 3000000, false, "Ảnh phòng"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateImagePayload("data:image/png;base64,iVBORw0KGgo=", 3000000, false, "Ảnh CCCD"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateFiniteAmount(Double.NaN, 0, 1_000_000, "Phí"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateFiniteAmount(Double.POSITIVE_INFINITY, 0, 1_000_000, "Phí"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateFiniteAmount(-1.0, 0, 1_000_000, "Phí"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateFiniteAmount(2_000_000.0, 0, 1_000_000, "Phí"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateBankDetails("VCB", "", "", true));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateBankDetails("VCB", "12", "NGUYEN A", false));
        assertDoesNotThrow(() -> HotelDomainUtils.validateBankDetails("VCB", "999888", "NGUYEN A", true));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateTrimmedPassword("        ", 8, 100, "Mật khẩu"));
        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateTrimmedPassword("  abc12 ", 8, 100, "Mật khẩu"));
        assertDoesNotThrow(() -> HotelDomainUtils.validateTrimmedPassword("secret123", 8, 100, "Mật khẩu"));

        assertThrows(IllegalArgumentException.class, () -> HotelDomainUtils.validateBookingHorizon(LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(731)));
    }

    @Test
    void roomDeleteRejectsMissingRoomAndActiveBookings() {
        RoomRepository roomRepo = mock(RoomRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        RoomManagementService svc = new RoomManagementService(
                roomRepo,
                bookingRepo,
                mock(RoomAvailabilityService.class),
                mock(RealtimeNotificationService.class),
                mock(AuditLogService.class)
        );

        when(roomRepo.existsById("NOPE")).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> svc.deleteRoom("NOPE"));

        when(roomRepo.existsById("101")).thenReturn(true);
        when(bookingRepo.findByRoomIdAndStatusIn(anyString(), any())).thenReturn(List.of(Booking.builder().id("BK-1").build()));
        assertThrows(IllegalStateException.class, () -> svc.deleteRoom("101"));
    }

    private UserPrincipal makePrincipal(String id, String username, String role) {
        return new UserPrincipal(id, username, "", username + "@test.local", username, true,
                role != null ? List.of(new SimpleGrantedAuthority(role)) : List.of());
    }

    @Test
    void staffSaveRejectsUnknownRoleRoleUserAndDuplicateEmailOnUpdate() {
        UserRepository userRepo = mock(UserRepository.class);
        RoleRepository roleRepo = mock(RoleRepository.class);
        StaffManagementService svc = new StaffManagementService(
                userRepo,
                roleRepo,
                mock(PasswordEncoder.class),
                mock(RealtimeNotificationService.class),
                mock(AuditLogService.class)
        );
        UserPrincipal sysAdmin = makePrincipal("SYS-1", "sysadmin", "ROLE_SYSADMIN");

        StaffRequest req = new StaffRequest();
        req.setName("Nguyễn Văn B");
        req.setRoleId("ROLE_USER");
        assertThrows(IllegalArgumentException.class, () -> svc.saveStaff(req, sysAdmin));

        req.setRoleId("ROLE_FAKE");
        when(roleRepo.existsById("ROLE_FAKE")).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> svc.saveStaff(req, sysAdmin));

        req.setId("NV-2");
        req.setRoleId("ROLE_RECEPTIONIST");
        req.setEmail("taken@grandhotel.vn");
        when(roleRepo.existsById("ROLE_RECEPTIONIST")).thenReturn(true);
        when(userRepo.findById("NV-2")).thenReturn(Optional.of(User.builder()
                .id("NV-2").username("nv2").email("old@grandhotel.vn").roleId("ROLE_RECEPTIONIST").active(true).build()));
        when(userRepo.findByEmailIgnoreCase("taken@grandhotel.vn")).thenReturn(Optional.of(User.builder()
                .id("NV-OTHER").email("taken@grandhotel.vn").build()));
        assertThrows(IllegalArgumentException.class, () -> svc.saveStaff(req, sysAdmin));
    }

    @Test
    void transactionCreateRejectsZeroAmountInvalidStatusAndCustomerOutflow() {
        TransactionManagementService svc = new TransactionManagementService(
                mock(com.hotel.backend.repositories.TransactionRepository.class),
                mock(BookingRepository.class),
                mock(UserRepository.class),
                mock(com.hotel.backend.services.saga.BookingSagaOrchestrator.class),
                mock(com.hotel.backend.services.saga.InventoryLockService.class),
                mock(RoomAvailabilityService.class),
                mock(RealtimeNotificationService.class),
                mock(AuditLogService.class)
        );
        UserPrincipal cashier = makePrincipal("NV-C", "cashier", "ROLE_CASHIER");

        Transaction zeroTx = Transaction.builder()
                .customerName("Nguyễn An")
                .type("Thu tiền phòng")
                .method("Tiền mặt")
                .amount(0.0)
                .build();
        assertThrows(IllegalArgumentException.class, () -> svc.createTransaction(zeroTx, cashier));

        Transaction badStatusTx = Transaction.builder()
                .customerName("Nguyễn An")
                .type("Thu tiền phòng")
                .method("Tiền mặt")
                .amount(100_000.0)
                .status("BOGUS")
                .build();
        assertThrows(IllegalArgumentException.class, () -> svc.createTransaction(badStatusTx, cashier));
    }

    @Test
    void waitlistRejectsPastDateAndDoubleCancel() {
        WaitlistRepository wlRepo = mock(WaitlistRepository.class);
        RoomRepository roomRepo = mock(RoomRepository.class);
        RoomNightLockRepository lockRepo = mock(RoomNightLockRepository.class);
        WaitlistService svc = new WaitlistService(
                wlRepo,
                roomRepo,
                lockRepo,
                mock(UserRepository.class),
                mock(RealtimeNotificationService.class)
        );
        UserPrincipal guest = makePrincipal("U-1", "guest", "ROLE_USER");
        when(roomRepo.existsById("101")).thenReturn(true);

        String yesterday = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).minusDays(1).toString();
        String tomorrow = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(1).toString();
        assertThrows(IllegalArgumentException.class, () -> svc.registerWaitlist(guest, "101", yesterday, tomorrow));

        when(wlRepo.findById("WL-1")).thenReturn(Optional.of(
                WaitlistEntry.builder().id("WL-1").userId("U-1").status("CANCELLED").build()));
        assertThrows(IllegalStateException.class, () -> svc.cancelWaitlist("WL-1", guest));
    }

    @Test
    void waitlistNotifySkipsPartialOverlapWithRemainingLockAndNotifiesFullyFreeWaiter() {
        WaitlistRepository wlRepo = mock(WaitlistRepository.class);
        RoomRepository roomRepo = mock(RoomRepository.class);
        RoomNightLockRepository lockRepo = mock(RoomNightLockRepository.class);
        WaitlistService svc = new WaitlistService(
                wlRepo,
                roomRepo,
                lockRepo,
                mock(UserRepository.class),
                mock(RealtimeNotificationService.class)
        );

        LocalDate base = LocalDate.now(RoomAvailabilityService.HOTEL_ZONE).plusDays(10);
        String d25 = base.toString();
        String d27 = base.plusDays(2).toString();
        String d29 = base.plusDays(4).toString();

        WaitlistEntry waiterC = WaitlistEntry.builder()
                .id("WL-C").userId("U-C").roomId("101").checkIn(d25).checkOut(d29).status("WAITING").build();
        WaitlistEntry waiterD = WaitlistEntry.builder()
                .id("WL-D").userId("U-D").roomId("101").checkIn(d25).checkOut(d27).status("WAITING").build();

        when(wlRepo.findByRoomIdAndStatusOrderByCreatedAtAsc("101", "WAITING"))
                .thenReturn(List.of(waiterC, waiterD));
        when(wlRepo.findByRoomIdAndStatusOrderByCreatedAtAsc("101", "NOTIFIED"))
                .thenReturn(List.of());
        when(roomRepo.findById("101")).thenReturn(Optional.of(
                Room.builder().id("101").name("Deluxe 101").status("Trống").build()));
        // Night d27 is still locked, so C [d25, d29) is NOT fully free, while D [d25, d27) IS fully free
        when(lockRepo.findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan("101", d25, d29))
                .thenReturn(List.of(RoomNightLock.builder()
                        .roomId("101").stayDate(d27).lockType("CONFIRMED").build()));
        when(lockRepo.findByRoomIdAndStayDateGreaterThanEqualAndStayDateLessThan("101", d25, d27))
                .thenReturn(List.of());
        when(wlRepo.save(any(WaitlistEntry.class))).thenAnswer(inv -> inv.getArgument(0));

        Optional<WaitlistEntry> notified = svc.notifyNextWaiter("101", d25, d27);

        assertTrue(notified.isPresent());
        assertEquals("WL-D", notified.get().getId());
        assertEquals("WAITING", waiterC.getStatus());
        assertEquals("NOTIFIED", waiterD.getStatus());
    }

    @Test
    void refundApproveRejectsNaNAndCompleteRejectsInvalidMethod() {
        RefundRequestRepository rfRepo = mock(RefundRequestRepository.class);
        RefundManagementService svc = new RefundManagementService(
                rfRepo,
                mock(BookingRepository.class),
                mock(com.hotel.backend.repositories.TransactionRepository.class),
                mock(UserRepository.class),
                mock(RealtimeNotificationService.class),
                mock(AuditLogService.class),
                mock(MongoTemplate.class)
        );
        UserPrincipal admin = makePrincipal("ADM-1", "admin", "ROLE_ADMIN");

        when(rfRepo.findById("RF-1")).thenReturn(Optional.of(
                RefundRequest.builder()
                        .id("RF-1")
                        .bookingId("BK-1")
                        .status(RefundManagementService.STATUS_PENDING)
                        .originalPaidAmount(1_000_000.0)
                        .build()));
        assertThrows(IllegalArgumentException.class, () -> svc.approveRefund(
                "RF-1",
                RefundActionRequest.builder().overrideFeeAmount(Double.NaN).overrideReason("Test").build(),
                admin
        ));
        assertThrows(IllegalArgumentException.class, () -> svc.completeRefund(
                "RF-1",
                RefundActionRequest.builder().refundMethod("BITCOIN").build(),
                admin
        ));
    }

    @Test
    void customerCrmRequiresReasonsAfterRbacAndValidatesTaxCodeAndNoteCategory() {
        CustomerProfileRepository cpRepo = mock(CustomerProfileRepository.class);
        CustomerCrmService svc = new CustomerCrmService(
                cpRepo,
                mock(UserRepository.class),
                mock(BookingRepository.class),
                mock(RoomRepository.class),
                mock(com.hotel.backend.services.TrustScoreService.class),
                mock(RealtimeNotificationService.class),
                mock(AuditLogService.class)
        );
        UserPrincipal admin = makePrincipal("ADM-1", "admin", "ROLE_ADMIN");
        when(cpRepo.findById("CUST-1")).thenReturn(Optional.of(
                CustomerProfile.builder().id("CUST-1").fullName("Khách A").flagStatus("NORMAL").build()));

        assertThrows(IllegalArgumentException.class, () -> svc.updateCustomerCrm(
                "CUST-1",
                CustomerCrmUpdateRequest.builder().taxCode("ABC-INVALID").build(),
                admin
        ));
        assertThrows(IllegalArgumentException.class, () -> svc.updateCustomerCrm(
                "CUST-1",
                CustomerCrmUpdateRequest.builder().flagStatus("WATCHLIST").build(),
                admin
        ));
        assertThrows(IllegalArgumentException.class, () -> svc.updateCustomerCrm(
                "CUST-1",
                CustomerCrmUpdateRequest.builder().tierOverride("VIP").build(),
                admin
        ));
        assertThrows(IllegalArgumentException.class, () -> svc.addCareNote(
                "CUST-1",
                CustomerNoteRequest.builder().category("UNKNOWN").content("Hello").build(),
                admin
        ));
    }

    @Test
    void globalExceptionHandlerMapsConstraintViolationTo400() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        var res = handler.handleConstraintViolation(new ConstraintViolationException(Set.of()));
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertNotNull(res.getBody());
        assertFalse(res.getBody().isSuccess());
    }
}
