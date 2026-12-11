package com.tradepilot.dev;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class DevToolsAvailabilityTests {

    @Test
    void productionProfileOverridesEnabledFlagAndDevelopmentProfile() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("production", "dev");

        DevToolsAvailability availability = availability(environment, true);

        assertThat(availability.enabled()).isFalse();
    }

    @Test
    void productionAliasOverridesEnabledFlagAndDevelopmentProfile() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod", "dev");

        DevToolsAvailability availability = availability(environment, true);

        assertThat(availability.enabled()).isFalse();
    }

    @Test
    void isolatedDevelopmentProfileRemainsAvailable() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        assertThat(availability(environment, false).enabled()).isTrue();
    }

    @Test
    void missingFlagInNonDevelopmentProfileRemainsDisabled() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("local");

        assertThat(availability(environment, false).enabled()).isFalse();
    }

    private DevToolsAvailability availability(MockEnvironment environment, boolean enabledFlag) {
        DevToolsAvailability availability = new DevToolsAvailability(environment);
        ReflectionTestUtils.setField(availability, "devToolsEnabled", enabledFlag);
        return availability;
    }
}
