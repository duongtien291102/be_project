package com.hotel.backend.services;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Slf4j
@Service
public class TurnstileVerificationService {

    private static final URI VERIFY_URI = URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Value("${app.turnstile.enabled:false}")
    private boolean enabled;

    @Value("${app.turnstile.secret-key:}")
    private String secretKey;

    @PostConstruct
    public void validateConfiguration() {
        if (enabled && (secretKey == null || secretKey.isBlank())) {
            throw new IllegalStateException(
                    "app.turnstile.enabled=true nhưng thiếu app.turnstile.secret-key. Dừng khởi động để tránh silently bypass CAPTCHA.");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean verifyToken(String captchaToken, String remoteIp) {
        if (!isEnabled()) {
            return true;
        }
        if (captchaToken == null || captchaToken.isBlank()) {
            return false;
        }
        try {
            StringBuilder form = new StringBuilder();
            form.append("secret=").append(URLEncoder.encode(secretKey.trim(), StandardCharsets.UTF_8));
            form.append("&response=").append(URLEncoder.encode(captchaToken.trim(), StandardCharsets.UTF_8));
            if (remoteIp != null && !remoteIp.isBlank()) {
                form.append("&remoteip=").append(URLEncoder.encode(remoteIp.trim(), StandardCharsets.UTF_8));
            }

            HttpRequest request = HttpRequest.newBuilder(VERIFY_URI)
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form.toString()))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.body() == null) {
                log.warn("Turnstile verification HTTP status {}", response.statusCode());
                return false;
            }
            return response.body().contains("\"success\":true") || response.body().contains("\"success\": true");
        } catch (Exception ex) {
            log.error("Turnstile verification error: {}", ex.getMessage());
            return false;
        }
    }
}
