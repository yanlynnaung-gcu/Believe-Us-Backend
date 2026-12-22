package com.believeus.location.service;

import com.believeus.location.entity.EmailOtpEntity;
import com.believeus.location.repository.EmailOtpRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class EmailService {

    public enum OtpPurpose {
        LOGIN,
        PASSWORD_RESET
    }

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final URI RESEND_ENDPOINT = URI.create("https://api.resend.com/emails");
    private static final URI BREVO_ENDPOINT = URI.create("https://api.brevo.com/v3/smtp/email");

    private final EmailOtpRepository emailOtpRepository;
    private final EmailOtpAttemptService emailOtpAttemptService;
    private final JavaMailSender javaMailSender;
    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final TransactionTemplate transactionTemplate;
    private final HttpClient httpClient;

    @Value("${spring.mail.username:}")
    private String mailUsername;

    @Value("${spring.mail.password:}")
    private String mailPassword;

    @Value("${believeus.email.from-address:${spring.mail.username:}}")
    private String mailFrom;

    @Value("${believeus.email.from-name:Believe-Us}")
    private String mailFromName;

    @Value("${believeus.email.resend.api-key:}")
    private String resendApiKey;

    @Value("${believeus.email.resend.from-email:Believe-Us <onboarding@resend.dev>}")
    private String resendFromEmail;

    @Value("${believeus.email.brevo.api-key:}")
    private String brevoApiKey;

    @Value("${believeus.email.brevo.from-email:${believeus.email.from-address:${spring.mail.username:}}}")
    private String brevoFromEmail;

    @Value("${believeus.otp.expiration-seconds:300}")
    private long otpExpirationSeconds;

    @Value("${believeus.otp.resend-cooldown-seconds:45}")
    private long resendCooldownSeconds;

    @Value("${believeus.otp.max-attempts:5}")
    private int maxOtpAttempts;

    public EmailService(
            EmailOtpRepository emailOtpRepository,
            EmailOtpAttemptService emailOtpAttemptService,
            @Autowired(required = false) JavaMailSender javaMailSender,
            ObjectMapper objectMapper,
            Environment environment,
            TransactionTemplate transactionTemplate
    ) {
        this.emailOtpRepository = emailOtpRepository;
        this.emailOtpAttemptService = emailOtpAttemptService;
        this.javaMailSender = javaMailSender;
        this.objectMapper = objectMapper;
        this.environment = environment;
        this.transactionTemplate = transactionTemplate;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public String generateAndSendOtp(String email) {
        return generateAndSendOtp(email, OtpPurpose.LOGIN);
    }

    public String generateAndSendOtp(String email, OtpPurpose purpose) {
        String normalizedEmail = email.trim().toLowerCase();
        long ttlSeconds = Math.max(60, otpExpirationSeconds);

        // Persist OTP inside a short transaction so HikariCP connection is released before SMTP/HTTP I/O
        String otpCode = transactionTemplate.execute(status -> {
            LocalDateTime now = LocalDateTime.now();

            emailOtpRepository.findTopByEmailIgnoreCaseAndVerifiedFalseOrderByCreatedAtDesc(normalizedEmail)
                    .ifPresent(existing -> {
                        if (existing.getExpiresAt().isAfter(now) && resendCooldownSeconds > 0) {
                            long elapsedSeconds = ChronoUnit.SECONDS.between(existing.getCreatedAt(), now);
                            long remaining = resendCooldownSeconds - elapsedSeconds;
                            if (remaining > 0) {
                                throw new IllegalStateException(
                                        "Please wait " + remaining + "s before requesting a new verification code."
                                );
                            }
                        }
                    });

            List<EmailOtpEntity> activeUnverified = emailOtpRepository.findByEmailIgnoreCaseAndVerifiedFalse(normalizedEmail);
            if (!activeUnverified.isEmpty()) {
                activeUnverified.forEach(old -> old.setVerified(true));
                emailOtpRepository.saveAll(activeUnverified);
            }
            emailOtpRepository.deleteByExpiresAtBefore(now.minusHours(1));

            String generated = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
            LocalDateTime expiresAt = now.plusSeconds(ttlSeconds);

            EmailOtpEntity otpEntity = EmailOtpEntity.builder()
                    .email(normalizedEmail)
                    .otpCode(generated)
                    .expiresAt(expiresAt)
                    .verified(false)
                    .attemptCount(0)
                    .purpose(purpose.name())
                    .createdAt(now)
                    .build();

            emailOtpRepository.save(otpEntity);
            return generated;
        });

        // External email dispatch runs outside any DB transaction
        dispatchOtpEmail(normalizedEmail, otpCode, purpose, ttlSeconds);

        return otpCode;
    }

    @Transactional
    public void verifyOtp(String email, String code) {
        String normalizedEmail = email.trim().toLowerCase();
        String trimmedCode = code.trim();

        EmailOtpEntity otp = emailOtpRepository
                .findTopByEmailIgnoreCaseAndVerifiedFalseOrderByCreatedAtDesc(normalizedEmail)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No active verification code found for " + normalizedEmail + ". Please request a new code."
                ));

        if (otp.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalArgumentException("Verification code has expired. Please request a new code.");
        }

        int currentAttempts = otp.getAttemptCount() != null ? otp.getAttemptCount() : 0;
        if (currentAttempts >= maxOtpAttempts) {
            throw new IllegalArgumentException("Too many failed attempts. Please request a new verification code.");
        }

        boolean matches = MessageDigest.isEqual(
                otp.getOtpCode().getBytes(StandardCharsets.UTF_8),
                trimmedCode.getBytes(StandardCharsets.UTF_8)
        );
        if (!matches) {
            int nextAttempts = emailOtpAttemptService.recordFailedAttempt(otp.getId(), maxOtpAttempts);
            int remaining = Math.max(0, maxOtpAttempts - nextAttempts);
            if (remaining == 0) {
                throw new IllegalArgumentException(
                        "Invalid code. Maximum attempts reached; please request a new verification code."
                );
            }
            throw new IllegalArgumentException(
                    "Invalid 6-digit verification code (" + remaining + " attempt" + (remaining == 1 ? "" : "s") + " remaining)."
            );
        }

        otp.setVerified(true);
        emailOtpRepository.save(otp);
    }

    public long getOtpExpirationSeconds() {
        return Math.max(60, otpExpirationSeconds);
    }

    public long getResendCooldownSeconds() {
        return Math.max(0, resendCooldownSeconds);
    }

    private void dispatchOtpEmail(String toEmail, String otpCode, OtpPurpose purpose, long ttlSeconds) {
        String subject = purpose == OtpPurpose.PASSWORD_RESET
                ? "🔐 Believe-Us — Password Reset Code: " + otpCode
                : "💌 Believe-Us — Your Verification Code: " + otpCode;
        String htmlContent = buildOtpHtmlContent(otpCode, purpose, ttlSeconds);

        if (resendApiKey != null && !resendApiKey.isBlank()) {
            sendViaResend(toEmail, subject, htmlContent);
            return;
        }

        String resolvedBrevoFrom = !isBlank(brevoFromEmail) ? brevoFromEmail.trim() : safeTrim(mailFrom);
        if (!isBlank(brevoApiKey) && !isBlank(resolvedBrevoFrom)) {
            sendViaBrevo(toEmail, resolvedBrevoFrom, subject, htmlContent);
            return;
        }

        String resolvedFrom = !isBlank(mailFrom) ? mailFrom.trim() : safeTrim(mailUsername);
        boolean hasSmtpCreds = javaMailSender != null
                && !isBlank(mailUsername)
                && !isBlank(mailPassword)
                && !isBlank(resolvedFrom);

        if (hasSmtpCreds) {
            sendViaSmtp(toEmail, resolvedFrom, subject, htmlContent, otpCode);
            return;
        }

        if (environment != null && environment.acceptsProfiles(Profiles.of("prod"))) {
            log.error("❌ Email OTP delivery is not configured in production profile (missing RESEND_API_KEY, BREVO_API_KEY, and SPRING_MAIL_USERNAME/SPRING_MAIL_PASSWORD).");
            throw new IllegalStateException(
                    "Email OTP delivery is not configured on the server. Please configure RESEND_API_KEY, BREVO_API_KEY, or SMTP credentials."
            );
        }

        log.warn("⚠️ No live email provider configured. Email OTP for '{}' logged to dev console only.", toEmail);
        log.info("==================================================================");
        log.info("[BELIEVE-US EMAIL OTP DEV FALLBACK] To: {}, Purpose: {}, Code: {} (Expires in {}s)",
                toEmail, purpose, otpCode, ttlSeconds);
        log.info("==================================================================");
    }

    private void sendViaResend(String toEmail, String subject, String htmlContent) {
        try {
            String from = !isBlank(resendFromEmail)
                    ? resendFromEmail.trim()
                    : "Believe-Us <onboarding@resend.dev>";

            String bodyJson = objectMapper.writeValueAsString(Map.of(
                    "from", from,
                    "to", List.of(toEmail),
                    "subject", subject,
                    "html", htmlContent
            ));

            HttpRequest request = HttpRequest.newBuilder(RESEND_ENDPOINT)
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + resendApiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.error("❌ Resend API error ({}): {}", response.statusCode(), response.body());
                throw new IllegalStateException("Failed to deliver OTP email via Resend (HTTP " + response.statusCode() + ").");
            }
            log.info("✅ Dispatched OTP email via Resend to: {}", toEmail);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("❌ Failed to dispatch OTP email via Resend to {}: {}", toEmail, e.getMessage(), e);
            throw new IllegalStateException("Failed to deliver OTP email via Resend: " + e.getMessage(), e);
        }
    }

    private void sendViaBrevo(String toEmail, String fromAddress, String subject, String htmlContent) {
        try {
            String bodyJson = objectMapper.writeValueAsString(Map.of(
                    "sender", Map.of(
                            "name", !isBlank(mailFromName) ? mailFromName.trim() : "Believe-Us",
                            "email", fromAddress
                    ),
                    "to", List.of(Map.of("email", toEmail)),
                    "subject", subject,
                    "htmlContent", htmlContent
            ));

            HttpRequest request = HttpRequest.newBuilder(BREVO_ENDPOINT)
                    .timeout(Duration.ofSeconds(15))
                    .header("api-key", brevoApiKey.trim())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.error("❌ Brevo API error ({}): {}", response.statusCode(), response.body());
                throw new IllegalStateException("Failed to deliver OTP email via Brevo (HTTP " + response.statusCode() + ").");
            }
            log.info("✅ Dispatched OTP email via Brevo to: {}", toEmail);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("❌ Failed to dispatch OTP email via Brevo to {}: {}", toEmail, e.getMessage(), e);
            throw new IllegalStateException("Failed to deliver OTP email via Brevo: " + e.getMessage(), e);
        }
    }

    private void sendViaSmtp(String toEmail, String fromAddress, String subject, String htmlContent, String otpCode) {
        try {
            MimeMessage message = javaMailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

            String senderName = !isBlank(mailFromName) ? mailFromName.trim() : "Believe-Us";
            helper.setFrom(new InternetAddress(fromAddress, senderName));
            helper.setTo(toEmail);
            helper.setSubject(subject);
            helper.setText(htmlContent, true);
            javaMailSender.send(message);

            log.info("✅ Successfully dispatched SMTP OTP email to: {}", toEmail);
        } catch (Exception e) {
            String rootCause = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
            log.error("❌ Failed to dispatch SMTP email to {}: {}. Root cause: {}",
                    toEmail, e.getMessage(), rootCause, e);
            if (environment == null || !environment.acceptsProfiles(Profiles.of("prod"))) {
                log.info("==================================================================");
                log.info("[FALLBACK OTP LOG DUE TO SMTP ERROR] To: {}, Code: {}", toEmail, otpCode);
                log.info("==================================================================");
            }
            throw new IllegalStateException("Failed to deliver OTP to " + toEmail + " via SMTP: " + rootCause, e);
        }
    }

    private String buildOtpHtmlContent(String otpCode, OtpPurpose purpose, long ttlSeconds) {
        long minutes = Math.max(1, ttlSeconds / 60);
        String introText = purpose == OtpPurpose.PASSWORD_RESET
                ? "We received a request to reset your Believe-Us password. Enter this 6-digit code in the app to continue:"
                : "Here is your private 6-digit verification code to enter your couple sanctuary with Believe-Us:";

        return """
            <div style="font-family: 'Helvetica Neue', Helvetica, Arial, sans-serif; max-width: 520px; margin: 0 auto; padding: 28px; border: 1px solid #FFE4E6; border-radius: 20px; background: #FFF5F7;">
              <div style="text-align: center; margin-bottom: 20px;">
                <span style="font-size: 38px;">💖</span>
                <h2 style="color: #BE185D; margin: 8px 0 4px 0; font-size: 24px; font-weight: 800;">Believe-Us</h2>
                <p style="color: #64748B; margin: 0; font-size: 13px;">Your Private Couple Sanctuary</p>
              </div>
              
              <p style="color: #334155; font-size: 15px; line-height: 1.5; text-align: center;">
                %s
              </p>
              
              <div style="background: #FFFFFF; border: 2px dashed #F43F5E; border-radius: 16px; padding: 18px; margin: 24px 0; text-align: center; box-shadow: 0 4px 12px rgba(244, 63, 94, 0.08);">
                <span style="font-size: 36px; font-weight: 800; letter-spacing: 10px; color: #E11D48; font-family: monospace;">%s</span>
              </div>
              
              <p style="color: #94A3B8; font-size: 12px; text-align: center; margin: 0 0 16px 0;">
                ⏳ This code is valid for <strong>%d minute%s</strong>. If you did not request this, you can safely ignore this email.
              </p>
              
              <hr style="border: none; border-top: 1px solid #FECDD3; margin: 20px 0;" />
              
              <p style="color: #BE185D; font-size: 11px; text-align: center; margin: 0; font-weight: 600;">
                Strict 1-to-1 privacy guaranteed • Believe-Us Couple Engine
              </p>
            </div>
        """.formatted(introText, otpCode, minutes, minutes == 1 ? "" : "s");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
