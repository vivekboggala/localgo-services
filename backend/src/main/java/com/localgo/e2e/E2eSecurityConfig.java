package com.localgo.e2e;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Permits /api/e2e/** ONLY when the "e2e" Spring profile is active.
 */
@Configuration
@Profile("e2e")
public class E2eSecurityConfig {

    @Bean
    @Order(0)
    public SecurityFilterChain e2eSecurityFilterChain(HttpSecurity http) throws Exception {
        http
            .securityMatcher("/api/e2e/**")
            .csrf(csrf -> csrf.disable())
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
