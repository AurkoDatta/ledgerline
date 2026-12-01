package ledgerline.consumer;

import static ledgerline.consumer.ConsumerTestSupport.activityRows;
import static ledgerline.consumer.ConsumerTestSupport.awaitTrue;
import static ledgerline.consumer.ConsumerTestSupport.inboxRows;
import static ledgerline.consumer.ConsumerTestSupport.net;
import static ledgerline.consumer.ConsumerTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;

import ledgerline.consumer.ConsumerTestSupport.Event;
import ledgerline.support.LedgerlinePostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

/**
 * A batch that takes longer than max.poll.interval.ms: the database commit succeeds, the member has
 * been dropped from the group meanwhile, so commitSync fails. The loop must carry on, and the
 * redelivered records must be no-ops.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "ledgerline.consumer.max-poll-interval-ms=3000")
class ConsumerRebalanceIT extends ConsumerIntegrationTest {

    @Test
    void aFailedOffsetCommitAfterARebalanceDoesNotStopTheLoopOrDoubleTheEffect(CapturedOutput output)
            throws Exception {
        Event warmUp = Event.random(1);
        send(warmUp);
        awaitTrue("consumer running", () -> activityRows(warmUp.eventId()) == 2);
        double duplicatesBefore = duplicatesSkipped();

        Event slow = Event.random(250);
        try (Connection owner = LedgerlinePostgres.connect("ledgerline_owner");
             Statement st = owner.createStatement()) {
            owner.setAutoCommit(false);
            // Held past max.poll.interval.ms (3 s) but under the consumer's 5 s statement_timeout,
            // so the batch commits in the database and then its offset commit fails.
            st.execute("LOCK TABLE downstream.account_totals IN ACCESS EXCLUSIVE MODE");
            send(slow);
            ConsumerTestSupport.pause(Duration.ofMillis(4500));
            owner.commit();
        }

        awaitTrue("offset commit failure logged", () -> output.getOut().contains("Offset commit failed"));
        awaitTrue("redelivery skipped as a duplicate", () -> duplicatesSkipped() > duplicatesBefore);
        assertThat(activityRows(slow.eventId())).isEqualTo(2);
        assertThat(inboxRows(slow.eventId())).isEqualTo(1);
        assertThat(net(slow.credit())).isEqualTo(250);

        Event later = Event.random(3);
        send(later);
        awaitTrue("loop still consuming", () -> activityRows(later.eventId()) == 2);
    }
}
