package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.filter.CorsFilter;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class SecurityConfigCorsTest {

    @Test
    void grantsTheConfiguredOriginAndDoesNotGrantAForeignOne() throws Exception {
        SecurityConfig config = new SecurityConfig(null, null, null, null, false, false, "", "",
                "http://127.0.0.1:28131");
        var configuration = config.corsConfigurationSource()
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/probe"));
        assertEquals(java.util.List.of("http://127.0.0.1:28131"),
                configuration.getAllowedOrigins());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilter(new CorsFilter(config.corsConfigurationSource()))
                .build();

        mvc.perform(get("/probe")
                        .header("Origin", "http://127.0.0.1:28131"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin",
                        "http://127.0.0.1:28131"));
        mvc.perform(get("/probe")
                        .header("Origin", "http://127.0.0.1:28231"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void wildcardAndMalformedOriginsAreRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> SecurityConfig.parseCorsAllowedOrigins("*"));
        assertThrows(IllegalArgumentException.class,
                () -> SecurityConfig.parseCorsAllowedOrigins("http://127.0.0.1:28131/path"));
        assertEquals(java.util.List.of("http://127.0.0.1:28131"),
                SecurityConfig.parseCorsAllowedOrigins("HTTP://127.0.0.1:28131/"));
    }

    @RestController
    private static final class ProbeController {
        @GetMapping("/probe")
        String probe() {
            return "ok";
        }
    }
}
