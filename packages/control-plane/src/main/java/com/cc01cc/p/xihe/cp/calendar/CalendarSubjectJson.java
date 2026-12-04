package com.cc01cc.p.xihe.cp.calendar;

import tools.jackson.databind.ObjectMapper;

/** The calendar's single JSON mapper, so default/override parsing cannot drift. */
final class CalendarSubjectJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CalendarSubjectJson() {
    }

    static ObjectMapper mapper() {
        return MAPPER;
    }
}
