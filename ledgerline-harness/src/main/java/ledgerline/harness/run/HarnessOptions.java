package ledgerline.harness.run;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What one harness invocation asks for. Either a new campaign ({@code runs}, {@code seed},
 * {@code duration}, {@code mutation}) or the replay of one recorded run, never both.
 *
 * @param seed empty when none was given; the run then picks one and records it
 */
public record HarnessOptions(int runs, OptionalLong seed, Duration duration, Optional<Path> replay,
                             Optional<Mutation> mutation) {

    public static final int MAX_RUNS = 10_000;
    public static final Duration DEFAULT_DURATION = Duration.ofSeconds(120);
    public static final Duration MIN_DURATION = Duration.ofSeconds(1);
    public static final Duration MAX_DURATION = Duration.ofHours(1);

    private static final Set<String> OPTIONS = Set.of(
            "--runs", "--seed", "--duration", "--replay", "--mutation");
    private static final Pattern RUNS = Pattern.compile("^[1-9][0-9]{0,4}$");
    private static final Pattern DURATION = Pattern.compile("^([1-9][0-9]{0,5})(s|m)$");

    /** The mutation switches a run may turn on, by their property names. */
    public enum Mutation {
        SKIP_IDEMPOTENCY("skip-idempotency"),
        SKIP_INBOX("skip-inbox"),
        /** Optional: offsets committed before the database transaction, caught only when a kill lands in between. */
        COMMIT_OFFSET_FIRST("commit-offset-first");

        private final String flag;

        Mutation(String flag) {
            this.flag = flag;
        }

        public String flag() {
            return flag;
        }

        static Mutation parse(String value) {
            return Arrays.stream(values())
                    .filter(m -> m.flag.equals(value))
                    .findFirst()
                    .orElseThrow(() -> new UsageException("--mutation must be one of "
                            + Arrays.stream(values()).map(Mutation::flag).toList() + ", got '" + value + "'"));
        }
    }

    /** Thrown for any argument the harness cannot accept; the message says which and why. */
    public static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    public boolean isReplay() {
        return replay.isPresent();
    }

    /** Parses the arguments. Every option takes one value and may appear once. */
    public static HarnessOptions parse(List<String> args) {
        Integer runs = null;
        Long seed = null;
        Duration duration = null;
        Path replay = null;
        Mutation mutation = null;
        for (int i = 0; i < args.size(); i += 2) {
            String option = args.get(i);
            if (!OPTIONS.contains(option)) {
                throw new UsageException("unknown option '" + option + "'");
            }
            if (i + 1 >= args.size()) {
                throw new UsageException(option + " needs a value");
            }
            String value = args.get(i + 1);
            switch (option) {
                case "--runs" -> runs = once(runs, option, parseRuns(value));
                case "--seed" -> seed = once(seed, option, parseSeed(value));
                case "--duration" -> duration = once(duration, option, parseDuration(value));
                case "--replay" -> replay = once(replay, option, parseReplay(value));
                case "--mutation" -> mutation = once(mutation, option, Mutation.parse(value));
                default -> throw new UsageException("unknown option '" + option + "'");
            }
        }
        if (replay != null && (runs != null || seed != null || duration != null || mutation != null)) {
            throw new UsageException("--replay takes everything from the recorded run; use it alone");
        }
        return new HarnessOptions(
                runs == null ? 1 : runs,
                seed == null ? OptionalLong.empty() : OptionalLong.of(seed),
                duration == null ? DEFAULT_DURATION : duration,
                Optional.ofNullable(replay),
                Optional.ofNullable(mutation));
    }

    private static <T> T once(T current, String option, T value) {
        if (current != null) {
            throw new UsageException(option + " given more than once");
        }
        return value;
    }

    /** Plain digits only, like --duration: no sign, no leading zero. */
    private static int parseRuns(String value) {
        if (RUNS.matcher(value).matches() && Integer.parseInt(value) <= MAX_RUNS) {
            return Integer.parseInt(value);
        }
        throw new UsageException("--runs must be a whole number from 1 to " + MAX_RUNS + ", got '" + value + "'");
    }

    private static long parseSeed(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new UsageException("--seed must be a 64-bit whole number, got '" + value + "'");
        }
    }

    /** Seconds or minutes, such as {@code 120s} or {@code 2m}, from 1 s to 1 h. */
    private static Duration parseDuration(String value) {
        Matcher m = DURATION.matcher(value);
        if (m.matches()) {
            long amount = Long.parseLong(m.group(1));
            Duration duration = m.group(2).equals("s") ? Duration.ofSeconds(amount) : Duration.ofMinutes(amount);
            if (duration.compareTo(MIN_DURATION) >= 0 && duration.compareTo(MAX_DURATION) <= 0) {
                return duration;
            }
        }
        throw new UsageException("--duration must be seconds or minutes from 1s to 60m, such as 120s or 2m, got '"
                + value + "'");
    }

    private static Path parseReplay(String value) {
        if (value.isBlank()) {
            throw new UsageException("--replay needs a run directory, such as results/runs/<id>");
        }
        return Path.of(value);
    }
}
