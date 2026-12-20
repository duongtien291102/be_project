package com.hotel.backend.services;

import com.hotel.backend.config.UserPrincipal;
import com.hotel.backend.models.AuditLog;
import com.hotel.backend.repositories.AuditLogRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.text.NumberFormat;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuditLogService {

    private final AuditLogRepository auditLogRepository;

    public static String formatVnd(Double amount) {
        long rounded = (amount != null && Double.isFinite(amount)) ? Math.round(amount) : 0L;
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN"));
        nf.setGroupingUsed(true);
        return nf.format(rounded) + " ₫";
    }

    public void log(String action, String entityType, String entityId, String summary) {
        log(action, entityType, entityId, summary, null);
    }

    public void log(String action, String entityType, String entityId, String summary, Map<String, Object> details) {
        try {
            String actorUsername = "system";
            String actorName = "Hệ thống";
            String actorRole = "SYSTEM";

            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()) {
                Object principal = auth.getPrincipal();
                if (principal instanceof UserPrincipal up) {
                    actorUsername = up.getUsername() != null ? up.getUsername() : "unknown";
                    actorName = up.getFullName() != null && !up.getFullName().isBlank() ? up.getFullName() : actorUsername;
                    actorRole = up.getAuthorities().stream()
                            .map(GrantedAuthority::getAuthority)
                            .filter(a -> a.startsWith("ROLE_"))
                            .map(a -> a.substring(5))
                            .findFirst()
                            .orElse("USER");
                } else if (principal instanceof String str && !"anonymousUser".equals(str)) {
                    actorUsername = str;
                    actorName = str;
                }
            }

            AuditLog entry = AuditLog.builder()
                    .id("LOG-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase())
                    .actorUsername(actorUsername)
                    .actorName(actorName)
                    .actorRole(actorRole)
                    .action(action)
                    .entityType(entityType)
                    .entityId(entityId)
                    .summary(summary)
                    .details(details)
                    .ipAddress(resolveClientIp())
                    .createdAt(Instant.now())
                    .build();

            auditLogRepository.save(entry);
        } catch (Exception ex) {
            log.warn("[AuditLog] Không thể ghi nhật ký {}:{}: {}", action, entityId, ex.getMessage());
        }
    }

    public List<AuditLog> findRecentLogs(String entityType, String action, String search, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        List<AuditLog> raw = auditLogRepository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, safeLimit));

        String typeFilter = entityType != null ? entityType.trim().toUpperCase(Locale.ROOT) : "";
        String actionFilter = action != null ? action.trim().toUpperCase(Locale.ROOT) : "";
        String q = search != null ? search.trim().toLowerCase(Locale.ROOT) : "";

        return raw.stream()
                .filter(item -> typeFilter.isEmpty() || "ALL".equals(typeFilter)
                        || (item.getEntityType() != null && typeFilter.equals(item.getEntityType().toUpperCase(Locale.ROOT))))
                .filter(item -> actionFilter.isEmpty() || "ALL".equals(actionFilter)
                        || (item.getAction() != null && actionFilter.equals(item.getAction().toUpperCase(Locale.ROOT))))
                .filter(item -> {
                    if (q.isEmpty()) return true;
                    return containsIgnoreCase(item.getActorUsername(), q)
                            || containsIgnoreCase(item.getActorName(), q)
                            || containsIgnoreCase(item.getEntityId(), q)
                            || containsIgnoreCase(item.getSummary(), q)
                            || containsIgnoreCase(item.getAction(), q);
                })
                .toList();
    }

    private boolean containsIgnoreCase(String value, String q) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(q);
    }

    private String resolveClientIp() {
        try {
            ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs == null) return null;
            HttpServletRequest req = attrs.getRequest();
            return req.getRemoteAddr();
        } catch (Exception ignored) {
            return null;
        }
    }
}
