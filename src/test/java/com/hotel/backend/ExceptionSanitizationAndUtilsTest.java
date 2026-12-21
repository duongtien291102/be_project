package com.hotel.backend;

import com.hotel.backend.config.GlobalExceptionHandler;
import com.hotel.backend.config.RateLimitFilter;
import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.dto.ApiResponse;
import com.hotel.backend.dto.BookingStatusUpdateRequest;
import com.hotel.backend.utils.HotelDomainUtils;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ExceptionSanitizationAndUtilsTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void globalExceptionHandler_sanitizesEnglishTechnicalMessagesAndPreservesVietnameseMessages() throws Exception {
        ResponseEntity<ApiResponse<Void>> badCred = handler.handleBadCredentials(
                new BadCredentialsException("Bad credentials for user admin"));
        assertThat(badCred.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(badCred.getBody()).isNotNull();
        assertThat(badCred.getBody().getMessage()).isEqualTo("Tên đăng nhập hoặc mật khẩu không chính xác.");

        ResponseEntity<ApiResponse<Void>> badCredVi = handler.handleBadCredentials(
                new BadCredentialsException("Tài khoản đã bị tạm khóa."));
        assertThat(badCredVi.getBody()).isNotNull();
        assertThat(badCredVi.getBody().getMessage()).isEqualTo("Tài khoản đã bị tạm khóa.");

        ResponseEntity<ApiResponse<Void>> denied = handler.handleAccessDenied(
                new AccessDeniedException("Access is denied"));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(denied.getBody()).isNotNull();
        assertThat(denied.getBody().getMessage()).contains("Từ chối truy cập");

        ResponseEntity<ApiResponse<Void>> deniedVi = handler.handleAccessDenied(
                new AccessDeniedException("Bạn không có quyền thêm phòng mới."));
        assertThat(deniedVi.getBody()).isNotNull();
        assertThat(deniedVi.getBody().getMessage()).isEqualTo("Bạn không có quyền thêm phòng mới.");

        ResponseEntity<ApiResponse<Void>> badArg = handler.handleIllegalArgument(
                new IllegalArgumentException("Invalid ObjectId hexString representation: abc"));
        assertThat(badArg.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badArg.getBody()).isNotNull();
        assertThat(badArg.getBody().getMessage()).doesNotContain("ObjectId").doesNotContain("hexString");

        ResponseEntity<ApiResponse<Void>> badArgMarkerWithVi = handler.handleIllegalArgument(
                new IllegalArgumentException("Lỗi nội bộ org.springframework.dao.DataAccessException"));
        assertThat(badArgMarkerWithVi.getBody()).isNotNull();
        assertThat(badArgMarkerWithVi.getBody().getMessage()).doesNotContain("org.springframework");

        ResponseEntity<ApiResponse<Void>> badArgVi = handler.handleIllegalArgument(
                new IllegalArgumentException("Phí minibar không hợp lệ (không được âm)."));
        assertThat(badArgVi.getBody()).isNotNull();
        assertThat(badArgVi.getBody().getMessage()).isEqualTo("Phí minibar không hợp lệ (không được âm).");

        ResponseEntity<ApiResponse<Void>> conflict = handler.handleIllegalState(
                new IllegalStateException("MongoTimeoutException while waiting for server"));
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody()).isNotNull();
        assertThat(conflict.getBody().getMessage()).doesNotContain("Mongo").doesNotContain("Exception");

        ResponseEntity<ApiResponse<Void>> conflictVi = handler.handleIllegalState(
                new IllegalStateException("Chỉ có thể check-in đơn đang ở trạng thái 'Chờ check-in'."));
        assertThat(conflictVi.getBody()).isNotNull();
        assertThat(conflictVi.getBody().getMessage()).isEqualTo("Chỉ có thể check-in đơn đang ở trạng thái 'Chờ check-in'.");

        ResponseEntity<ApiResponse<Void>> missing = handler.handleMissingParam(
                new MissingServletRequestParameterException("internalUserIdParam", "String"));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missing.getBody()).isNotNull();
        assertThat(missing.getBody().getMessage()).doesNotContain("internalUserIdParam");

        Method dummy = String.class.getDeclaredMethod("valueOf", int.class);
        MethodArgumentTypeMismatchException mismatchEx = new MethodArgumentTypeMismatchException(
                "abc", Integer.class, "secretRoomCodeParam", new MethodParameter(dummy, 0), new NumberFormatException("For input string: \"abc\""));
        ResponseEntity<ApiResponse<Void>> mismatch = handler.handleTypeMismatch(mismatchEx);
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(mismatch.getBody()).isNotNull();
        assertThat(mismatch.getBody().getMessage()).doesNotContain("secretRoomCodeParam").doesNotContain("For input string");
    }

    @Test
    void rateLimitFilter_returnsContextualMessagesPerEndpoint() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(objectMapper);

        MockHttpServletResponse loginRes = hitUntilLimited(filter, "POST", "/api/auth/login", "10.0.0.1", 16);
        assertThat(loginRes.getStatus()).isEqualTo(429);
        assertThat(loginRes.getContentAsString()).contains("đăng nhập/đăng ký");

        MockHttpServletResponse bookingRes = hitUntilLimited(filter, "POST", "/api/public/bookings", "10.0.0.2", 61);
        assertThat(bookingRes.getStatus()).isEqualTo(429);
        assertThat(bookingRes.getContentAsString()).contains("đặt phòng");
        assertThat(bookingRes.getContentAsString()).doesNotContain("đăng nhập/đăng ký");

        MockHttpServletResponse availRes = hitUntilLimited(filter, "GET", "/api/public/rooms/availability", "10.0.0.3", 61);
        assertThat(availRes.getStatus()).isEqualTo(429);
        assertThat(availRes.getContentAsString()).contains("tra cứu phòng trống");
        assertThat(availRes.getContentAsString()).doesNotContain("đăng nhập/đăng ký");
    }

    private MockHttpServletResponse hitUntilLimited(
            RateLimitFilter filter, String method, String uri, String ip, int attempts) throws Exception {
        MockHttpServletResponse last = null;
        for (int i = 0; i < attempts; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
            req.setRemoteAddr(ip);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            last = res;
        }
        return last;
    }

    @Test
    void hotelDomainUtils_coreHelpersWorkAsExpected() {
        assertThat(HotelDomainUtils.normalizeRoleId(null)).isEmpty();
        assertThat(HotelDomainUtils.normalizeRoleId("  reception-staff  ")).isEqualTo("ROLE_RECEPTION_STAFF");
        assertThat(HotelDomainUtils.normalizeRoleId("ROLE_MANAGER")).isEqualTo("ROLE_MANAGER");

        Set<String> taken = Set.of();
        String id = HotelDomainUtils.generateUniqueId("BK-", taken::contains);
        assertThat(id).matches("^BK-[0-9A-F]{8}$");

        UserPrincipal guest = new UserPrincipal("u1", "guest", "p", "g@t.local", "Guest", true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        UserPrincipal staff = new UserPrincipal("s1", "staff", "p", "s@t.local", "Staff", true,
                List.of(new SimpleGrantedAuthority("ROLE_RECEPTIONIST")));
        assertThat(HotelDomainUtils.isStaffBookingHandler(guest)).isFalse();
        assertThat(HotelDomainUtils.isStaffBookingHandler(staff)).isTrue();
        assertThat(HotelDomainUtils.isStaffBookingHandler(null)).isFalse();

        assertThat(HotelDomainUtils.parseLocalDate("2027-05-10")).isEqualTo(LocalDate.of(2027, 5, 10));
        assertThat(HotelDomainUtils.parseLocalDate("2027-05-10T14:30:00Z")).isEqualTo(LocalDate.of(2027, 5, 10));
        assertThat(HotelDomainUtils.parseLocalDate("not-a-date")).isNull();
        assertThat(HotelDomainUtils.parseLocalDate("   ")).isNull();

        assertThat(HotelDomainUtils.formatVnd(1_500_000.0)).isEqualTo("1.500.000 ₫");
        assertThat(HotelDomainUtils.formatVnd(null)).isEqualTo("0 ₫");
        assertThat(HotelDomainUtils.formatVnd(Double.NaN)).isEqualTo("0 ₫");
    }

    @Test
    void bookingStatusUpdateRequest_ignoresLegacyPaidAndRemainingFields() {
        String json = "{\"minibar\":150000,\"paidAmount\":999999,\"remainingAmount\":0}";
        BookingStatusUpdateRequest req = objectMapper.readValue(json, BookingStatusUpdateRequest.class);
        assertThat(req.getMinibar()).isEqualTo(150_000.0);
    }
}
