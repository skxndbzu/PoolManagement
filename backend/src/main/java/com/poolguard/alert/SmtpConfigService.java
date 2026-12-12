package com.poolguard.alert;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import com.poolguard.service.SmtpCredentialCipher;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.OffsetDateTime;
import java.util.Set;

@Service
public class SmtpConfigService {
    private static final String KEY="notification.smtp";
    private final AppSettingRepository repository;
    private final NotificationProperties defaults;
    private final ObjectMapper mapper;
    private final SmtpCredentialCipher cipher;
    public SmtpConfigService(AppSettingRepository repository,NotificationProperties defaults,ObjectMapper mapper,SmtpCredentialCipher cipher) {
        this.repository=repository;this.defaults=defaults;this.mapper=mapper;this.cipher=cipher;
    }
    public record Saved(boolean enabled,String host,int port,String username,String encryptedPassword,String from,String security,boolean forceLogin) {}
    public record View(boolean enabled,String host,int port,String username,boolean credentialConfigured,String from,String security,boolean forceLogin,String source) {}
    public record Request(boolean enabled,String host,int port,String username,
        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String password,boolean clearPassword,String from,String security,boolean forceLogin) {
        @Override public String toString() { return "SMTP settings (credential redacted)"; }
    }
    private Saved stored() {
        return repository.findById(KEY).map(row -> {
            try { return mapper.readValue(row.getValue(),Saved.class); }
            catch(Exception e) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"SMTP 配置无法读取"); }
        }).orElse(null);
    }
    public NotificationProperties.Smtp effective() {
        var saved=stored();
        if(saved==null) return defaults.getSmtp();
        var s=new NotificationProperties.Smtp();
        s.setEnabled(saved.enabled());s.setHost(saved.host());s.setPort(saved.port());s.setUsername(saved.username());
        s.setPassword(cipher.decrypt(saved.encryptedPassword()));s.setFrom(saved.from());s.setSecurity(saved.security());s.setForceLogin(saved.forceLogin());
        return s;
    }
    public View view() {
        var saved=stored();
        if(saved!=null) return new View(saved.enabled(),saved.host(),saved.port(),saved.username(),!saved.encryptedPassword().isBlank(),saved.from(),saved.security(),saved.forceLogin(),"DATABASE");
        var s=defaults.getSmtp();
        return new View(s.isEnabled(),s.getHost(),s.getPort(),s.getUsername(),!s.getPassword().isBlank(),s.getFrom(),s.getSecurity(),s.isForceLogin(),"SERVER");
    }
    public synchronized View save(Request r) {
        if(r==null) throw new IllegalArgumentException("请填写 SMTP 配置");
        String host=clean(r.host(),253),username=clean(r.username(),320),from=clean(r.from(),320);
        if(!host.isEmpty() && (!host.matches("[A-Za-z0-9.:-]+") || host.contains(".."))) throw new IllegalArgumentException("SMTP 主机请填写主机名或 IP，不含协议和路径");
        if(r.port()<1 || r.port()>65535 || r.security()==null || !Set.of("SSL","STARTTLS","NONE").contains(r.security())) throw new IllegalArgumentException("SMTP 端口或加密方式无效");
        if(!from.isEmpty() && NotificationSender.addresses(from).size()!=1) throw new IllegalArgumentException("请填写一个发件邮箱");
        String password=r.password()==null?"":r.password();
        if(password.length()>256 || password.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("SMTP 密码格式无效或超过 256 字符");
        if(r.clearPassword() && !password.isEmpty()) throw new IllegalArgumentException("清除凭据时请不要同时输入新密码");
        var current=view();
        if(password.isEmpty() && !r.clearPassword()) {
            if(current.credentialConfigured() && (!host.equals(current.host()) || r.port()!=current.port() || !username.equals(current.username()) || !r.security().equals(current.security())))
                throw new IllegalArgumentException("更换主机、端口、用户名或加密方式时，请重新输入密码或选择清除凭据");
            password=effective().getPassword();
        }
        if(r.enabled()) {
            if(host.isBlank() || NotificationSender.addresses(from.isBlank()?username:from).size()!=1) throw new IllegalArgumentException("启用邮件前请填写 SMTP 主机和有效发件邮箱");
            if(username.isBlank()!=password.isBlank()) throw new IllegalArgumentException("SMTP 用户名和密码需同时填写，或同时留空使用无认证中继");
            if(r.security().equals("NONE") && !username.isBlank()) throw new IllegalArgumentException("使用账号密码认证时请选择 SSL/TLS 或 STARTTLS");
        }
        var saved=new Saved(r.enabled(),host,r.port(),username,password.isEmpty()?"":cipher.encrypt(password),from,r.security(),r.forceLogin());
        final String json;
        try { json=mapper.writeValueAsString(saved); } catch(Exception e) { throw new IllegalStateException("SMTP 配置编码失败"); }
        if(json.length()>1000) throw new IllegalArgumentException("SMTP 配置过长，请缩短字段内容");
        repository.save(new AppSetting(KEY,json,OffsetDateTime.now()));
        return view();
    }
    private static String clean(String value,int max) {
        String s=value==null?"":value.strip();
        if(s.length()>max || s.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("SMTP 字段过长或包含控制字符");
        return s;
    }
}
