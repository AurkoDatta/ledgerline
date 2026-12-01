package ledgerline.config;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The connection pool opens lazily, so a wrong password for the running role would otherwise only
 * show up on the first request. One query at startup makes the app refuse to start instead.
 */
@Component
class DatabaseStartupCheck implements ApplicationRunner {

    private final JdbcClient jdbc;

    DatabaseStartupCheck(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        jdbc.sql("SELECT 1").query(Integer.class).single();
    }
}
