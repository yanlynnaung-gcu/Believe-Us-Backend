package com.believeus.location.config;

import com.cloudinary.Cloudinary;
import com.cloudinary.utils.ObjectUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@Slf4j
public class CloudinaryConfig {

    @Value("${cloudinary.cloud-name:}")
    private String cloudName;

    @Value("${cloudinary.api-key:}")
    private String apiKey;

    @Value("${cloudinary.api-secret:}")
    private String apiSecret;

    @Bean
    public Cloudinary cloudinary() {
        String trimmedCloud = cloudName != null ? cloudName.trim() : "";
        String trimmedKey = apiKey != null ? apiKey.trim() : "";
        String trimmedSecret = apiSecret != null ? apiSecret.trim() : "";

        if (trimmedCloud.isEmpty() || trimmedKey.isEmpty() || trimmedSecret.isEmpty()) {
            log.warn("==================================================================");
            log.warn("[Cloudinary] Missing credentials (CLOUDINARY_CLOUD_NAME / API_KEY / API_SECRET).");
            log.warn("[Cloudinary] App will start, but media uploads (avatars, covers, voice) will fail until configured.");
            log.warn("==================================================================");
            return new Cloudinary();
        }

        log.info("[Cloudinary] Initialized Cloudinary client for cloud '{}'", trimmedCloud);
        return new Cloudinary(ObjectUtils.asMap(
                "cloud_name", trimmedCloud,
                "api_key", trimmedKey,
                "api_secret", trimmedSecret,
                "secure", true
        ));
    }
}
