package ledgerline.config;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The connection pool opens lazily, so a wrong password for the running role would otherwise only
 * show up on the first request. One query once all beans exist, before the web server starts
 * accepting connections, makes the app refuse to start instead. Only the api role: the relay and
 * consumer treat an unreachable database as transient and back off.
 */
@Component
@Profile("api")
class DatabaseStartupCheck implements SmartInitializingSingleton {

    private final JdbcClient jdbc;

    DatabaseStartupCheck(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void afterSingletonsInstantiated() {
        jdbc.sql("SELECT 1").query(Integer.class).single();
    }
}
