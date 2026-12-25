package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeNotificationPolicyTest {
    @Test
    void cashiersReceiveFinancialEventsButBookingStaffDoNot() {
        var cashier = principal("cashier", "ROLE_CASHIER");
        var frontDesk = principal("front-desk", "manage_bookings");

        assertTrue(RealtimeNotificationService.canReceive("REFUND_UPDATED", Map.of(), cashier));
        assertTrue(RealtimeNotificationService.canReceive("TRANSACTION_CREATED", Map.of(), cashier));
        assertFalse(RealtimeNotificationService.canReceive("REFUND_UPDATED", Map.of(), frontDesk));
        assertFalse(RealtimeNotificationService.canReceive("TRANSACTION_CREATED", Map.of(), frontDesk));
        assertTrue(RealtimeNotificationService.canReceive("BOOKING_UPDATED", Map.of(), frontDesk));
        assertFalse(RealtimeNotificationService.canReceive("BOOKING_UPDATED", Map.of(), cashier));
        assertFalse(RealtimeNotificationService.canReceive("UNKNOWN", Map.of(), principal("admin", "ROLE_SYSADMIN")));
    }

    @Test
    void waitlistEventsOnlyGoToTheirRecipient() {
        var payload = Map.<String, Object>of("userId", "recipient");
        assertTrue(RealtimeNotificationService.canReceive("WAITLIST_SLOT_AVAILABLE", payload,
                principal("recipient", "ROLE_USER")));
        assertFalse(RealtimeNotificationService.canReceive("WAITLIST_SLOT_AVAILABLE", payload,
                principal("other", "ROLE_SYSADMIN")));
    }

    private UserPrincipal principal(String id, String authority) {
        return new UserPrincipal(id, id, "", "", id, true, List.of(new SimpleGrantedAuthority(authority)));
    }
}
