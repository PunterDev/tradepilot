package com.tradepilot;

import com.tradepilot.billing.SettlementRecoveryMain;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Arrays;

@EnableAsync
@EnableScheduling
@SpringBootApplication
public class TradePilotApplication {
    public static void main(String[] args) {
        boolean recoveryFlag = Arrays.asList(args).contains(SettlementRecoveryMain.ACTIVATE);
        if (recoveryFlag || "true".equals(System.getenv("TRADEPILOT_RECOVERY_ENABLED"))) {
            if (!recoveryFlag || args.length != 1) {
                throw new IllegalArgumentException("Recovery requires exactly one activation argument");
            }
            SettlementRecoveryMain.run(System.getenv());
            return;
        }
        SpringApplication.run(TradePilotApplication.class, args);
    }
}
