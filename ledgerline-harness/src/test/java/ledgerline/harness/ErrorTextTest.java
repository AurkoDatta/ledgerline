package ledgerline.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class ErrorTextTest {

    @Test
    void aMessageIsPrintedAsItIsOrWithItsClass() {
        TimeoutException error = new TimeoutException("no node");

        assertThat(ErrorText.message(error)).isEqualTo("no node");
        assertThat(ErrorText.withClass(error)).isEqualTo("TimeoutException: no node");
    }

    @Test
    void anExceptionWithoutAMessageIsNamedByItsClassAlone() {
        TimeoutException error = new TimeoutException();

        assertThat(ErrorText.message(error)).isEqualTo("TimeoutException");
        assertThat(ErrorText.withClass(error)).isEqualTo("TimeoutException");
    }
}
