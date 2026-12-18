package com.believeus.location.service;

import com.believeus.location.entity.EmailOtpEntity;
import com.believeus.location.repository.EmailOtpRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class EmailOtpAttemptService {

    private final EmailOtpRepository emailOtpRepository;

    /**
     * Persists a failed OTP verification attempt in a separate transaction so that
     * throwing a validation exception in the caller does not roll back the counter.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int recordFailedAttempt(Long otpId, int maxAttempts) {
        EmailOtpEntity otp = emailOtpRepository.findById(otpId).orElse(null);
        if (otp == null) {
            return maxAttempts;
        }
        int nextAttempts = (otp.getAttemptCount() != null ? otp.getAttemptCount() : 0) + 1;
        otp.setAttemptCount(nextAttempts);
        if (nextAttempts >= maxAttempts) {
            otp.setVerified(true);
        }
        emailOtpRepository.save(otp);
        return nextAttempts;
    }
}
