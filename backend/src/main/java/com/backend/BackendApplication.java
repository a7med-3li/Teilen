package com.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class BackendApplication {
	
	public static void main(String[] args) {
		if (isDesktopMode(args) && hasDisplay()) {
			System.setProperty("java.awt.headless", "false");
		}
		SpringApplication.run(BackendApplication.class, args);
	}

	private static boolean isDesktopMode(String[] args) {
		String profileEnv = System.getenv("SPRING_PROFILES_ACTIVE");
		String modeEnv = System.getenv("TEILEN_MODE");
		if ("desktop".equalsIgnoreCase(profileEnv) || "desktop".equalsIgnoreCase(modeEnv)) {
			return true;
		}
		for (String arg : args) {
			if (arg.contains("spring.profiles.active=desktop") || arg.contains("teilen.mode=desktop")) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasDisplay() {
		String os = System.getProperty("os.name", "").toLowerCase();
		if (os.contains("win") || os.contains("mac")) {
			return true;
		}
		// On Linux / Unix check if an active X11 or Wayland display server is available
		return System.getenv("DISPLAY") != null || System.getenv("WAYLAND_DISPLAY") != null;
	}
	
}
