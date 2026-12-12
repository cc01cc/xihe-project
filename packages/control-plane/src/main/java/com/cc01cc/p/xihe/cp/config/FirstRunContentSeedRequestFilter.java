package com.cc01cc.p.xihe.cp.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

@Component
public class FirstRunContentSeedRequestFilter extends OncePerRequestFilter {
    private static final Logger logger = LoggerFactory.getLogger(FirstRunContentSeedRequestFilter.class);
    static final String REGISTER_PATH = "/api/v1/auth/register";
    static final String BOOTSTRAP_STATUS_PATH = "/api/v1/auth/bootstrap-status";
    static final String SEED_STATUS_PATH = "/api/v1/auth/seed-status";
    private final FirstRunContentSeedTrigger trigger;
    public FirstRunContentSeedRequestFilter(FirstRunContentSeedTrigger trigger) {
        this.trigger = trigger;
    }
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        chain.doFilter(request, response);
        try {
            String path = request.getRequestURI();
            if (path == null || request.getMethod() == null) {
                return;
            }
            int status = response.getStatus();
            if ("POST".equalsIgnoreCase(request.getMethod())
                    && path.endsWith(REGISTER_PATH)
                    && status >= 200 && status < 300) {
                trigger.afterFirstAccountCreated();
            } else if ("GET".equalsIgnoreCase(request.getMethod())
                    && (path.endsWith(BOOTSTRAP_STATUS_PATH) || path.endsWith(SEED_STATUS_PATH))
                    && status == 200) {
                trigger.retryIfPending();
            }
        } catch (Exception unexpected) {
            logger.warn("seed-content: the first-run request hook swallowed an unexpected failure ({})",
                    unexpected.getClass().getSimpleName());
        }
    }
}
