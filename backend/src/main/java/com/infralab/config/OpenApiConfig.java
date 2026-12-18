package com.infralab.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import java.util.EnumSet;
import java.util.Set;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {
    private static final Set<PathItem.HttpMethod> MUTATING_METHODS = EnumSet.of(
            PathItem.HttpMethod.POST, PathItem.HttpMethod.PUT, PathItem.HttpMethod.PATCH,
            PathItem.HttpMethod.DELETE);

    @Bean
    OpenAPI businessApi() {
        return new OpenAPI().info(new Info()
                .title("ShawnLab Business API")
                .version("v1")
                .description("Sign in to establish the session cookie. Fetch a fresh CSRF token after signing in."));
    }

    @Bean
    OpenApiCustomizer sessionDocumentation() {
        return api -> {
            // Spring Security serves logout directly, so Spring MVC cannot discover it.
            api.path("/api/v1/auth/logout", new PathItem().post(new Operation()
                    .operationId("logout")
                    .summary("End the current session")
                    .responses(new ApiResponses().addApiResponse("204", new ApiResponse().description("Signed out")))));

            api.getPaths().forEach((route, path) -> path.readOperationsMap().forEach((method, operation) -> {
                if (MUTATING_METHODS.contains(method)) {
                    operation.addParametersItem(new HeaderParameter()
                            .name("X-CSRF-TOKEN")
                            .required(true)
                            .schema(new StringSchema())
                            .description("Token returned by GET /api/v1/auth/csrf for the current session."));
                }
                if (route.startsWith("/api/v1/admin/")) {
                    operation.getResponses().addApiResponse("403", new ApiResponse().description("An ADMIN session is required."));
                }
                if (route.endsWith("/{versionId}/publish") || (route.endsWith("/{versionId}") && method == PathItem.HttpMethod.PUT)) {
                    if (operation.getParameters() != null) operation.getParameters().stream()
                            .filter(parameter -> "If-Match".equalsIgnoreCase(parameter.getName())).forEach(parameter -> parameter.setRequired(true));
                    operation.getResponses().addApiResponse("428", new ApiResponse().description("The current draft ETag is required."));
                    operation.getResponses().addApiResponse("412", new ApiResponse().description("The draft revision has changed."));
                    if (route.endsWith("/publish")) operation.getResponses().addApiResponse("422", new ApiResponse().description("The draft is incomplete or invalid."));
                }
            }));
        };
    }
}
