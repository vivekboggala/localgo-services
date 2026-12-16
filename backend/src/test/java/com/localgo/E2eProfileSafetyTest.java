package com.localgo;

import com.localgo.e2e.E2eTestController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class E2eProfileSafetyTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void e2eControllerAndEndpointDoNotExistOutsideE2eProfile() throws Exception {
        assertTrue(context.getBeansOfType(E2eTestController.class).isEmpty(),
                "E2eTestController must NOT be registered when e2e profile is inactive");

        mockMvc.perform(get("/api/e2e/otp").param("email", "test@example.com"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void e2eProfileRefusesProductionProjectIds() {
        assertThrows(IllegalStateException.class,
                () -> E2eTestController.assertNotProdProject("localgo-824dd", null));
        assertThrows(IllegalStateException.class,
                () -> E2eTestController.assertNotProdProject("custom-prod", "localgo-824dd,custom-prod"));
        assertDoesNotThrow(() -> E2eTestController.assertNotProdProject("localgo-test-emulator", null));
    }
}
