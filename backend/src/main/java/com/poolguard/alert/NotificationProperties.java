package com.poolguard.alert;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component @ConfigurationProperties(prefix="poolguard.notifications")
@Getter @Setter
public class NotificationProperties {
    private boolean workerEnabled = true;
    private String publicUrl = "";
    private Smtp smtp = new Smtp();
    private Webhook webhook = new Webhook();
    @Getter @Setter public static class Smtp {
        private boolean enabled;
        private String host = "";
        private int port = 587;
        private String username = "";
        private String password = "";
        private String from = "";
        private String security = "STARTTLS";
        private boolean forceLogin;
    }
    @Getter @Setter public static class Webhook {
        private boolean enabled;
        private String url = "";
        private String token = "";
    }
}
