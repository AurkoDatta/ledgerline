package ledgerline.consumer;

import static ledgerline.consumer.ConsumerTestSupport.activityRows;
import static ledgerline.consumer.ConsumerTestSupport.awaitTrue;
import static ledgerline.consumer.ConsumerTestSupport.eventCount;
import static ledgerline.consumer.ConsumerTestSupport.inboxRows;
import static ledgerline.consumer.ConsumerTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import ledgerline.consumer.ConsumerTestSupport.Event;
import ledgerline.support.ApiClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/** With skip-inbox on, a redelivered event is applied again: the defect I6 must catch. */
@ActiveProfiles({"consumer", "mutation"})
@TestPropertySource(properties = "ledgerline.mutation.skip-inbox=true")
class SkipInboxMutationIT extends ConsumerIntegrationTest {

    @LocalServerPort
    int port;

    @Test
    void aRedeliveredEventIsAppliedTwiceAndNothingGoesToTheInbox() {
        Event event = Event.random(10);

        send(event);
        awaitTrue("first effect", () -> activityRows(event.eventId()) == 2);
        send(event);
        awaitTrue("second effect", () -> activityRows(event.eventId()) == 4);

        assertThat(inboxRows(event.eventId())).isZero();
        assertThat(eventCount(event.credit())).isEqualTo(2);
    }

    @Test
    void theSwitchIsShownAtActuatorInfo() {
        assertThat(new ApiClient(port).get("/actuator/info").body()).contains("\"mutations\":[\"skip-inbox\"]");
    }
}
