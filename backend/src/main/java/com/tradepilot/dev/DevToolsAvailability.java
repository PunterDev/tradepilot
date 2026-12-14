package com.tradepilot.dev;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
public class DevToolsAvailability {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DevToolsAvailability.class);
    private final Environment environment;
    @Value("${app.dev-tools-enabled:false}")
    private boolean devToolsEnabled;

    public boolean enabled() {
        if (environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            return false;
        }
        return devToolsEnabled || environment.acceptsProfiles(Profiles.of("dev"));
    }

    @PostConstruct
    void logMode() {
        log.info("DEV TOOLS ENABLED: {}", enabled());
    }

    @java.lang.SuppressWarnings("all")
    public DevToolsAvailability(final Environment environment) {
        this.environment = environment;
    }
}
