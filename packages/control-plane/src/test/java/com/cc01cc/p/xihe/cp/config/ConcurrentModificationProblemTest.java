package com.cc01cc.p.xihe.cp.config;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConcurrentModificationProblemTest {
    private final ProblemDetailsHandler handler = new ProblemDetailsHandler(5000);
    @Test
    void deadlockLoserMapsToRetryableConflict() {
        HttpServletRequest request = request("/api/v1/bindings");
        var response = handler.concurrentModification(
                new DeadlockLoserDataAccessException("deadlock detected", null), request);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("CONCURRENT_MODIFICATION", response.getBody().get("code"));
    }
    @Test
    void serializationFailureMapsToRetryableConflict() {
        HttpServletRequest request = request("/api/v1/roles");
        var response = handler.concurrentModification(
                new PessimisticLockingFailureException("could not serialize access"), request);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("CONCURRENT_MODIFICATION", response.getBody().get("code"));
    }
    @Test
    void lockTimeoutKeepsItsServiceUnavailableSemantics() {
        HttpServletRequest request = request("/api/v1/bindings");
        var response = handler.lockTimeout(
                new CannotAcquireLockException("canceling statement due to lock timeout"), request);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("OPERATION_LOCK_TIMEOUT", response.getBody().get("code"));
    }
    @Test
    void timeoutSubclassIsMoreSpecificThanTheConflictHandlerContract() {
        assertEquals(true, PessimisticLockingFailureException.class
                .isAssignableFrom(CannotAcquireLockException.class));
    }
    private static HttpServletRequest request(String uri) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn(uri);
        return request;
    }
}
