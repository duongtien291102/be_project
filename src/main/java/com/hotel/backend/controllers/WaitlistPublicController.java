package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.models.WaitlistEntry;
import com.hotel.backend.services.WaitlistService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class WaitlistPublicController {

    private final WaitlistService waitlistService;

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/waitlist")
    public ResponseEntity<ApiResponse<WaitlistEntry>> registerWaitlist(
            @RequestBody Map<String, String> payload,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        String roomId = payload != null ? payload.get("roomId") : null;
        String checkIn = payload != null ? payload.get("checkIn") : null;
        String checkOut = payload != null ? payload.get("checkOut") : null;
        WaitlistEntry entry = waitlistService.registerWaitlist(currentUser, roomId, checkIn, checkOut);
        return ResponseEntity.ok(ApiResponse.ok("Đã đăng ký danh sách chờ thành công", entry));
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/waitlist/me")
    public ResponseEntity<ApiResponse<List<WaitlistEntry>>> getMyWaitlist(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(ApiResponse.ok(waitlistService.getMyWaitlist(currentUser.getId())));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/waitlist/{id}")
    public ResponseEntity<ApiResponse<Void>> cancelWaitlist(
            @PathVariable String id,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        waitlistService.cancelWaitlist(id, currentUser);
        return ResponseEntity.ok(ApiResponse.ok("Đã hủy đăng ký danh sách chờ", null));
    }
}
