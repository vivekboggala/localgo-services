package com.localgo;

import com.google.firebase.FirebaseApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * JUnit 5 startup guard that fails any non-@Tag("live") test whose resolved
 * Firebase project ID is in PROD_PROJECT_IDS (default: localgo-824dd).
 */
public class ProdProjectGuardExtension implements BeforeAllCallback {

    private static final String DEFAULT_PROD_PROJECT_IDS = "localgo-824dd";

    @Override
    public void beforeAll(ExtensionContext context) {
        Class<?> testClass = context.getRequiredTestClass();
        Tag classTag = testClass.getAnnotation(Tag.class);
        if (classTag != null && "live".equalsIgnoreCase(classTag.value())) {
            return;
        }
        if (context.getTags().stream().anyMatch(t -> "live".equalsIgnoreCase(t))) {
            return;
        }

        String rawProdIds = firstNonBlank(
                System.getProperty("prod.project.ids"),
                System.getenv("PROD_PROJECT_IDS"),
                DEFAULT_PROD_PROJECT_IDS
        );
        Set<String> prodIds = Arrays.stream(rawProdIds.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(String::toLowerCase)
                .collect(Collectors.toSet());

        String resolvedProjectId = resolveProjectId();
        if (resolvedProjectId != null && prodIds.contains(resolvedProjectId.trim().toLowerCase())) {
            throw new AssertionError(
                    "SAFETY GUARD: Refusing to run non-@Tag(\"live\") test '" + testClass.getSimpleName() +
                    "' against protected Firebase project '" + resolvedProjectId + "'. " +
                    "Use FIRESTORE_EMULATOR_HOST and APP_FIREBASE_PROJECT_ID=localgo-test-emulator."
            );
        }
    }

    private String resolveProjectId() {
        if (!FirebaseApp.getApps().isEmpty()) {
            String appProjectId = FirebaseApp.getInstance().getOptions().getProjectId();
            if (appProjectId != null && !appProjectId.isBlank()) {
                return appProjectId;
            }
        }
        return firstNonBlank(
                System.getProperty("app.firebase.project-id"),
                System.getenv("APP_FIREBASE_PROJECT_ID"),
                System.getenv("GOOGLE_CLOUD_PROJECT"),
                System.getenv("GCLOUD_PROJECT")
        );
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
