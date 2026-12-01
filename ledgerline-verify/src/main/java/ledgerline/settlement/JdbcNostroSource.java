package ledgerline.settlement;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

/** Reads the nostro movements for a value date from the ledger. Connect as the read-only checker role. */
public final class JdbcNostroSource implements NostroSource {

    /** The bank's clearing account; the application defines the same constant, the CSV is the contract. */
    public static final String NOSTRO_ACCOUNT_ID = "bank-nostro-USD";

    private static final String MOVEMENTS = """
            SELECT t.id, t.posted_at, e.direction, e.amount, t.currency::text
            FROM ledger.entry e JOIN ledger.transfer t ON t.id = e.transfer_id
            WHERE e.account_id = ? AND t.posted_at >= ? AND t.posted_at < ?
            ORDER BY t.posted_at, t.id""";

    private final DataSource ledger;

    public JdbcNostroSource(DataSource ledger) {
        this.ledger = java.util.Objects.requireNonNull(ledger, "ledger");
    }

    @Override
    public List<NostroMovement> movementsOn(LocalDate valueDate) {
        OffsetDateTime from = valueDate.atStartOfDay().atOffset(ZoneOffset.UTC);
        try (Connection c = ledger.getConnection(); PreparedStatement ps = c.prepareStatement(MOVEMENTS)) {
            ps.setString(1, NOSTRO_ACCOUNT_ID);
            ps.setObject(2, from);
            ps.setObject(3, from.plusDays(1));
            List<NostroMovement> movements = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    movements.add(new NostroMovement(
                            rs.getObject(1, UUID.class),
                            rs.getObject(2, OffsetDateTime.class).toInstant(),
                            Direction.valueOf(rs.getString(3)),
                            rs.getLong(4),
                            rs.getString(5)));
                }
            }
            return movements;
        } catch (SQLException e) {
            throw new IllegalStateException("could not read nostro movements for " + valueDate, e);
        }
    }
}
