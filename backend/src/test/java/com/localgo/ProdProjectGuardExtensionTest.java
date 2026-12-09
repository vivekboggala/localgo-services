package com.localgo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProdProjectGuardExtensionTest {

    @Test
    void failsWhenResolvedProjectIdIsInProdListAndNotTaggedLive() {
        ProdProjectGuardExtension guard = new ProdProjectGuardExtension();
        ExtensionContext ctx = mock(ExtensionContext.class);
        doReturn(ProdProjectGuardExtensionTest.class).when(ctx).getRequiredTestClass();
        when(ctx.getTags()).thenReturn(Set.of());

        String prev = System.getProperty("app.firebase.project-id");
        try {
            System.setProperty("app.firebase.project-id", "localgo-824dd");
            AssertionError err = assertThrows(AssertionError.class, () -> guard.beforeAll(ctx));
            assertTrue(err.getMessage().contains("SAFETY GUARD"));
        } finally {
            if (prev == null) {
                System.clearProperty("app.firebase.project-id");
            } else {
                System.setProperty("app.firebase.project-id", prev);
            }
        }
    }

    @Test
    void allowsProdProjectIdWhenTaggedLive() {
        ProdProjectGuardExtension guard = new ProdProjectGuardExtension();
        ExtensionContext ctx = mock(ExtensionContext.class);
        doReturn(FirebaseTest.class).when(ctx).getRequiredTestClass();

        String prev = System.getProperty("app.firebase.project-id");
        try {
            System.setProperty("app.firebase.project-id", "localgo-824dd");
            assertDoesNotThrow(() -> guard.beforeAll(ctx));
        } finally {
            if (prev == null) {
                System.clearProperty("app.firebase.project-id");
            } else {
                System.setProperty("app.firebase.project-id", prev);
            }
        }
    }
}
