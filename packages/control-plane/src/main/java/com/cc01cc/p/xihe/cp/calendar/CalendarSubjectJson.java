package com.cc01cc.p.xihe.cp.calendar;

import tools.jackson.databind.ObjectMapper;

final class CalendarSubjectJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private CalendarSubjectJson() {
    }
    static ObjectMapper mapper() {
        return MAPPER;
    }
}
