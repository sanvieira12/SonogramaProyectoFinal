package com.sonograma.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class EcommerceApiKeyFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void failsClosedWhenServerKeyIsNotConfigured() throws Exception {
        EcommerceApiKeyFilter filter = new EcommerceApiKeyFilter("", objectMapper);
        MockHttpServletRequest request = ecommerceRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("La cadena no debe ejecutarse sin configuración");
        });

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("no está configurada");
    }

    @Test
    void acceptsOnlyTheConfiguredKeyUnderTheApplicationContextPath() throws Exception {
        EcommerceApiKeyFilter filter = new EcommerceApiKeyFilter("secret", objectMapper);
        MockHttpServletRequest request = ecommerceRequest();
        request.addHeader(EcommerceApiKeyFilter.API_KEY_HEADER, "secret");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> continued.set(true));

        assertThat(continued).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private MockHttpServletRequest ecommerceRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/ecommerce/v1/catalogo");
        request.setContextPath("/api");
        return request;
    }
}
