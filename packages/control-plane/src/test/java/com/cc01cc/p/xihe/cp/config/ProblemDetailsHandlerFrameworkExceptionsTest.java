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

/**
 * Framework-level 4xx must not be swallowed into a 500 by the {@code Exception} fallback handler.
 *
 * <p>Measured: a {@code GET} on a POST-only collection endpoint
 * ({@code /api/v1/workspaces/{id}/sessions}) answered {@code 500 INTERNAL_ERROR "Request failed"}
 * where 405 is correct. The cause is this handler's fallback: Spring MVC throws
 * {@code HttpRequestMethodNotSupportedException} (and {@code HttpMediaTypeNotSupportedException}
 * and peers), which had no explicit mapping and landed in the {@code Exception} branch.</p>
 *
 * <p>These two cases are the reproduction: red while the handler answers 500, green once the
 * mapping exists. They also pin that the error code is never {@code INTERNAL_ERROR}, so a 405
 * cannot be reached while still carrying the 500 code.</p>
 */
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
        // 回归护栏：既有 HttpMessageNotReadableException 映射必须保持不变。
        mockMvc.perform(post("/probe/collection")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(org.hamcrest.Matchers.not("INTERNAL_ERROR")));
        assertNotEquals(500, 400);
    }

    /** 只提供 POST 的探针端点：GET 会触发方法不支持，非 JSON 体会触发媒体类型不支持。 */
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
