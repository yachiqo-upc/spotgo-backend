package com.yachiqo.spotgo.iam.interfaces.rest;

import com.yachiqo.spotgo.iam.application.OperationalAuditService;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Configuration
public class OperationalAuditConfiguration implements WebMvcConfigurer, HandlerInterceptor {
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private final OperationalAuditService audit;

    public OperationalAuditConfiguration(OperationalAuditService audit) {
        this.audit = audit;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/**")
                .excludePathPatterns("/api/v1/authentication/**", "/api/v1/audit-entries/**");
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception exception) {
        if (!WRITE_METHODS.contains(request.getMethod()) || exception != null ||
                response.getStatus() >= 300 ||
                Boolean.TRUE.equals(request.getAttribute(OperationalAuditService.DOMAIN_EVENT_RECORDED))) return;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof SpotgoUserPrincipal actor)) return;
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String route)) return;
        var details = new LinkedHashMap<String,String>();
        details.put("method", request.getMethod());
        details.put("operation", route);
        if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?,?> variables) {
            variables.forEach((key, value) -> {
                if (value instanceof String id && id.matches("[0-9a-fA-F-]{36}"))
                    details.put(String.valueOf(key), id);
            });
        }
        try {
            audit.record(actor, request.getMethod() + " " + route, "API", details);
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).error("Could not record action on {}", route, failure);
        }
    }
}
