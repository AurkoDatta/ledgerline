package ledgerline.recon;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("api")
class ReconService {

    private final ReconRepository repository;

    ReconService(ReconRepository repository) {
        this.repository = repository;
    }

    /** Parses, matches and stores one run, its breaks in the same transaction. */
    @Transactional
    ReconRun run(LocalDate valueDate, byte[] file) {
        Instant startedAt = Instant.now();
        List<BankRow> rows = SettlementCsv.parse(new String(file, StandardCharsets.UTF_8));
        List<UUID> named = rows.stream().map(BankRow::transferRef).toList();
        ReconReport report = Reconciler.reconcile(rows, repository.ledgerSide(valueDate, named));
        return repository.save(valueDate, sha256(file), startedAt, report);
    }

    @Transactional(readOnly = true)
    Optional<ReconRun> find(UUID runId) {
        return repository.find(runId);
    }

    private static byte[] sha256(byte[] file) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(file);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
