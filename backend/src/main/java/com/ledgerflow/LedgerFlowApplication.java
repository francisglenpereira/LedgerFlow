package com.ledgerflow;

import com.ledgerflow.common.Migrator;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class LedgerFlowApplication {
    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--migrate")) {
            Migrator.migrate(System.getenv("LEDGERFLOW_DB_URL"), System.getenv("LEDGERFLOW_DB_USER"),
                    System.getenv("LEDGERFLOW_DB_PASSWORD"), System.getenv("LEDGERFLOW_APP_DB_PASSWORD"));
            return;
        }
        SpringApplication.run(LedgerFlowApplication.class, args);
    }
}
