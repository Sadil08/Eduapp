package com.eduapp.backend.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;

/**
 * Configuration for Supabase Storage via S3-compatible API.
 */
@Configuration
public class SupabaseStorageConfig {

    private static final Logger logger = LoggerFactory.getLogger(SupabaseStorageConfig.class);

    @Value("${supabase.storage.endpoint}")
    private String endpoint;

    @Value("${supabase.storage.access-key}")
    private String accessKey;

    @Value("${supabase.storage.secret-key}")
    private String secretKey;

    @Bean
    public S3Client supabaseS3Client() {
        if ("not-configured".equals(accessKey) || "not-configured".equals(secretKey)) {
            logger.warn("⚠️  Supabase Storage credentials not configured! "
                    + "Set SUPABASE_S3_ACCESS_KEY and SUPABASE_S3_SECRET_KEY in .env. "
                    + "File uploads will fail until credentials are provided.");
        }

        return S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)))
                .region(Region.of("auto"))
                .forcePathStyle(true)
                // SCALE-8: bound how long an S3 call may block so a slow/unavailable
                // Supabase backend cannot pile up and exhaust the request threads.
                // apiCallAttemptTimeout = per attempt; apiCallTimeout = total incl. retries.
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(10))
                        .apiCallTimeout(Duration.ofSeconds(30))
                        .build())
                .build();
    }

    /**
     * WP-A0.3: presigner for short-lived signed GET URLs. Lets the bucket be made PRIVATE
     * and files served via expiring signed links behind auth, instead of world-readable
     * public URLs (the current student-PII exposure).
     */
    @Bean
    public S3Presigner supabaseS3Presigner() {
        return S3Presigner.builder()
                .endpointOverride(URI.create(endpoint))
                // Path-style, like the S3Client above: virtual-host style produced
                // <bucket>.<project>.storage.supabase.co URLs with no valid TLS certificate, so question
                // images failed to load in the browser (ERR_SSL_VERSION_OR_CIPHER_MISMATCH).
                .serviceConfiguration(software.amazon.awssdk.services.s3.S3Configuration.builder()
                        .pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)))
                .region(Region.of("auto"))
                .build();
    }
}
