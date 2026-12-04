package com.traceability;

import com.traceability.admin.AdminCli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

@SpringBootApplication
public class TraceabilityApplication {
    public static void main(String[] args) {
        // Super admin A1b: `java -jar app.jar admin <command>` runs the admin user CLI — no Spring context, no web
        // server, no JobRunr, one JDBC connection as traced_admin (AdminCli).
        if (args.length > 0 && args[0].equals("admin")) {
            AdminCli.main(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        SpringApplication.run(TraceabilityApplication.class, args);
    }
}
