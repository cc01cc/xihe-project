package com.cc01cc.p.xihe.cp.harness;

import org.springframework.stereotype.Component;

import java.nio.file.Path;

/** Read-only Kilo Desktop SQLite adapter. */
@Component
public class KiloHarnessSourceAdapter extends KiloFamilyHarnessSourceAdapter {

    public KiloHarnessSourceAdapter() {
        super(defaultDbPath("KILO_DB", "kilo/kilo.db"),
                "kilo", "Kilo", "KILO_DB_NOT_FOUND");
    }

    KiloHarnessSourceAdapter(Path dbPath) {
        super(dbPath, "kilo", "Kilo", "KILO_DB_NOT_FOUND");
    }
}
