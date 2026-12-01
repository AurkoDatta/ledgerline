package ledgerline.recon;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** {@code ledgerline_recon_drift}: the latest run's drift, read from the database at scrape time. */
@Component
@Profile("api")
class ReconMetrics implements MeterBinder {

    static final String DRIFT_GAUGE = "ledgerline_recon_drift";

    private final ReconRepository repository;

    ReconMetrics(ReconRepository repository) {
        this.repository = repository;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(DRIFT_GAUGE, this, ReconMetrics::drift)
                .description("drift_amount of the latest reconciliation run, 0 when there is none")
                .register(registry);
    }

    private double drift() {
        try {
            return repository.latestDrift().orElse(0L);
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
