package com.cc01cc.p.xihe.cp.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;
import java.util.function.Function;

@RestController
@RequestMapping("/api/v1/bootstrap/first-run-account")
public class FirstRunAccountController {
    private final FirstRunAccountService service;
    private final Function<String, String> env;
    @Autowired
    public FirstRunAccountController(FirstRunAccountService service) {
        this(service, FirstRunLocalAccess::envValue);
    }
    public FirstRunAccountController(FirstRunAccountService service, Function<String, String> env) {
        this.service = service;
        this.env = env;
    }
    @PostMapping
    public ResponseEntity<?> disclose(HttpServletRequest request) {
        ResponseEntity<?> denied = localGate(request);
        if (denied != null) {
            return denied;
        }
        return ResponseEntity.ok(service.disclose());
    }
    @GetMapping("/status")
    public ResponseEntity<?> status(HttpServletRequest request) {
        boolean pending = service.pending();
        ResponseEntity<?> denied = localGate(request, true);
        if (denied != null) {
            return denied;
        }
        return ResponseEntity.ok(Map.of("pending", pending));
    }
    @PostMapping("/acknowledge")
    public ResponseEntity<?> acknowledge(HttpServletRequest request) {
        ResponseEntity<?> denied = localGate(request);
        if (denied != null) {
            return denied;
        }
        return ResponseEntity.ok(Map.of("acknowledged", service.acknowledge()));
    }
    @PostMapping("/rewrite")
    public ResponseEntity<?> rewrite(@RequestBody(required = false) Map<String, Object> body,
                                     HttpServletRequest request) {
        ResponseEntity<?> denied = localGate(request);
        if (denied != null) {
            return denied;
        }
        if (body != null && body.containsKey("email")) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "email is not editable on the first-run rewrite face");
        }
        String username = body == null ? null : asString(body.get("username"));
        String password = body == null ? null : asString(body.get("password"));
        return ResponseEntity.ok(service.rewrite(username, password));
    }
    private ResponseEntity<?> localGate(HttpServletRequest request) {
        return localGate(request, service.pending());
    }
    private ResponseEntity<?> localGate(HttpServletRequest request, boolean allowProd) {
        String denial = FirstRunLocalAccess.denial(request, env, allowProd).orElse(null);
        if (denial == null) {
            return null;
        }
        return ProblemDetailsHandler.problemResponse(HttpStatus.FORBIDDEN,
                FirstRunAccountService.CODE_NOT_AVAILABLE,
                "The first-run account face is closed for this caller (gate=" + denial + ")");
    }
    private static String asString(Object value) {
        return value instanceof String text ? text : null;
    }
}
