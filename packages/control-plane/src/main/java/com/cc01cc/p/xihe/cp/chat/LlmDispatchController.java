package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.PolicyChecked;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchException;
import com.cc01cc.p.xihe.cp.llm.LlmDispatchRequest;
import com.cc01cc.p.xihe.cp.llm.LlmDispatcher;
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
 * {@code POST /internal/v1/llm/dispatch} and {@code POST /internal/v1/llm/embed} — the CP-side LLM
 * passthrough (task-1201) and its embedding sibling (task-1252).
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
    @PolicyChecked(atom = "action:USE_WORKSPACE_RUNTIME")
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

    @PostMapping("/embed")
    @PolicyChecked(atom = "action:USE_WORKSPACE_RUNTIME")
    public void embed(@RequestBody LlmDispatchRequest request, HttpServletResponse response)
            throws IOException {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        try {
            dispatcher.embed(request, response::setStatus, response.getOutputStream());
            response.flushBuffer();
        } catch (LlmDispatchException rejected) {
            logger.warn("[LLM] service=cp event=embed_rejected code={} detail={}",
                    rejected.code(), rejected.getMessage());
            writeProblem(response, rejected.status(), rejected.code(), rejected.getMessage());
        } catch (IllegalArgumentException contractBreak) {
            logger.warn("[LLM] service=cp event=embed_contract_break detail={}",
                    contractBreak.getMessage());
            writeProblem(response, HttpStatus.CONFLICT, "LLM_DISPATCH_CONTRACT_INVALID",
                    contractBreak.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            writeProblem(response, HttpStatus.BAD_GATEWAY, "LLM_DISPATCH_INTERRUPTED",
                    "embedding dispatch interrupted");
        } catch (IOException transport) {
            if (response.isCommitted()) {
                throw transport;
            }
            logger.warn("[LLM] service=cp event=embed_transport_failed detail={}", transport.getMessage());
            writeProblem(response, HttpStatus.BAD_GATEWAY, "LLM_PROVIDER_UNREACHABLE",
                    "provider call failed: " + transport.getMessage());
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
