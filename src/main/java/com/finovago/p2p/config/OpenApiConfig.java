package com.finovago.p2p.config;

import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.security.SecurityRequirement;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springdoc.core.models.GroupedOpenApi;

// Global bearerAuth requirement below lets "Try it out" send a pasted JWT from the "Authorize"
// button - without it, Swagger UI has no way to attach the Authorization header to a request.
@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
@Configuration
public class OpenApiConfig {

    @Bean
    OpenAPI securedOpenApi() {
        return new OpenAPI().addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }

    @Bean
    GroupedOpenApi publicApi() {
        return GroupedOpenApi.builder()
                .group("public-api")
                .pathsToMatch("/api/v1/auth/register", "/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/logout",
                        "/api/v1/auth/password-reset/request", "/api/v1/auth/password-reset/confirm",
                        "/api/v1/auth/email-verification/confirm", "/api/v1/auth/email-verification/resend")
                .build();
    }

    @Bean
    GroupedOpenApi customerApi() {
        return GroupedOpenApi.builder()
                .group("customer-api")
                .pathsToMatch("/", "/api/v1/giftcards", "/api/v1/giftcards/create", "/api/v1/giftcards/redeem", "/api/v1/giftcards/lookup/**",
                        "/api/v1/giftcards/reserve", "/api/v1/giftcards/holds/**", "/api/v1/giftcards/*/ledger",
                        "/api/v1/giftcards/*/deactivate", "/api/v1/giftcards/*/activate", "/api/v1/giftcards/stats",
                        "/api/v1/giftcards/refund", "/api/v1/giftcards/credit", "/api/v1/auth/me/users",
                        "/api/v1/auth/me/users/**", "/api/v1/auth/me/api-key", "/api/v1/auth/me/api-key/**",
                        "/api/v1/auth/me/password", "/api/v1/auth/me")
                .build();
    }

    @Bean
    GroupedOpenApi adminApi() {
        return GroupedOpenApi.builder()
                .group("admin-api")
                .pathsToMatch("/api/v1/auth/me/password",
                        "/api/v1/auth/me", "/api/v1/admin/merchants", "/api/v1/admin/merchants/**")
                .build();
    }
}