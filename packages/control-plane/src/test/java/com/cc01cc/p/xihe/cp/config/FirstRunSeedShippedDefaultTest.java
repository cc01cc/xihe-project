package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class FirstRunSeedShippedDefaultTest {
    @Test
    void theShippedDefaultIsOffAndDeclaredExplicitly() throws IOException {
        Properties shipped = new Properties();
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("application.properties")) {
            assertNotNull(in, "application.properties must be on the test classpath");
            shipped.load(in);
        }
        String declared = shipped.getProperty("cp.bootstrap.seed-admin");
        assertNotNull(declared, "cp.bootstrap.seed-admin must be declared in application.properties,"
                + " not left to an @Value literal");
        assertEquals("${XIHE_SEED_ADMIN:false}", declared.trim(),
                "a fresh installation must not be seeded: the default has to stay false");
    }
}
