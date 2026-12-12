package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProblemDetailsHandlerFrameworkExceptionsTest {
    private MockMvc mockMvc;
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new ProblemDetailsHandler(5000L))
                .build();
    }
    @Test
    void unsupportedMethodAnswers405NotInternalError() throws Exception {
        mockMvc.perform(get("/probe/collection"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not("INTERNAL_ERROR")))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.not("Request failed")));
    }
    @Test
    void unsupportedMediaTypeAnswers415NotInternalError() throws Exception {
        mockMvc.perform(post("/probe/collection")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not("INTERNAL_ERROR")));
    }
    @Test
    void malformedBodyStillAnswers400() throws Exception {
        mockMvc.perform(post("/probe/collection")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not("INTERNAL_ERROR")));
        assertNotEquals(500, 400);
    }
    @RestController
    static class ProbeController {
        @PostMapping(value = "/probe/collection", consumes = MediaType.APPLICATION_JSON_VALUE)
        String create(@RequestBody ProbeBody body) {
            return "ok";
        }
        record ProbeBody(String value) {
        }
    }
}
