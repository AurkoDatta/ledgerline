package ledgerline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ledgerline.support.LedgerlinePostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** Settings that must stop the application from starting, and the warning the mutation profile gives. */
@ExtendWith(OutputCaptureExtension.class)
class StartupChecksIT {

    @Test
    void startsWithTheNormalSettings() {
        try (ConfigurableApplicationContext context = start(List.of("api"), Map.of())) {
            assertThat(context.isRunning()).isTrue();
        }
    }

    @Test
    void refusesAMutationPropertyWithoutTheMutationProfile() {
        assertThatThrownBy(() -> start(List.of("api"), Map.of(), "ledgerline.mutation.skip-idempotency=true"))
                .hasStackTraceContaining("ledgerline.mutation.* is set but the 'mutation' profile is not active");
    }

    @Test
    void refusesTheSkipInboxSwitchWithoutTheMutationProfile() {
        assertThatThrownBy(() -> start(List.of("consumer"), Map.of("LEDGERLINE_MUTATION_SKIP_INBOX", "true")))
                .hasStackTraceContaining("ledgerline.mutation.* is set but the 'mutation' profile is not active");
    }

    @Test
    void refusesAMutationEnvironmentVariableWithoutTheMutationProfile() {
        assertThatThrownBy(() -> start(List.of("api"), Map.of("LEDGERLINE_MUTATION_SKIP_IDEMPOTENCY", "true")))
                .hasStackTraceContaining("ledgerline.mutation.* is set but the 'mutation' profile is not active");
    }

    @Test
    void refusesAnUnknownMutationSwitchUnderTheMutationProfile() {
        assertThatThrownBy(() -> start(List.of("api", "mutation"), Map.of(),
                "ledgerline.mutation.skip-everything=true"))
                .hasStackTraceContaining("skip-everything");
    }

    @Test
    void logsAWarningForEachActiveSwitchUnderTheMutationProfile(CapturedOutput output) {
        try (ConfigurableApplicationContext context = start(List.of("api", "mutation"),
                Map.of("LEDGERLINE_MUTATION_SKIP_IDEMPOTENCY", "true"))) {
            assertThat(output.getOut()).containsPattern("WARN .*Mutation switch active: "
                    + "ledgerline\\.mutation\\.skip-idempotency");
            assertThat(output.getOut()).doesNotContain("ledgerline.mutation.skip-inbox");
        }
    }

    @Test
    void refusesToStartWithoutAnApiKey() {
        assertThatThrownBy(() -> start(List.of("api"), Map.of(), "ledgerline.api-key="))
                .hasStackTraceContaining("LEDGERLINE_API_KEY must be set");
    }

    @Test
    void refusesToStartWhenTheAppRoleCannotLogInBeforeAcceptingRequests(CapturedOutput output) {
        assertThatThrownBy(() -> start(List.of("api"), Map.of(), "spring.datasource.password=wrong"))
                .hasStackTraceContaining("password authentication failed for user \"ledgerline_app\"");
        assertThat(output.getOut()).doesNotContain("Tomcat started on port");
    }

    /**
     * Starts the app on a random port. The properties go in ahead of application.yaml, as command-line
     * arguments would; {@code env} plays the part of real environment variables.
     */
    private static ConfigurableApplicationContext start(List<String> profiles, Map<String, Object> env,
                                                        String... overrides) {
        List<String> pairs = new ArrayList<>(Arrays.asList(LedgerlinePostgres.springProperties()));
        pairs.add("server.port=0");
        pairs.addAll(Arrays.asList(overrides));
        Map<String, Object> properties = new LinkedHashMap<>();
        pairs.forEach(pair -> properties.put(pair.substring(0, pair.indexOf('=')), pair.substring(pair.indexOf('=') + 1)));
        return new SpringApplicationBuilder(LedgerlineApplication.class)
                .profiles(profiles.toArray(String[]::new))
                .initializers(context -> {
                    MutablePropertySources sources = context.getEnvironment().getPropertySources();
                    sources.addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", env));
                    sources.addFirst(new MapPropertySource("testProperties", properties));
                })
                .run();
    }
}
