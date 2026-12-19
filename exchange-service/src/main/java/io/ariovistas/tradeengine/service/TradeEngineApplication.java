package io.ariovistas.tradeengine.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;
import java.util.Map;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
public class TradeEngineApplication {

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(TradeEngineApplication.class);
        app.addListeners((ApplicationEnvironmentPreparedEvent e) -> absoluteDataDir(e.getEnvironment()));
        app.run(args);
    }

    /** H2 refuses implicitly relative file paths, so a data dir like "target/demo-data" is made absolute first. */
    static void absoluteDataDir(ConfigurableEnvironment env) {
        String dir = env.getProperty("tradeengine.data-dir");
        if (dir == null || dir.isBlank()) return;
        String abs = Path.of(dir).toAbsolutePath().normalize().toString();
        env.getPropertySources().addFirst(new MapPropertySource("tradeengine-absolute-data-dir",
                Map.of("tradeengine.data-dir", abs)));
    }
}
