package ledgerline.harness.run;

import java.io.PrintStream;
import java.util.List;

import ledgerline.harness.run.HarnessOptions.UsageException;

/** Command line entry point of the harness. */
public final class HarnessMain {

    static final int OK = 0;
    static final int NOT_BUILT = 1;
    static final int USAGE_ERROR = 2;

    static final String USAGE = """
            Usage: harness [--runs K] [--seed S] [--duration D] [--mutation M]
                   harness --replay results/runs/<id>

              --runs K        number of seeded runs, 1 to %d (default 1)
              --seed S        64-bit run seed (default: picked at start and written to run.json)
              --duration D    fault window per run, seconds or minutes, 1s to 60m (default 120s)
              --mutation M    start the app with a mutation switch: skip-idempotency or skip-inbox
              --replay DIR    rerun one recorded run from its run.json; takes no other option
              --help          print this text
            """.formatted(HarnessOptions.MAX_RUNS);

    private HarnessMain() {
    }

    public static void main(String[] args) {
        int code = run(List.of(args), System.out, System.err);
        if (code != OK) {
            System.exit(code);
        }
    }

    /** Parses the arguments and returns the process exit code. */
    static int run(List<String> args, PrintStream out, PrintStream err) {
        if (args.isEmpty() || args.equals(List.of("--help"))) {
            out.print(USAGE);
            return OK;
        }
        HarnessOptions options;
        try {
            options = HarnessOptions.parse(args);
        } catch (UsageException e) {
            err.println("harness: " + e.getMessage());
            err.print(USAGE);
            return USAGE_ERROR;
        }
        out.println("harness: " + describe(options));
        err.println("harness: running is not built yet; the run phases arrive in a later change");
        return NOT_BUILT;
    }

    private static String describe(HarnessOptions o) {
        if (o.isReplay()) {
            return "replay of " + o.replay().orElseThrow();
        }
        return "runs=" + o.runs()
                + " seed=" + (o.seed().isPresent() ? Long.toString(o.seed().getAsLong()) : "(picked at start)")
                + " duration=" + o.duration().toSeconds() + "s"
                + " mutation=" + o.mutation().map(HarnessOptions.Mutation::flag).orElse("none");
    }
}
