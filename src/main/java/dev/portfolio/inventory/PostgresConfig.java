package dev.portfolio.inventory;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("postgres")
class PostgresConfig {
    @Bean
    HikariDataSource postgresDataSource(@Value("${inventory.pg.host:127.0.0.1}") String host,
                                        @Value("${inventory.pg.database:inventory_demo}") String database,
                                        @Value("${inventory.pg.user:inventory_app}") String user,
                                        @Value("${inventory.pg.port}") int port,
                                        @Value("${inventory.pg.password}") String password) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("INVENTORY_DB_PORT must be between 1 and 65535");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Set INVENTORY_DB_PASSWORD for the postgres profile");
        }
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + database);
        pool.setUsername(user);
        pool.addDataSourceProperty("options",
                "-c lock_timeout=3000 -c statement_timeout=5000 -c idle_in_transaction_session_timeout=15000");
        pool.addDataSourceProperty("socketTimeout", "12");
        pool.setPassword(password);
        pool.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        pool.setConnectionTimeout(4000);
        return pool;
    }
}
