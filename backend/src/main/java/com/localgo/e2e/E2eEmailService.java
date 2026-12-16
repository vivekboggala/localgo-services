package com.localgo.e2e;

import com.localgo.enums.OtpPurpose;
import com.localgo.service.EmailService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory EmailService replacement active ONLY in the "e2e" profile.
 * Captures the latest OTP per email so Playwright tests can read it via /api/e2e/otp.
 */
@Service
@Primary
@Profile("e2e")
@Slf4j
public class E2eEmailService extends EmailService {

    private final ConcurrentHashMap<String, String> latestOtps = new ConcurrentHashMap<>();

    public E2eEmailService(ObjectProvider<JavaMailSender> mailSenderProvider) {
        super(mailSenderProvider);
    }

    @Override
    public void sendOtpEmail(String toEmail, String otpCode, OtpPurpose purpose) {
        if (toEmail == null || otpCode == null) {
            return;
        }
        String key = toEmail.trim().toLowerCase();
        latestOtps.put(key, otpCode);
        log.info("[E2E] Captured {} OTP for {}", purpose, key);
    }

    public Optional<String> getLatestOtp(String email) {
        if (email == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(latestOtps.get(email.trim().toLowerCase()));
    }

    public void clear() {
        latestOtps.clear();
    }
}
