package com.cc01cc.p.xihe.cp.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NameFormatTest {
    @ParameterizedTest
    @ValueSource(strings = {"Zoe", "zoe", "张三", "zoe2026", "Agent2", "李明2", "中", "a"})
    void accepts_letters_chinese_and_digits_without_leading_digit(String value) {
        assertTrue(NameFormat.isValid(value), value + " should be a valid name");
    }
    @ParameterizedTest
    @ValueSource(strings = {
            "1Zoe",          // 数字开头
            "123",
            " zoe",          // 前导空格（含空格）
            "zoe ",          // 尾随空格
            "zoe wang",      // 中间空格
            "张 三",
            "zoe_wang",      // 下划线
            "zoe-wang",      // 连字符
            "zoe.wang",      // 点
            "zoe@example",   // @
            "张三（PM）",     // 中文括号
            "Zoë",           // 非 ASCII 字母（不在允许集内）
            ""
    })
    void rejects_leading_digit_spaces_and_symbols(String value) {
        assertFalse(NameFormat.isValid(value), value + " should be rejected");
    }
    @Test
    void require_throws_the_dedicated_code_not_the_generic_bad_request() {
        CpApiException thrown = assertThrows(CpApiException.class,
                () -> NameFormat.require("zoe wang", "name"));
        assertEquals(NameFormat.CODE, thrown.getCode());
        assertEquals(400, thrown.getStatus().value());
        assertTrue(thrown.getMessage().contains("name"));
    }
    @Test
    void require_rejects_blank_and_null_with_the_same_code() {
        assertEquals(NameFormat.CODE,
                assertThrows(CpApiException.class, () -> NameFormat.require("", "username")).getCode());
        assertEquals(NameFormat.CODE,
                assertThrows(CpApiException.class, () -> NameFormat.require(null, "username")).getCode());
    }
    @Test
    void require_rejects_overlong_names() {
        String tooLong = "a".repeat(NameFormat.MAX_LENGTH + 1);
        assertEquals(NameFormat.CODE,
                assertThrows(CpApiException.class, () -> NameFormat.require(tooLong, "name")).getCode());
    }
    @Test
    void require_returns_the_value_unchanged() {
        assertEquals("张三", NameFormat.require("张三", "name"));
        assertEquals("Zoe2026", NameFormat.require("Zoe2026", "username"));
    }
    @Test
    void username_surface_uses_its_own_32_limit_not_the_agent_name_64() {
        assertEquals(32, NameFormat.USERNAME_MAX_LENGTH);
        assertTrue(NameFormat.isValidUsername("a".repeat(32)));
        assertFalse(NameFormat.isValidUsername("a".repeat(33)));
        assertEquals(NameFormat.CODE, assertThrows(CpApiException.class,
                () -> NameFormat.require("a".repeat(33), "username",
                        NameFormat.USERNAME_MAX_LENGTH)).getCode());
        assertTrue(NameFormat.isValid("a".repeat(64)));
        assertEquals(NameFormat.MAX_LENGTH, 64);
    }
    @Test
    void username_surface_accepts_uppercase_and_chinese_since_v29() {
        assertTrue(NameFormat.isValidUsername("Zhang"));
        assertTrue(NameFormat.isValidUsername("李小明"));
        assertTrue(NameFormat.isValidUsername("Zoe2026"));
        assertFalse(NameFormat.isValidUsername("Zhang San"));
        assertFalse(NameFormat.isValidUsername("zhang-san"));
        assertFalse(NameFormat.isValidUsername("1zhang"));
    }
}
