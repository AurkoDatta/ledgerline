package ledgerline.harness.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.run.HarnessOptions.UsageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HarnessMainTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void noArgumentsPrintsUsageAndSucceeds() {
        assertThat(run()).isEqualTo(HarnessMain.OK);
        assertThat(out()).isEqualTo(HarnessMain.USAGE).contains("--runs", "--seed", "--duration", "--replay",
                "--mutation");
        assertThat(err()).isEmpty();
    }

    @Test
    void helpPrintsUsage() {
        assertThat(run("--help")).isEqualTo(HarnessMain.OK);
        assertThat(out()).isEqualTo(HarnessMain.USAGE);
    }

    @Test
    void aBadArgumentIsAUsageErrorWithTheReasonAndTheUsage() {
        assertThat(run("--runs", "0")).isEqualTo(HarnessMain.USAGE_ERROR);
        assertThat(err()).startsWith("harness: --runs must be a whole number from 1 to 10000, got '0'")
                .contains(HarnessMain.USAGE);
        assertThat(out()).isEmpty();
    }

    @Test
    void validOptionsAreEchoedAndReportedAsNotBuiltYet() {
        assertThat(run("--runs", "3", "--seed", "42", "--duration", "30s", "--mutation", "skip-inbox"))
                .isEqualTo(HarnessMain.NOT_BUILT);
        assertThat(out()).isEqualTo("harness: runs=3 seed=42 duration=30s mutation=skip-inbox\n");
        assertThat(err()).contains("not built yet");
    }

    @Test
    void defaults() {
        HarnessOptions o = HarnessOptions.parse(List.of());

        assertThat(o.runs()).isEqualTo(1);
        assertThat(o.seed()).isEmpty();
        assertThat(o.duration()).isEqualTo(Duration.ofSeconds(120));
        assertThat(o.replay()).isEmpty();
        assertThat(o.mutation()).isEmpty();
    }

    @Test
    void parsesEveryRunOption() {
        HarnessOptions o = HarnessOptions.parse(List.of(
                "--mutation", "skip-idempotency", "--duration", "2m", "--seed", "-9223372036854775808", "--runs", "50"));

        assertThat(o.runs()).isEqualTo(50);
        assertThat(o.seed()).hasValue(Long.MIN_VALUE);
        assertThat(o.duration()).isEqualTo(Duration.ofMinutes(2));
        assertThat(o.mutation()).contains(Mutation.SKIP_IDEMPOTENCY);
        assertThat(o.isReplay()).isFalse();
    }

    @Test
    void parsesAReplay() {
        HarnessOptions o = HarnessOptions.parse(List.of("--replay", "results/runs/20261205T101500Z-42"));

        assertThat(o.isReplay()).isTrue();
        assertThat(o.replay()).contains(Path.of("results/runs/20261205T101500Z-42"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "--runs,abc                            | --runs must be a whole number",
            "--runs,10001                          | --runs must be a whole number",
            "--seed,1.5                            | --seed must be a 64-bit whole number",
            "--seed,9223372036854775808            | --seed must be a 64-bit whole number",
            "--duration,0s                         | --duration must be",
            "--duration,61m                        | --duration must be",
            "--duration,120                        | --duration must be",
            "--duration,1h                         | --duration must be",
            "--mutation,skip-everything            | --mutation must be one of [skip-idempotency, skip-inbox]",
            "--replay,                             | --replay needs a run directory",
            "--runs                                | --runs needs a value",
            "--runs,1,--runs,2                     | --runs given more than once",
            "--verbose,yes                         | unknown option '--verbose'",
            "--replay,results/runs/x,--seed,1      | --replay takes everything from the recorded run",
            "--replay,results/runs/x,--mutation,skip-inbox | --replay takes everything from the recorded run"})
    void rejects(String args, String message) {
        List<String> list = List.of(args.split(",", -1));

        assertThatThrownBy(() -> HarnessOptions.parse(list))
                .isInstanceOf(UsageException.class)
                .hasMessageContaining(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1s", "120s", "60m", "3600s"})
    void acceptsDurationsFromOneSecondToOneHour(String value) {
        assertThat(HarnessOptions.parse(List.of("--duration", value)).duration())
                .isBetween(HarnessOptions.MIN_DURATION, HarnessOptions.MAX_DURATION);
    }

    private int run(String... args) {
        return HarnessMain.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
