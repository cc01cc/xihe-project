package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

/** Shared calendar error mapping, kept out of the already-large CalendarService. */
public final class CalendarApiErrors {

    private CalendarApiErrors() {
    }

    public static CpApiException badRequest(String code, String message) {
        return new CpApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static CpApiException forbidden(String message) {
        return new CpApiException(HttpStatus.FORBIDDEN, "CALENDAR_FORBIDDEN", message);
    }

    public static CpApiException conflict(String message) {
        return new CpApiException(HttpStatus.CONFLICT, "CALENDAR_CONFLICT", message);
    }

    public static CpApiException dataInvalid(RuntimeException invalid) {
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                "CALENDAR_DATA_INVALID", "Stored calendar payload is invalid");
    }
}
