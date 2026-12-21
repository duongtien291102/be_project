package com.hotel.backend.config;

import com.hotel.backend.dto.ApiResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

@Component
@RequiredArgsConstructor
public class RateLimitFilter extends OncePerRequestFilter {

    private static final int MAX_REQUESTS_PER_WINDOW = 15;
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_TRACKED_KEYS = 10_000;

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Deque<Long>> requestLogs = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String method = request.getMethod();
        String uri = request.getRequestURI();

        boolean isAuthEndpoint = "POST".equalsIgnoreCase(method)
                && ("/api/auth/login".equals(uri) || "/api/auth/register".equals(uri));
        boolean isHeavyEndpoint = ("POST".equalsIgnoreCase(method) && "/api/public/bookings".equals(uri))
                || ("GET".equalsIgnoreCase(method) && "/api/public/rooms/availability".equals(uri));

        if (!isAuthEndpoint && !isHeavyEndpoint) {
            filterChain.doFilter(request, response);
            return;
        }

        int maxRequests = isAuthEndpoint ? MAX_REQUESTS_PER_WINDOW : 60;
        String clientIp = request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
        String key = clientIp + ":" + uri;
        long now = System.currentTimeMillis();

        if (requestLogs.size() > MAX_TRACKED_KEYS) {
            requestLogs.entrySet().removeIf(entry -> {
                Deque<Long> q = entry.getValue();
                synchronized (q) {
                    Long last = q.peekLast();
                    return last == null || now - last > WINDOW_MS;
                }
            });
        }

        Deque<Long> timestamps = requestLogs.computeIfAbsent(key, k -> new ArrayDeque<>());
        boolean allowed;
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() > WINDOW_MS) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxRequests) {
                allowed = false;
            } else {
                timestamps.addLast(now);
                allowed = true;
            }
        }

        if (!allowed) {
            String message = resolveRateLimitMessage(isAuthEndpoint, uri);
            response.setStatus(429);
            response.setContentType("application/json;charset=UTF-8");
            objectMapper.writeValue(response.getOutputStream(), ApiResponse.error(message));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String resolveRateLimitMessage(boolean isAuthEndpoint, String uri) {
        if (isAuthEndpoint) {
            return "Quá nhiều yêu cầu đăng nhập/đăng ký từ địa chỉ này. Vui lòng thử lại sau 1 phút.";
        }
        if ("/api/public/bookings".equals(uri)) {
            return "Quá nhiều yêu cầu đặt phòng từ địa chỉ này. Vui lòng thử lại sau 1 phút.";
        }
        if ("/api/public/rooms/availability".equals(uri)) {
            return "Quá nhiều yêu cầu tra cứu phòng trống từ địa chỉ này. Vui lòng thử lại sau 1 phút.";
        }
        return "Quá nhiều yêu cầu từ địa chỉ này. Vui lòng thử lại sau 1 phút.";
    }
}
