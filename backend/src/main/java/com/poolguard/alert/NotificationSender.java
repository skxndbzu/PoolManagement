package com.poolguard.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.InternetAddress;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@Component
public class NotificationSender {
    private final NotificationProperties properties;
    private final ObjectMapper mapper;
    private final SmtpConfigService smtpConfig;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    public NotificationSender(NotificationProperties properties, ObjectMapper mapper,SmtpConfigService smtpConfig) {
        this.properties = properties; this.mapper = mapper;this.smtpConfig=smtpConfig;
    }
    public boolean emailReady() {
        return emailReady(smtpConfig.effective());
    }
    private boolean emailReady(NotificationProperties.Smtp s) {
        try { if(addresses(from(s)).size()!=1) return false; } catch(IllegalArgumentException e) { return false; }
        return s.isEnabled() && !s.getHost().isBlank() && s.getPort()>0 && s.getPort()<=65535
            && !from(s).isBlank() && Set.of("SSL","STARTTLS","NONE").contains(s.getSecurity())
            && (s.getUsername().isBlank() == s.getPassword().isBlank())
            && !(s.getSecurity().equals("NONE") && !s.getUsername().isBlank());
    }
    public boolean webhookReady() {
        if (!properties.getWebhook().isEnabled()) return false;
        try {
            var u = URI.create(properties.getWebhook().getUrl());
            return Set.of("http","https").contains(u.getScheme()) && u.getHost()!=null && u.getUserInfo()==null && u.getFragment()==null;
        } catch (RuntimeException e) { return false; }
    }
    public SmtpConfigService.View smtpView() { return smtpConfig.view(); }
    private String from(NotificationProperties.Smtp s) {
        return s.getFrom().isBlank() ? s.getUsername() : s.getFrom();
    }
    public static List<String> addresses(String input) {
        if (input == null || input.isBlank()) return List.of();
        var list = new LinkedHashSet<String>();
        for (String raw : input.split("[;,\\n]+")) {
            String value = raw.strip();
            if (value.isEmpty()) continue;
            try {
                var address = new InternetAddress(value, true); address.validate();
                if (value.indexOf('\r')>=0 || address.getPersonal()!=null || !address.getAddress().equals(value)
                        || !value.contains("@") || value.length()>320) throw new IllegalArgumentException();
            } catch (Exception e) { throw new IllegalArgumentException("请填写有效邮箱地址，以分号或换行分隔"); }
            list.add(value);
        }
        if (list.size()>20) throw new IllegalArgumentException("最多配置 20 个收件人");
        return List.copyOf(list);
    }
    public void send(AlertModels.Delivery task) throws Exception {
        if ("EMAIL".equals(task.getChannel())) {
            var s=smtpConfig.effective();
            if (!emailReady(s)) throw new IllegalStateException("SMTP 尚未完整配置");
            var sender = new JavaMailSenderImpl();
            sender.setHost(s.getHost()); sender.setPort(s.getPort()); sender.setDefaultEncoding("UTF-8");
            if (!s.getUsername().isBlank()) { sender.setUsername(s.getUsername()); sender.setPassword(s.getPassword()); }
            var p = sender.getJavaMailProperties();
            p.setProperty("mail.smtp.auth", String.valueOf(!s.getUsername().isBlank()));
            p.setProperty("mail.smtp.ssl.enable", String.valueOf(s.getSecurity().equals("SSL")));
            p.setProperty("mail.smtp.starttls.enable", String.valueOf(s.getSecurity().equals("STARTTLS")));
            p.setProperty("mail.smtp.starttls.required", String.valueOf(s.getSecurity().equals("STARTTLS")));
            p.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            p.setProperty("mail.smtp.connectiontimeout", "5000"); p.setProperty("mail.smtp.timeout", "15000");
            p.setProperty("mail.smtp.writetimeout", "15000");
            p.setProperty("mail.smtp.auth.mechanisms", s.isForceLogin() ? "LOGIN" : "PLAIN LOGIN NTLM");
            var message = sender.createMimeMessage();
            var helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(addresses(from(s)).get(0), "PoolGuard");
            helper.setTo(addresses(task.getRecipient()).get(0));
            helper.setSubject(task.getSubject().replace('\r',' ').replace('\n',' ')); helper.setText(task.getBody(), false);
            message.saveChanges();
            // Stable identity across retries; SMTP still provides at-least-once delivery.
            message.setHeader("Message-ID", "<"+task.getId()+"@poolguard.local>");
            sender.send(message);
        } else if ("WEBHOOK".equals(task.getChannel())) {
            if (!webhookReady()) throw new IllegalStateException("Webhook 尚未完整配置");
            var w=properties.getWebhook();
            var request=HttpRequest.newBuilder(URI.create(w.getUrl())).timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").header("Idempotency-Key",task.getId().toString());
            if (!w.getToken().isBlank()) request.header("Authorization","Bearer "+w.getToken());
            var payload=Map.of("id",task.getId().toString(),"title",task.getSubject(),"text",task.getBody(),
                "createdAt",task.getCreatedAt().toString());
            var response=http.send(request.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload))).build(),
                HttpResponse.BodyHandlers.discarding());
            if (response.statusCode()<200 || response.statusCode()>=300) throw new IllegalStateException("Webhook HTTP "+response.statusCode());
        } else throw new IllegalArgumentException("未知通知方式");
    }
}
