package com.sonograma.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sonograma.exception.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;

@Component
public class EcommerceApiKeyFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";

    private final String configuredApiKey;
    private final ObjectMapper objectMapper;

    public EcommerceApiKeyFilter(
            @Value("${sonograma.ecommerce.api-key:}") String configuredApiKey,
            ObjectMapper objectMapper) {
        this.configuredApiKey = configuredApiKey;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String requestUri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = contextPath.isEmpty() ? requestUri : requestUri.substring(contextPath.length());
        return HttpMethod.OPTIONS.matches(request.getMethod())
                || !(path.equals("/ecommerce") || path.startsWith("/ecommerce/"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (configuredApiKey == null || configuredApiKey.isBlank()) {
            writeError(response, request, HttpStatus.SERVICE_UNAVAILABLE,
                    "La API de e-commerce no está configurada.");
            return;
        }

        String providedApiKey = request.getHeader(API_KEY_HEADER);
        if (!matches(providedApiKey)) {
            writeError(response, request, HttpStatus.UNAUTHORIZED,
                    "API key ausente o inválida.");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean matches(String providedApiKey) {
        if (providedApiKey == null) return false;
        return MessageDigest.isEqual(
                configuredApiKey.getBytes(StandardCharsets.UTF_8),
                providedApiKey.getBytes(StandardCharsets.UTF_8));
    }

    private void writeError(
            HttpServletResponse response,
            HttpServletRequest request,
            HttpStatus status,
            String message) throws IOException {
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        objectMapper.writeValue(response.getWriter(), new ErrorResponse(
                LocalDateTime.now(), status.value(), message, request.getRequestURI()));
    }
}
