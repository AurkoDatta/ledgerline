package ledgerline.harness.support;

import java.nio.file.Files;
import java.nio.file.Path;

import org.testcontainers.images.builder.ImageFromDockerfile;

/** The app image and the roles script that the harness integration tests start containers from. */
public final class AppImage {

    public static final Path ROLES = Path.of("..", "deploy", "postgres", "initdb", "01-roles.sql");
    private static final Path APP_JAR = Path.of("target", "app", "ledgerline.jar");

    /** Built once per JVM from the jar the build copies in before the integration tests. */
    public static final ImageFromDockerfile IMAGE = new ImageFromDockerfile("ledgerline-harness-checks", false)
            .withFileFromPath("ledgerline.jar", requireJar())
            .withDockerfileFromBuilder(b -> b
                    .from("eclipse-temurin:21.0.13.1_2-jre-noble")
                    .copy("ledgerline.jar", "/app/ledgerline.jar")
                    .entryPoint("java", "-XX:MaxRAMPercentage=75", "-jar", "/app/ledgerline.jar")
                    .build());

    private AppImage() {
    }

    private static Path requireJar() {
        if (!Files.isRegularFile(APP_JAR)) {
            throw new IllegalStateException(APP_JAR.toAbsolutePath()
                    + " is missing; run with -Pharness-checks or -Pchecker-scale so the build copies the app jar");
        }
        return APP_JAR;
    }
}
