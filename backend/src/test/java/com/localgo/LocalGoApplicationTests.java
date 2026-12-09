package com.localgo;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class LocalGoApplicationTests {

    @BeforeAll
    static void requireFirestoreEmulator() {
        String emulatorHost = System.getenv("FIRESTORE_EMULATOR_HOST");
        Assumptions.assumeTrue(emulatorHost != null && !emulatorHost.isBlank(),
                "Skipping full Spring context load without FIRESTORE_EMULATOR_HOST");
    }

    @Test
    void contextLoads() {
    }
}
