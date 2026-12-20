package com._P_Doodle.Backend.Security;

import com._P_Doodle.Backend.Security.RateLimit.IpRateLimitFilter;
import com._P_Doodle.Backend.Security.RateLimit.RateLimitProperties;
import com._P_Doodle.Backend.Security.RateLimit.RateLimitService;
import com._P_Doodle.Backend.Security.RateLimit.UserRateLimitFilter;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class SecurityConfig {

    @Value("${app.cors.allowed-origins}")
    private List<String> allowedOrigins;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, RateLimitService rateLimitService,
                                                   RateLimitProperties rateLimitProperties) throws Exception {
        SecurityErrorHandlers securityErrors = new SecurityErrorHandlers();
        return http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .headers(headers -> headers.frameOptions(frame -> frame.disable()))
            .sessionManagement(session -> session
                .sessionCreationPolicy(
                    org.springframework.security.config.http.SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // Public on purpose: the health probe, and the websocket handshake (browsers can't
                // send an Authorization header on the upgrade; the token is checked on STOMP CONNECT).
                .requestMatchers("/health").permitAll()
                .requestMatchers("/ws/**").permitAll()
                .anyRequest().authenticated())
            // JSON 401/403 bodies (same shape as every other API error).
            .exceptionHandling(e -> e.authenticationEntryPoint(securityErrors).accessDeniedHandler(securityErrors))
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> {
                })
                .authenticationEntryPoint(securityErrors)
                .accessDeniedHandler(securityErrors))
            // Rate limiting. Per-IP first, so floods are rejected before any JWT work;
            // per-user after the token is verified, so the key is the authenticated user id.
            .addFilterBefore(new IpRateLimitFilter(rateLimitService, rateLimitProperties), BearerTokenAuthenticationFilter.class)
            .addFilterAfter(new UserRateLimitFilter(rateLimitService), BearerTokenAuthenticationFilter.class)
            .build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        // Use patterns to allow all localhost ports (for multi-browser local testing)
        // and production origins. setAllowedOriginPatterns is compatible with
        // setAllowCredentials(true), unlike setAllowedOrigins("*").
        // Same list as the websocket endpoint (app.cors.allowed-origins / CORS_ALLOWED_ORIGINS).
        configuration.setAllowedOriginPatterns(allowedOrigins);
        // Allow all common methods
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        // Allow Authorization header
        configuration.setAllowedHeaders(List.of("*"));

        configuration.setAllowCredentials(true);
        // Let the browser read Retry-After on 429/503 responses (CORS hides non-safelisted headers).
        configuration.setExposedHeaders(List.of("Retry-After"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // Actually register directly:
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper();
    }
}

