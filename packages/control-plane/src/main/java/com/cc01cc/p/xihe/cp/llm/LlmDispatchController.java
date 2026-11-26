package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * {@code POST /internal/v1/llm/dispatch} — the CP-side LLM passthrough (task-1201).
 *
 * <p>Service-to-service only: the global {@code /internal/v1/**} rule requires
 * {@code ROLE_INTERNAL_SERVICE} and the internal-token filter, exactly like the other internal
 * routes. The response is the provider's stream, relayed unchanged; on a pre-stream rejection the
 * status is rewritten to a problem+json body so a caller never sees a 200 with an error inside.</p>
 */
@RestController
@RequestMapping("/internal/v1/llm")
public class LlmDispatchController {

    private static final Logger logger = LoggerFactory.getLogger(LlmDispatchController.class);

    private final LlmDispatcher dispatcher;
    private final ObjectMapper mapper;

    public LlmDispatchController(LlmDispatcher dispatcher, ObjectMapper mapper) {
        this.dispatcher = dispatcher;
        this.mapper = mapper;
    }

    @PostMapping("/dispatch")
    public void dispatch(@RequestBody LlmDispatchRequest request, HttpServletResponse response)
            throws IOException {
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        try {
            dispatcher.dispatch(request, response::setStatus, response.getOutputStream());
            response.flushBuffer();
        } catch (LlmDispatchException rejected) {
            logger.warn("[LLM] service=cp event=dispatch_rejected code={} detail={}",
                    rejected.code(), rejected.getMessage());
            writeProblem(response, rejected.status(), rejected.code(), rejected.getMessage());
        } catch (IllegalArgumentException contractBreak) {
            logger.warn("[LLM] service=cp event=dispatch_contract_break detail={}",
                    contractBreak.getMessage());
            writeProblem(response, HttpStatus.CONFLICT, "LLM_DISPATCH_CONTRACT_INVALID",
                    contractBreak.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            writeProblem(response, HttpStatus.BAD_GATEWAY, "LLM_DISPATCH_INTERRUPTED",
                    "dispatch interrupted");
        } catch (IOException transport) {
            if (response.isCommitted()) {
                throw transport;
            }
            logger.warn("[LLM] service=cp event=dispatch_transport_failed detail={}", transport.getMessage());
            writeProblem(response, HttpStatus.BAD_GATEWAY, "LLM_PROVIDER_UNREACHABLE",
                    "provider stream failed: " + transport.getMessage());
        }
    }

    private void writeProblem(HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.reset();
        ResponseEntity<Map<String, Object>> problem =
                ProblemDetailsHandler.problemResponse(status, code, detail);
        response.setStatus(problem.getStatusCode().value());
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getOutputStream(), problem.getBody());
        response.flushBuffer();
    }
}
