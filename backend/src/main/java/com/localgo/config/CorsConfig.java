package com.localgo.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Configuration
@Slf4j
public class CorsConfig {

    private static final List<String> BASE_ALLOWED_ORIGINS = List.of(
            "http://localhost:*",
            "http://127.0.0.1:*",
            "https://localgo-services.vercel.app"
    );

    @Value("${app.cors.allow-preview:false}")
    private boolean allowPreview = false;

    @Value("${app.cors.allowed-origins:}")
    private String configuredAllowedOrigins = "";

    @Autowired(required = false)
    private Environment environment;

    public void setAllowPreview(boolean allowPreview) {
        this.allowPreview = allowPreview;
    }

    public void setConfiguredAllowedOrigins(String configuredAllowedOrigins) {
        this.configuredAllowedOrigins = configuredAllowedOrigins;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowCredentials(true);

        Set<String> originSet = new LinkedHashSet<>(BASE_ALLOWED_ORIGINS);
        if (allowPreview) {
            originSet.add("https://*.vercel.app");
        }

        String rawEnv = (configuredAllowedOrigins != null && !configuredAllowedOrigins.isBlank())
                ? configuredAllowedOrigins
                : System.getenv("CORS_ALLOWED_ORIGINS");

        if (rawEnv != null && !rawEnv.trim().isEmpty()) {
            List<String> envOrigins = Arrays.stream(rawEnv.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            originSet.addAll(envOrigins);
        } else if (!isLocalDevOrTestProfile()) {
            log.warn("CORS_ALLOWED_ORIGINS is empty in non-dev/test profile; external browser calls from non-default origins will be blocked.");
        }

        log.info("CORS allowed origins configured (allowPreview={}): {}", allowPreview, originSet);

        List<String> origins = new ArrayList<>(originSet);
        config.setAllowedOriginPatterns(origins);
        config.setAllowedHeaders(List.of("*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setExposedHeaders(List.of("Authorization", "Content-Type"));
        config.setMaxAge(3600L);
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    public CorsFilter corsFilter(CorsConfigurationSource corsConfigurationSource) {
        return new CorsFilter(corsConfigurationSource);
    }

    private boolean isLocalDevOrTestProfile() {
        if (environment == null) {
            return true;
        }
        List<String> profiles = Arrays.asList(environment.getActiveProfiles());
        return profiles.contains("dev") || profiles.contains("test") || profiles.contains("e2e");
    }
}
