package com.example.busbooking;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;

// API identity is loaded by our JWT filter; do not create Boot's fallback user/password.
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class BusBookingApplication {

	public static void main(String[] args) {
		ConfigurableApplicationContext context = SpringApplication.run(BusBookingApplication.class, args);
		if (context.getEnvironment().getProperty("app.migrate.exit-after-startup", Boolean.class, false)) {
			int exitCode = SpringApplication.exit(context, () -> 0);
			System.exit(exitCode);
		}
	}

}
