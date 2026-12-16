package com.localgo.e2e;

import com.localgo.service.AuthRateLimiterService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Test-only controller active ONLY in the "e2e" profile.
 * Refuses to start if the configured Firebase project ID is a protected production project.
 */
@RestController
@RequestMapping("/api/e2e")
@Profile("e2e")
@RequiredArgsConstructor
public class E2eTestController {

    private final E2eEmailService emailService;
    private final AuthRateLimiterService authRateLimiterService;

    @Value("${app.firebase.project-id:localgo-824dd}")
    private String firebaseProjectId;

    @PostConstruct
    public void validateNonProdProject() {
        assertNotProdProject(firebaseProjectId, System.getenv("PROD_PROJECT_IDS"));
    }

    public static void assertNotProdProject(String projectId, String prodProjectIdsEnv) {
        String rawList = (prodProjectIdsEnv != null && !prodProjectIdsEnv.isBlank())
                ? prodProjectIdsEnv
                : "localgo-824dd";
        Set<String> prodIds = Arrays.stream(rawList.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());

        if (projectId == null || projectId.isBlank() || prodIds.contains(projectId.trim())) {
            throw new IllegalStateException(
                    "REFUSING TO START E2E PROFILE against production Firebase project: " + projectId);
        }
    }

    @GetMapping("/otp")
    public ResponseEntity<Map<String, String>> getLatestOtp(@RequestParam String email) {
        return emailService.getLatestOtp(email)
                .map(otp -> ResponseEntity.ok(Map.of(
                        "email", email.trim().toLowerCase(),
                        "otp", otp
                )))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/reset-rate-limits")
    public ResponseEntity<Map<String, String>> resetRateLimits() {
        authRateLimiterService.clearAll();
        return ResponseEntity.ok(Map.of("status", "cleared"));
    }
}
