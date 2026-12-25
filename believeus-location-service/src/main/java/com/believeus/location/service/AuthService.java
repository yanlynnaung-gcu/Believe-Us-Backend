package com.believeus.location.service;

import com.believeus.location.entity.CoupleSpaceEntity;
import com.believeus.location.entity.UserEntity;
import com.believeus.location.model.LoginTicket;
import com.believeus.location.model.dto.*;
import com.believeus.location.repository.CoupleSpaceRepository;
import com.believeus.location.repository.UserRepository;
import com.believeus.location.websocket.SyncWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthService {

    private final UserRepository userRepository;
    private final CoupleSpaceRepository coupleSpaceRepository;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final SyncWebSocketHandler syncWebSocketHandler;
    private final LoginTicketService loginTicketService;
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    public Map<String, Object> sendEmailOtp(SendEmailOtpRequest request) {
        String email = request.getEmail().trim().toLowerCase();
        emailService.generateAndSendOtp(email, EmailService.OtpPurpose.LOGIN);
        return Map.of(
                "message", "A 6-digit verification code has been sent to " + email,
                "expiresInSeconds", emailService.getOtpExpirationSeconds(),
                "resendCooldownSeconds", emailService.getResendCooldownSeconds()
        );
    }

    public Map<String, Object> sendForgotPasswordOtp(SendEmailOtpRequest request) {
        String email = request.getEmail().trim().toLowerCase();
        if (!userRepository.existsByEmailIgnoreCase(email)) {
            throw new IllegalArgumentException("No account found with this email: " + email + ". Please check your email or sign up.");
        }
        emailService.generateAndSendOtp(email, EmailService.OtpPurpose.PASSWORD_RESET);
        return Map.of(
                "message", "A 6-digit verification code has been sent to " + email,
                "expiresInSeconds", emailService.getOtpExpirationSeconds(),
                "resendCooldownSeconds", emailService.getResendCooldownSeconds()
        );
    }

    public Map<String, Object> resetPassword(ResetPasswordRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        String code = request.getOtp().trim();
        // Run BCrypt hashing outside any DB transaction to avoid holding HikariCP connections
        String encodedPassword = passwordEncoder.encode(request.getNewPassword());

        UserEntity user = transactionTemplate.execute(status -> {
            UserEntity found = userRepository.findByEmailIgnoreCase(normalizedEmail)
                    .orElseThrow(() -> new IllegalArgumentException("No account found with this email: " + normalizedEmail));

            emailService.verifyOtp(normalizedEmail, code);

            found.setPasswordHash(encodedPassword);
            found.setUpdatedAt(LocalDateTime.now());
            return userRepository.save(found);
        });

        log.info("Password successfully reset for user: {} ({})", user.getDisplayName(), user.getEmail());

        return Map.of(
                "success", true,
                "message", "Password reset successfully! Please sign in with your new password."
        );
    }

    @Transactional
    public AuthResponse verifyEmailOtp(VerifyEmailOtpRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        String code = request.getOtp().trim();

        emailService.verifyOtp(normalizedEmail, code);

        UserEntity user = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        boolean isNew = false;

        if (user == null) {
            isNew = true;
            String userId = "usr_" + UUID.randomUUID().toString().substring(0, 10);
            user = UserEntity.builder()
                    .id(userId)
                    .email(normalizedEmail)
                    .displayName("My Love")
                    .role("BOYFRIEND")
                    .batteryLevel(100)
                    .isOnline(true)
                    .currentDeviceId(request.getDeviceId())
                    .currentDeviceName(request.getDeviceName() != null && !request.getDeviceName().isBlank()
                            ? request.getDeviceName()
                            : "Mobile App")
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            user = userRepository.save(user);
            log.info("Created new user via Email OTP: {} ({})", user.getId(), user.getEmail());
        } else {
            AuthResponse intercepted = maybeInterceptSecondaryDeviceLogin(user, request.getDeviceId(), request.getDeviceName());
            if (intercepted != null) {
                return intercepted;
            }
            applyDeviceSession(user, request.getDeviceId(), request.getDeviceName());
            user.setIsOnline(true);
            userRepository.save(user);
            log.info("Existing user verified via Email OTP: {} ({})", user.getId(), user.getEmail());
        }

        String token = jwtTokenService.generateToken(user.getId(), user.getEmail(), user.getRole(), user.getCoupleSpaceId());

        return AuthResponse.builder()
                .token(token)
                .user(UserProfileDto.fromEntity(user))
                .isNewUser(isNew)
                .requiresApproval(false)
                .message(isNew ? "Email verified! Please complete your couple profile." : "Welcome back, " + user.getDisplayName() + "!")
                .build();
    }

    public AuthResponse register(RegisterRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new IllegalArgumentException("An account with this email already exists. Please log in.");
        }

        String role = request.getRole() != null ? request.getRole().trim().toUpperCase() : "BOYFRIEND";
        if (!"BOYFRIEND".equals(role) && !"GIRLFRIEND".equals(role)) {
            role = "BOYFRIEND";
        }
        final String resolvedRole = role;

        // Run BCrypt encoding outside any DB transaction
        String userId = "usr_" + UUID.randomUUID().toString().substring(0, 10);
        String encodedPassword = passwordEncoder.encode(request.getPassword());

        UserEntity saved = transactionTemplate.execute(status -> {
            if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
                throw new IllegalArgumentException("An account with this email already exists. Please log in.");
            }
            UserEntity user = UserEntity.builder()
                    .id(userId)
                    .email(normalizedEmail)
                    .passwordHash(encodedPassword)
                    .displayName(request.getDisplayName().trim())
                    .role(resolvedRole)
                    .birthday(request.getBirthday())
                    .avatarUrl(request.getAvatarUrl())
                    .batteryLevel(100)
                    .isOnline(true)
                    .currentDeviceId(request.getDeviceId())
                    .currentDeviceName(request.getDeviceName() != null ? request.getDeviceName() : "Mobile App")
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
            return userRepository.save(user);
        });

        String token = jwtTokenService.generateToken(saved.getId(), saved.getEmail(), saved.getRole(), saved.getCoupleSpaceId());

        log.info("Registered new user: {} ({}), role: {}", saved.getDisplayName(), saved.getEmail(), saved.getRole());

        return AuthResponse.builder()
                .token(token)
                .user(UserProfileDto.fromEntity(saved))
                .message("Account created successfully!")
                .build();
    }

    public AuthResponse login(LoginRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        UserEntity lookup = userRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() -> new IllegalArgumentException("No account found with this email. Please sign up."));

        // Run BCrypt verification outside any DB transaction
        if (lookup.getPasswordHash() == null || !passwordEncoder.matches(request.getPassword(), lookup.getPasswordHash())) {
            throw new IllegalArgumentException("Incorrect password. Please try again.");
        }

        return transactionTemplate.execute(status -> {
            UserEntity user = userRepository.findById(lookup.getId())
                    .orElseThrow(() -> new IllegalArgumentException("No account found with this email. Please sign up."));

            AuthResponse intercepted = maybeInterceptSecondaryDeviceLogin(user, request.getDeviceId(), request.getDeviceName());
            if (intercepted != null) {
                return intercepted;
            }

            applyDeviceSession(user, request.getDeviceId(), request.getDeviceName());
            user.setIsOnline(true);
            userRepository.save(user);

            String token = jwtTokenService.generateToken(user.getId(), user.getEmail(), user.getRole(), user.getCoupleSpaceId());
            log.info("User logged in: {} ({})", user.getDisplayName(), user.getEmail());

            return AuthResponse.builder()
                    .token(token)
                    .user(UserProfileDto.fromEntity(user))
                    .requiresApproval(false)
                    .message("Welcome back, " + user.getDisplayName() + "!")
                    .build();
        });
    }

    private AuthResponse maybeInterceptSecondaryDeviceLogin(UserEntity user, String deviceId, String deviceName) {
        boolean isOnline = syncWebSocketHandler.isUserOnline(user.getId());
        boolean isDifferentDevice = user.getCurrentDeviceId() != null
                && !user.getCurrentDeviceId().isBlank()
                && deviceId != null
                && !deviceId.isBlank()
                && !user.getCurrentDeviceId().equals(deviceId);

        if (!isOnline || !isDifferentDevice) {
            return null;
        }

        LoginTicket ticket = loginTicketService.createTicket(user.getId(), deviceId, deviceName);
        syncWebSocketHandler.sendToUser(user.getId(), "DEVICE_LOGIN_ATTEMPT", Map.of(
                "ticketId", ticket.getTicketId(),
                "deviceId", deviceId,
                "deviceName", ticket.getTargetDeviceName(),
                "attemptedAt", System.currentTimeMillis()
        ));

        log.info("[Single-Device Security] Intercepted login attempt for user '{}' from device '{}' ({}). Approval requested from primary device '{}'.",
                user.getId(), deviceId, ticket.getTargetDeviceName(), user.getCurrentDeviceId());

        return AuthResponse.builder()
                .requiresApproval(true)
                .loginTicketId(ticket.getTicketId())
                .message("Login attempt detected from a new device. Approval requested from your active primary device.")
                .build();
    }

    private void applyDeviceSession(UserEntity user, String deviceId, String deviceName) {
        if (deviceId != null && !deviceId.isBlank()) {
            user.setCurrentDeviceId(deviceId);
            user.setCurrentDeviceName(deviceName != null && !deviceName.isBlank() ? deviceName : "Mobile App");
        }
    }

    @Transactional(readOnly = true)
    public LoginTicketStatusResponse getLoginTicketStatus(String ticketId) {
        LoginTicket ticket = loginTicketService.getTicket(ticketId);
        if (ticket == null) {
            throw new IllegalArgumentException("Login ticket not found or expired: " + ticketId);
        }

        return LoginTicketStatusResponse.builder()
                .ticketId(ticket.getTicketId())
                .status(ticket.getStatus().name())
                .requiresApproval(ticket.getStatus() == LoginTicket.TicketStatus.PENDING)
                .token(ticket.getToken())
                .user(ticket.getUserProfile())
                .message(ticket.getStatus() == LoginTicket.TicketStatus.APPROVED
                        ? "Login approved!"
                        : ticket.getStatus() == LoginTicket.TicketStatus.REJECTED
                        ? "Login request was denied by your active device."
                        : ticket.getStatus() == LoginTicket.TicketStatus.EXPIRED
                        ? "Login request timed out."
                        : "Awaiting approval from your active device.")
                .build();
    }

    @Transactional
    public Map<String, Object> resolveLoginTicket(String ticketId, String currentUserId, boolean approved) {
        LoginTicket ticket = loginTicketService.getTicket(ticketId);
        if (ticket == null) {
            throw new IllegalArgumentException("Login ticket not found or expired: " + ticketId);
        }
        if (!ticket.getUserId().equals(currentUserId)) {
            throw new IllegalArgumentException("Unauthorized to resolve this login ticket.");
        }
        if (ticket.getStatus() != LoginTicket.TicketStatus.PENDING) {
            throw new IllegalStateException("Ticket already resolved with status: " + ticket.getStatus());
        }

        if (approved) {
            UserEntity user = userRepository.findById(currentUserId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found: " + currentUserId));

            user.setCurrentDeviceId(ticket.getTargetDeviceId());
            user.setCurrentDeviceName(ticket.getTargetDeviceName());
            userRepository.save(user);

            String token = jwtTokenService.generateToken(user.getId(), user.getEmail(), user.getRole(), user.getCoupleSpaceId());
            UserProfileDto profile = UserProfileDto.fromEntity(user);

            loginTicketService.resolveTicket(ticketId, true, token, profile);

            // Notify active primary device that this session is terminated due to takeover
            syncWebSocketHandler.sendToUser(currentUserId, "SESSION_TERMINATED", Map.of(
                    "reason", "LOGIN_ON_ANOTHER_DEVICE",
                    "deviceName", ticket.getTargetDeviceName(),
                    "message", "Your account was logged in from " + ticket.getTargetDeviceName() + "."
            ));

            log.info("[Single-Device Security] Login ticket '{}' APPROVED for user '{}' on new device '{}'.",
                    ticketId, currentUserId, ticket.getTargetDeviceName());

            return Map.of("success", true, "status", "APPROVED", "message", "New device login approved.");
        } else {
            loginTicketService.resolveTicket(ticketId, false, null, null);
            log.info("[Single-Device Security] Login ticket '{}' REJECTED for user '{}'.", ticketId, currentUserId);
            return Map.of("success", true, "status", "REJECTED", "message", "New device login rejected.");
        }
    }

    @Transactional
    public AuthResponse googleAuth(GoogleAuthRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();
        UserEntity user = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);

        if (user == null) {
            String role = request.getRole() != null ? request.getRole().trim().toUpperCase() : "BOYFRIEND";
            if (!"BOYFRIEND".equals(role) && !"GIRLFRIEND".equals(role)) {
                role = "BOYFRIEND";
            }

            String userId = "usr_" + UUID.randomUUID().toString().substring(0, 10);
            user = UserEntity.builder()
                    .id(userId)
                    .email(normalizedEmail)
                    .displayName(request.getDisplayName().trim())
                    .role(role)
                    .avatarUrl(request.getPhotoUrl())
                    .birthday(request.getBirthday())
                    .batteryLevel(100)
                    .isOnline(true)
                    .createdAt(LocalDateTime.now())
                    .updatedAt(LocalDateTime.now())
                    .build();
        } else {
            user.setIsOnline(true);
            if (request.getPhotoUrl() != null && user.getAvatarUrl() == null) {
                user.setAvatarUrl(request.getPhotoUrl());
            }
        }

        UserEntity saved = userRepository.save(user);
        String token = jwtTokenService.generateToken(saved.getId(), saved.getEmail(), saved.getRole(), saved.getCoupleSpaceId());
        log.info("Google sign-in for user: {} ({})", saved.getDisplayName(), saved.getEmail());

        return AuthResponse.builder()
                .token(token)
                .user(UserProfileDto.fromEntity(saved))
                .message("Google authentication successful!")
                .build();
    }

    @Transactional(readOnly = true)
    public UserProfileDto getUserProfile(String userId) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        return UserProfileDto.fromEntity(user);
    }

    @Transactional
    public UserProfileDto updateProfile(String userId, Map<String, Object> updates) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));

        if (updates.containsKey("displayName")) {
            String name = (String) updates.get("displayName");
            if (name != null && !name.isBlank()) {
                user.setDisplayName(name.trim());
            }
        }

        if (updates.containsKey("partnerPhone")) {
            Object rawPhone = updates.get("partnerPhone");
            if (rawPhone instanceof String phoneStr) {
                String trimmed = phoneStr.trim();
                user.setPartnerPhone(trimmed.isEmpty() ? null : trimmed);
            } else if (rawPhone == null) {
                user.setPartnerPhone(null);
            }
        }

        if (updates.containsKey("role")) {
            String role = (String) updates.get("role");
            if (role != null && ("BOYFRIEND".equalsIgnoreCase(role) || "GIRLFRIEND".equalsIgnoreCase(role))) {
                user.setRole(role.toUpperCase());
            }
        }

        if (updates.containsKey("birthday")) {
            Object bday = updates.get("birthday");
            if (bday instanceof String str && !str.isBlank()) {
                try {
                    user.setBirthday(LocalDate.parse(str.substring(0, 10)));
                } catch (Exception ignored) {}
            }
        }

        if (updates.containsKey("avatarUrl")) {
            user.setAvatarUrl((String) updates.get("avatarUrl"));
        }

        if (updates.containsKey("anniversaryDate") || updates.containsKey("startDate")) {
            Object aDate = updates.containsKey("anniversaryDate") ? updates.get("anniversaryDate") : updates.get("startDate");
            if (aDate instanceof String str && !str.isBlank()) {
                try {
                    LocalDateTime parsed;
                    if (str.endsWith("Z")) {
                        parsed = java.time.Instant.parse(str).atZone(java.time.ZoneOffset.UTC).toLocalDateTime();
                    } else if (str.contains("T")) {
                        parsed = LocalDateTime.parse(str.substring(0, Math.min(str.length(), 19)));
                    } else {
                        parsed = LocalDate.parse(str.substring(0, 10)).atStartOfDay();
                    }
                    user.setAnniversaryDate(parsed);

                    if (user.getCoupleSpaceId() != null) {
                        coupleSpaceRepository.findById(user.getCoupleSpaceId()).ifPresent(cs -> {
                            cs.setAnniversaryDate(parsed);
                            coupleSpaceRepository.save(cs);
                            long days = Math.max(1, java.time.temporal.ChronoUnit.DAYS.between(parsed.toLocalDate(), LocalDate.now()) + 1);
                            LocalDateTime nowUtc = LocalDateTime.now(java.time.ZoneOffset.UTC);
                            Map<String, Object> eventData = Map.of(
                                    "coupleSpaceId", cs.getId(),
                                    "anniversaryDate", parsed.toString(),
                                    "startDate", parsed.toString(),
                                    "daysTogether", days,
                                    "serverTime", nowUtc.toString()
                            );
                            syncWebSocketHandler.broadcastToCoupleTopic(cs.getId(), "status", "ANNIVERSARY_UPDATED", eventData);
                        });
                    }
                } catch (Exception ignored) {}
            }
        }

        if (updates.containsKey("fcmToken")) {
            user.setFcmToken((String) updates.get("fcmToken"));
        }

        UserEntity saved = userRepository.save(user);
        UserProfileDto dto = UserProfileDto.fromEntity(saved);

        // Broadcast to couple space if paired
        if (saved.getCoupleSpaceId() != null) {
            syncWebSocketHandler.broadcastToCoupleSpace(saved.getCoupleSpaceId(), "PROFILE_UPDATED", dto);
        }

        return dto;
    }

    @Transactional
    public void updateFcmToken(String userId, String fcmToken) {
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        user.setFcmToken(fcmToken);
        userRepository.save(user);
        log.info("[FCM Token Registered] User '{}' updated device token (length: {})",
                userId, fcmToken != null ? fcmToken.length() : 0);
    }
}
