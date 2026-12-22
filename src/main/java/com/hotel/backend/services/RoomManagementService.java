package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.RoomAvailabilityDto;
import com.hotel.backend.dto.RoomCalendarDto;
import com.hotel.backend.models.Room;
import com.hotel.backend.repositories.BookingRepository;
import com.hotel.backend.repositories.RoomRepository;
import com.hotel.backend.utils.HotelDomainUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class RoomManagementService {

    public record RoomSaveResult(Room room, String message) {
    }

    private static final List<String> ACTIVE_BOOKING_STATUSES = List.of(
            "Đang giữ chỗ",
            "Chờ xác nhận thanh toán",
            "Chờ check-in",
            "Đã check-in"
    );

    private final RoomRepository roomRepository;
    private final BookingRepository bookingRepository;
    private final RoomAvailabilityService roomAvailabilityService;
    private final RealtimeNotificationService realtimeNotificationService;
    private final AuditLogService auditLogService;

    public List<Room> getRooms(UserPrincipal currentUser) {
        List<Room> rooms = roomAvailabilityService.recomputeAllTodayRoomStatuses(false);
        if (currentUser == null || !HotelDomainUtils.isStaffBookingHandler(currentUser)) {
            return rooms.stream().map(r -> Room.builder()
                    .id(r.getId())
                    .name(r.getName())
                    .type(r.getType())
                    .price(r.getPrice())
                    .status(r.getStatus())
                    .image(r.getImage())
                    .beds(r.getBeds())
                    .view(r.getView())
                    .size(r.getSize())
                    .maxGuests(r.getMaxGuests())
                    .createdAt(r.getCreatedAt())
                    .updatedAt(r.getUpdatedAt())
                    .build()).toList();
        }
        return rooms;
    }

    public List<RoomAvailabilityDto> searchRoomAvailability(
            String checkIn,
            String checkOut,
            String type,
            Integer guests,
            UserPrincipal currentUser) {
        LocalDate checkInDate = HotelDomainUtils.parseRequiredLocalDate(checkIn, "checkIn");
        LocalDate checkOutDate = HotelDomainUtils.parseRequiredLocalDate(checkOut, "checkOut");
        List<RoomAvailabilityDto> list = roomAvailabilityService.searchAvailability(checkInDate, checkOutDate, type, guests);
        if (currentUser == null || !HotelDomainUtils.isStaffBookingHandler(currentUser)) {
            list.forEach(dto -> dto.setCurrentGuest(null));
        }
        return list;
    }

    public RoomCalendarDto getRoomCalendar(String id, String from, String to) {
        LocalDate fromDate = HotelDomainUtils.parseOptionalLocalDate(from, "from");
        LocalDate toDate = HotelDomainUtils.parseOptionalLocalDate(to, "to");
        return roomAvailabilityService.getRoomCalendar(id, fromDate, toDate);
    }

    public RoomSaveResult createOrUpdateRoom(Room room, UserPrincipal currentUser) {
        boolean canManageCatalog = HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "manage_rooms");
        var existingOpt = roomRepository.findById(room.getId());

        if (existingOpt.isEmpty() && !canManageCatalog) {
            throw new AccessDeniedException("Bạn không có quyền thêm phòng mới.");
        }

        if (existingOpt.isPresent() && !canManageCatalog) {
            Room saved = updateRoomStatusOnly(existingOpt.get(), room, currentUser);
            return new RoomSaveResult(saved, "Cập nhật trạng thái phòng thành công");
        }

        if (room.getPrice() == null || !Double.isFinite(room.getPrice())) {
            throw new IllegalArgumentException("Giá phòng phải là một số hợp lệ.");
        }
        HotelDomainUtils.validateFiniteAmount(room.getPrice(), existingOpt.isEmpty() ? 1.0 : 0.0, 1_000_000_000.0, "Giá phòng");
        HotelDomainUtils.validateImagePayload(room.getImage(), 3000000, false, "Hình ảnh phòng");

        room.setCreatedAt(existingOpt.map(Room::getCreatedAt).orElseGet(Instant::now));
        if ("Đang dọn".equalsIgnoreCase(room.getStatus()) || "Bảo trì".equalsIgnoreCase(room.getStatus())) {
            room.setCurrentGuest(null);
        }
        room.setUpdatedAt(Instant.now());
        Room saved = reconcileIfAvailable(roomRepository.save(room));
        realtimeNotificationService.broadcastRoomUpdated(saved);
        boolean isNewRoom = existingOpt.isEmpty();
        auditLogService.log(
                isNewRoom ? "CREATE_ROOM" : "UPDATE_ROOM",
                "ROOM",
                saved.getId(),
                (isNewRoom ? "Thêm phòng mới " : "Cập nhật thông tin phòng ")
                        + saved.getId() + " (" + saved.getName() + ")"
        );
        return new RoomSaveResult(saved, "Lưu thông tin phòng thành công");
    }

    public Optional<Room> updateRoomCleaningStatus(
            String id,
            String status,
            Map<String, String> body,
            UserPrincipal currentUser) {
        String targetStatus = (status != null && !status.isBlank())
                ? status.trim()
                : (body != null && body.get("status") != null ? body.get("status").trim() : null);
        if (!isAllowedCleaningStatus(targetStatus)) {
            throw new IllegalArgumentException("Trạng thái dọn phòng không hợp lệ (chỉ chấp nhận: Trống, Đang dọn, Bảo trì).");
        }
        return roomRepository.findById(id).map(existing -> {
            boolean canManageCatalog = HotelDomainUtils.hasAnyAuthority(currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "manage_rooms");
            if (!canManageCatalog
                    && ("Đang thuê".equalsIgnoreCase(existing.getStatus()) || "Đã đặt".equalsIgnoreCase(existing.getStatus()))) {
                throw new AccessDeniedException("Không thể đổi trạng thái dọn phòng khi phòng đang có khách thuê hoặc đã được đặt.");
            }
            existing.setStatus(targetStatus);
            existing.setCurrentGuest(null);
            existing.setUpdatedAt(Instant.now());
            Room saved = reconcileIfAvailable(roomRepository.save(existing));
            realtimeNotificationService.broadcastRoomUpdated(saved);
            auditLogService.log(
                    "UPDATE_ROOM_STATUS",
                    "ROOM",
                    saved.getId(),
                    "Cập nhật trạng thái dọn phòng " + saved.getId() + " → " + saved.getStatus()
            );
            return saved;
        });
    }

    public void deleteRoom(String id) {
        if (HotelDomainUtils.isBlank(id)) {
            throw new IllegalArgumentException("Mã phòng không được để trống.");
        }
        if (!roomRepository.existsById(id)) {
            throw new IllegalArgumentException("Không tìm thấy phòng cần xóa.");
        }
        if (!bookingRepository.findByRoomIdAndStatusIn(id, ACTIVE_BOOKING_STATUSES).isEmpty()) {
            throw new IllegalStateException("Không thể xóa phòng đang có đơn đặt phòng hoạt động.");
        }
        roomRepository.deleteById(id);
        realtimeNotificationService.broadcast("ROOM_DELETED", Map.of("id", id));
        auditLogService.log("DELETE_ROOM", "ROOM", id, "Xóa phòng " + id);
    }

    private Room updateRoomStatusOnly(Room existing, Room incoming, UserPrincipal currentUser) {
        if (isCatalogFieldModified(existing, incoming)) {
            throw new AccessDeniedException("Bạn không có quyền chỉnh sửa thông tin danh mục phòng (tên, hạng phòng, giá phòng).");
        }
        boolean canCheckInOut = HotelDomainUtils.hasAnyAuthority(
                currentUser, "ROLE_SYSADMIN", "ROLE_ADMIN", "ROLE_MANAGER", "room_checkin_checkout");
        if (!canCheckInOut) {
            if (!isAllowedCleaningStatus(incoming.getStatus())) {
                throw new AccessDeniedException("Quyền dọn phòng chỉ cho phép cập nhật trạng thái dọn phòng (Trống / Đang dọn / Bảo trì).");
            }
            if ("Đang thuê".equalsIgnoreCase(existing.getStatus()) || "Đã đặt".equalsIgnoreCase(existing.getStatus())) {
                throw new AccessDeniedException("Không thể đổi trạng thái dọn phòng khi phòng đang có khách thuê hoặc đã được đặt.");
            }
            existing.setStatus(incoming.getStatus().trim());
            existing.setCurrentGuest(null);
        } else {
            existing.setStatus(incoming.getStatus());
            boolean clearGuest = "Đang dọn".equalsIgnoreCase(incoming.getStatus())
                    || "Bảo trì".equalsIgnoreCase(incoming.getStatus())
                    || "Trống".equalsIgnoreCase(incoming.getStatus());
            existing.setCurrentGuest(clearGuest ? null : incoming.getCurrentGuest());
        }
        existing.setUpdatedAt(Instant.now());
        Room saved = reconcileIfAvailable(roomRepository.save(existing));
        realtimeNotificationService.broadcastRoomUpdated(saved);
        auditLogService.log(
                "UPDATE_ROOM_STATUS",
                "ROOM",
                saved.getId(),
                "Cập nhật trạng thái phòng " + saved.getId() + " → " + saved.getStatus()
        );
        return saved;
    }

    private Room reconcileIfAvailable(Room saved) {
        if ("Trống".equalsIgnoreCase(saved.getStatus())) {
            Room reconciled = roomAvailabilityService.recomputeTodayRoomStatus(saved.getId(), false);
            if (reconciled != null) {
                return reconciled;
            }
        }
        return saved;
    }

    private boolean isCatalogFieldModified(Room existing, Room incoming) {
        if (!Objects.equals(existing.getName(), incoming.getName())
                || !Objects.equals(existing.getType(), incoming.getType())) {
            return true;
        }
        boolean priceChanged = existing.getPrice() == null
                ? incoming.getPrice() != null
                : (incoming.getPrice() == null || Double.compare(existing.getPrice(), incoming.getPrice()) != 0);
        if (priceChanged) {
            return true;
        }
        if (incoming.getImage() != null && !Objects.equals(existing.getImage(), incoming.getImage())) {
            return true;
        }
        if (incoming.getBeds() != null && !Objects.equals(existing.getBeds(), incoming.getBeds())) {
            return true;
        }
        if (incoming.getView() != null && !Objects.equals(existing.getView(), incoming.getView())) {
            return true;
        }
        if (incoming.getSize() != null && !Objects.equals(existing.getSize(), incoming.getSize())) {
            return true;
        }
        return incoming.getMaxGuests() != null && !Objects.equals(existing.getMaxGuests(), incoming.getMaxGuests());
    }

    private boolean isAllowedCleaningStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String trimmed = status.trim();
        return "Trống".equalsIgnoreCase(trimmed)
                || "Đang dọn".equalsIgnoreCase(trimmed)
                || "Bảo trì".equalsIgnoreCase(trimmed);
    }
}
