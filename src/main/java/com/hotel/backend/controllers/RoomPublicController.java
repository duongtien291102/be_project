package com.hotel.backend.controllers;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.dto.RoomCalendarDto;
import com.hotel.backend.dto.RoomCleaningStatusRequest;
import com.hotel.backend.models.Room;
import com.hotel.backend.services.RoomManagementService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/public")
@RequiredArgsConstructor
public class RoomPublicController {

    private final RoomManagementService roomManagementService;

    @GetMapping("/rooms")
    public ResponseEntity<ApiResponse<List<Room>>> getRooms(
            @AuthenticationPrincipal UserPrincipal currentUser) {
        return ResponseEntity.ok(ApiResponse.ok(roomManagementService.getRooms(currentUser)));
    }

    @GetMapping("/rooms/availability")
    public ResponseEntity<ApiResponse<List<RoomAvailabilityDto>>> searchRoomAvailability(
            @RequestParam String checkIn,
            @RequestParam String checkOut,
            @RequestParam(defaultValue = "ALL") String type,
            @RequestParam(required = false) Integer guests,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        List<RoomAvailabilityDto> result = roomManagementService.searchRoomAvailability(
                checkIn, checkOut, type, guests, currentUser);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    @GetMapping("/rooms/{id}/calendar")
    public ResponseEntity<ApiResponse<RoomCalendarDto>> getRoomCalendar(
            @PathVariable String id,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return ResponseEntity.ok(ApiResponse.ok(roomManagementService.getRoomCalendar(id, from, to)));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms', 'room_cleaning', 'room_checkin_checkout')")
    @PostMapping("/rooms")
    public ResponseEntity<ApiResponse<Room>> createOrUpdateRoom(
            @Valid @RequestBody Room room,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        RoomManagementService.RoomSaveResult saved = roomManagementService.createOrUpdateRoom(room, currentUser);
        return ResponseEntity.ok(ApiResponse.ok(saved.message(), saved.room()));
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms', 'room_cleaning')")
    @PatchMapping("/rooms/{id}/cleaning-status")
    public ResponseEntity<ApiResponse<Room>> updateRoomCleaningStatus(
            @PathVariable String id,
            @RequestParam(required = false) String status,
            @Valid @RequestBody(required = false) RoomCleaningStatusRequest body,
            @AuthenticationPrincipal UserPrincipal currentUser) {
        Map<String, String> bodyMap = body != null && body.getStatus() != null
                ? Map.of("status", body.getStatus())
                : null;
        return roomManagementService.updateRoomCleaningStatus(id, status, bodyMap, currentUser)
                .map(saved -> ResponseEntity.ok(ApiResponse.ok("Cập nhật trạng thái dọn phòng thành công", saved)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PreAuthorize("hasAnyAuthority('ROLE_SYSADMIN', 'ROLE_ADMIN', 'manage_rooms')")
    @DeleteMapping("/rooms/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRoom(@PathVariable String id) {
        roomManagementService.deleteRoom(id);
        return ResponseEntity.ok(ApiResponse.ok("Đã xóa phòng thành công", null));
    }
}
