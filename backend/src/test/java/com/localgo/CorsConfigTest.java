package com.localgo;

import com.localgo.config.CorsConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import static org.junit.jupiter.api.Assertions.*;

class CorsConfigTest {

    @Test
    void blocksWildcardVercelPreviewsByDefaultAndAllowsExactConfiguredOrigins() {
        CorsConfig corsConfig = new CorsConfig();
        corsConfig.setConfiguredAllowedOrigins("https://provider.localgo.in,https://admin.localgo.in");
        CorsConfigurationSource source = corsConfig.corsConfigurationSource();

        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/auth/send-otp");
        CorsConfiguration config = source.getCorsConfiguration(request);
        assertNotNull(config);

        assertEquals("https://localgo-services.vercel.app",
                config.checkOrigin("https://localgo-services.vercel.app"));
        assertEquals("https://provider.localgo.in",
                config.checkOrigin("https://provider.localgo.in"));
        assertEquals("http://localhost:5173",
                config.checkOrigin("http://localhost:5173"));
        assertEquals("http://127.0.0.1:4173",
                config.checkOrigin("http://127.0.0.1:4173"));
        assertNull(config.checkOrigin("https://evil-attacker.vercel.app"),
                "Wildcard *.vercel.app must be disabled when app.cors.allow-preview=false");
    }

    @Test
    void allowsVercelPreviewsOnlyWhenAllowPreviewIsTrue() {
        CorsConfig corsConfig = new CorsConfig();
        corsConfig.setAllowPreview(true);
        CorsConfigurationSource source = corsConfig.corsConfigurationSource();

        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/auth/send-otp");
        CorsConfiguration config = source.getCorsConfiguration(request);
        assertNotNull(config);

        assertEquals("https://localgo-provider-git-preview.vercel.app",
                config.checkOrigin("https://localgo-provider-git-preview.vercel.app"));
    }
}
