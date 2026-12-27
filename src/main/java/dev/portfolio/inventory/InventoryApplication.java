package dev.portfolio.inventory;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class InventoryApplication {
    public static void main(String[] args) {
        var context = SpringApplication.run(InventoryApplication.class, args);
        // Demo launcher owns stdin. Closing its pipe requests shutdown on Windows too.
        if (context.getEnvironment().getProperty("inventory.demo.stdin", Boolean.class, false)) {
            try (context) {
                System.in.read();
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Demo input pipe failed", ex);
            }
        }
    }

    @Bean Clock inventoryClock() {
        return Clock.systemUTC();
    }
}
