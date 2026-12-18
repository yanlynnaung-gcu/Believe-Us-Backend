package com.believeus.location;

import com.believeus.location.entity.EmailOtpEntity;
import com.believeus.location.model.dto.SendEmailOtpRequest;
import com.believeus.location.repository.EmailOtpRepository;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.service.AuthService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
class EmailOtpIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EmailOtpRepository emailOtpRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuthService authService;

    @BeforeEach
    void setUp() {
        emailOtpRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    @DisplayName("HTTP Email OTP flow: send OTP, enforce cooldown, verify new user profile incomplete, then complete profile")
    void testHttpEmailOtpEndToEndFlow() throws Exception {
        String email = "otp.lover@believeus.app";

        // 1. Send OTP over HTTP
        mockMvc.perform(post("/api/v1/auth/email/send-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.expiresInSeconds").value(300))
                .andExpect(jsonPath("$.resendCooldownSeconds").value(45));

        // 2. Immediate resend hits cooldown
        mockMvc.perform(post("/api/v1/auth/email/send-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Please wait")));

        EmailOtpEntity otpEntity = emailOtpRepository
                .findTopByEmailIgnoreCaseAndVerifiedFalseOrderByCreatedAtDesc(email)
                .orElseThrow();

        // 3. Verify OTP over HTTP with device metadata
        String verifyBody = mockMvc.perform(post("/api/v1/auth/email/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "otp", otpEntity.getOtpCode(),
                                "deviceId", "dev_flutter_01",
                                "deviceName", "Pixel 9"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.isNewUser").value(true))
                .andExpect(jsonPath("$.user.email").value(email))
                .andExpect(jsonPath("$.user.isProfileComplete").value(false))
                .andReturn().getResponse().getContentAsString();

        String userId = objectMapper.readTree(verifyBody).path("user").path("id").asText();

        // 4. Complete profile and verify isProfileComplete flips to true
        var updated = authService.updateProfile(userId, Map.of(
                "displayName", "Ko Ko",
                "birthday", "1999-04-12",
                "role", "BOYFRIEND"
        ));
        assertTrue(Boolean.TRUE.equals(updated.getIsProfileComplete()));

        // 5. Subsequent OTP login returns isNewUser = false and isProfileComplete = true
        authService.sendEmailOtp(SendEmailOtpRequest.builder().email(email).build());
        EmailOtpEntity secondOtp = emailOtpRepository
                .findTopByEmailIgnoreCaseAndVerifiedFalseOrderByCreatedAtDesc(email)
                .orElseThrow();

        mockMvc.perform(post("/api/v1/auth/email/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "otp", secondOtp.getOtpCode(),
                                "deviceId", "dev_flutter_01",
                                "deviceName", "Pixel 9"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isNewUser").value(false))
                .andExpect(jsonPath("$.user.isProfileComplete").value(true));
    }

    @Test
    @DisplayName("Email OTP brute-force protection invalidates OTP after 5 failed attempts")
    void testOtpMaxFailedAttempts() throws Exception {
        String email = "bruteforce@believeus.app";
        authService.sendEmailOtp(SendEmailOtpRequest.builder().email(email).build());

        EmailOtpEntity otpEntity = emailOtpRepository
                .findTopByEmailIgnoreCaseAndVerifiedFalseOrderByCreatedAtDesc(email)
                .orElseThrow();
        String wrongCode = "000000".equals(otpEntity.getOtpCode()) ? "999999" : "000000";

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1/auth/email/verify-otp")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "email", email,
                                    "otp", wrongCode
                            ))))
                    .andExpect(status().isBadRequest());
        }

        // Even the real code is now rejected because the OTP was invalidated
        mockMvc.perform(post("/api/v1/auth/email/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "otp", otpEntity.getOtpCode()
                        ))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Expired Email OTP is rejected")
    void testExpiredOtpRejected() throws Exception {
        String email = "expired@believeus.app";
        emailOtpRepository.save(EmailOtpEntity.builder()
                .email(email)
                .otpCode("123456")
                .expiresAt(LocalDateTime.now().minusMinutes(1))
                .verified(false)
                .attemptCount(0)
                .purpose("LOGIN")
                .createdAt(LocalDateTime.now().minusMinutes(6))
                .build());

        mockMvc.perform(post("/api/v1/auth/email/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "otp", "123456"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("expired")));
    }
}
