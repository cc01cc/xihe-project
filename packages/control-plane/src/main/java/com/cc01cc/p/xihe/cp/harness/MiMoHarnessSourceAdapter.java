package com.cc01cc.p.xihe.cp.harness;

import org.springframework.stereotype.Component;
import java.nio.file.Path;

@Component
public class MiMoHarnessSourceAdapter extends KiloFamilyHarnessSourceAdapter {
    public MiMoHarnessSourceAdapter() {
        super(defaultDbPath("MIMO_DB", "mimocode/mimocode.db"),
                "mimo", "MiMo Desktop", "MIMO_DB_NOT_FOUND");
    }
    MiMoHarnessSourceAdapter(Path dbPath) {
        super(dbPath, "mimo", "MiMo Desktop", "MIMO_DB_NOT_FOUND");
    }
}
