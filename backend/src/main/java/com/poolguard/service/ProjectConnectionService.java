package com.poolguard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.poolguard.adapter.NewApiAdapter;
import com.poolguard.model.AppSetting;
import com.poolguard.repository.AppSettingRepository;
import com.poolguard.repository.ManagedAccountRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.*;

@Service
public class ProjectConnectionService {
    private static final String SETTING = "connection.new-api";
    private final AppSettingRepository repository;
    private final ManagedAccountRepository accounts;
    private final OperationLock lock;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final Config defaults;
    private final Path keyFile;
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(value="model")
    public record Config(String baseUrl,String encryptedToken,boolean enabled,String endpointType) {}
    public record View(String baseUrl,boolean credentialConfigured,boolean enabled,String endpointType,String source) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(value="model")
    public record Request(String baseUrl,
        @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String token,
        boolean enabled,String endpointType) {
        @Override public String toString() { return "New API connection request (credential redacted)"; }
    }
    private final String defaultToken;
    public ProjectConnectionService(AppSettingRepository repository,ManagedAccountRepository accounts,OperationLock lock,
        AuditService audit,ObjectMapper mapper,PlatformTransactionManager manager,
        @Value("${poolguard.adapters.new-api.base-url:http://127.0.0.1:3000}") String url,
        @Value("${poolguard.adapters.new-api.internal-token:}") String token,
        @Value("${poolguard.adapters.new-api.enabled:true}") boolean enabled,
        @Value("${poolguard.adapters.new-api.endpoint-type:auto}") String endpoint,
        @Value("${poolguard.credentials.key-file:./data/credentials.key}") String keyFile) {
        this.repository=repository;this.accounts=accounts;this.lock=lock;this.audit=audit;this.mapper=mapper;
        this.transactions=new TransactionTemplate(manager);this.defaults=new Config(url,"",enabled,endpoint);
        this.defaultToken=token;this.keyFile=Path.of(keyFile).toAbsolutePath();
    }
    private Config stored() {
        return repository.findById(SETTING).map(row -> {
            try { return mapper.readValue(row.getValue(),Config.class); }
            catch(Exception e) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"接入配置无法读取"); }
        }).orElse(null);
    }
    public View view() {
        Config saved=stored(),c=saved==null?defaults:saved;
        boolean configured=saved==null?!defaultToken.isBlank():!c.encryptedToken().isBlank();
        return new View(c.baseUrl(),configured,c.enabled(),c.endpointType(),saved==null?"SERVER":"DATABASE");
    }
    public boolean hasSavedConfiguration() { return repository.existsById(SETTING); }
    public NewApiAdapter adapter() {
        Config saved=stored(),c=saved==null?defaults:saved;
        return new NewApiAdapter(mapper,c.baseUrl(),saved==null?defaultToken:decrypt(c.encryptedToken()),c.enabled(),c.endpointType());
    }
    public com.poolguard.finance.NewApiFinanceClient financeClient(String dedicatedToken, String adminUserId) {
        Config saved = stored(), config = saved == null ? defaults : saved;
        String token = dedicatedToken.isBlank()
            ? (saved == null ? defaultToken : decrypt(saved.encryptedToken())) : dedicatedToken;
        return new com.poolguard.finance.NewApiFinanceClient(mapper, config.baseUrl(), config.enabled() ? token : "", adminUserId);
    }
    private Request validated(Request r) {
        if(r==null || r.baseUrl()==null || r.endpointType()==null) throw new IllegalArgumentException("请补齐接入地址和协议");
        String url=r.baseUrl().strip().replaceAll("/+$","");
        try {
            URI u=URI.create(url);
            if(url.length()>300 || u.getHost()==null || u.getRawUserInfo()!=null || u.getRawQuery()!=null || u.getRawFragment()!=null
                || !Set.of("http","https").contains(u.getScheme()) || u.getPort()>65535 || u.getPort()==0) throw new Exception();
            // Local/private deployments are supported deliberately. Public credentials require TLS.
            String host=u.getHost();
            boolean privateV4=host.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+") && Arrays.stream(host.split("\\.")).allMatch(p -> Integer.parseInt(p)<=255) && (host.startsWith("10.")||host.startsWith("192.168.")||host.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*"));
            boolean local=host.equals("localhost")||host.equals("127.0.0.1")||host.equals("[::1]")||privateV4;
            if(u.getScheme().equals("http") && !local) throw new IllegalArgumentException("公网接入地址请使用 HTTPS");
        } catch(IllegalArgumentException e) { throw new IllegalArgumentException("地址必须是有效的 HTTPS 地址或本机/内网 HTTP 地址，不可包含账号、查询参数或片段"); }
        catch(Exception e) { throw new IllegalArgumentException("接入地址格式无效"); }
        String token=r.token()==null?"":r.token().strip();
        if(token.length()>256 || token.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c))) throw new IllegalArgumentException("令牌格式无效（最多 256 字符）");
        if(!Set.of("auto","openai","openai-response").contains(r.endpointType())) throw new IllegalArgumentException("协议无效");
        return new Request(url,token,r.enabled(),r.endpointType());
    }
    private String resolveToken(Request r,Config saved) {
        if(!r.token().isEmpty()) return r.token();
        Config current=saved==null?defaults:saved;
        if(!r.baseUrl().equals(current.baseUrl().replaceAll("/+$",""))) throw new IllegalArgumentException("更换地址时必须重新输入令牌");
        return saved==null?defaultToken:decrypt(saved.encryptedToken());
    }
    public Map<String,Object> test(Request request) {
        Request r=validated(request);
        String token=resolveToken(r,stored());
        if(token.isBlank()) throw new IllegalArgumentException("请填写管理员个人访问令牌");
        new NewApiAdapter(mapper,r.baseUrl(),token,true,r.endpointType()).checkConnection();
        return Map.of("success",true,"message","连接成功，渠道读取和管控权限验证通过；未调用模型");
    }
    public View save(Request request) {
        Request r=validated(request);
        try(var batch=lock.acquireBatch();var global=lock.acquire()) {
                var managed=accounts.findByProjectCode("new-api");
                Config saved=stored(),current=saved==null?defaults:saved;
                if(!managed.isEmpty()&&!r.baseUrl().equals(current.baseUrl().replaceAll("/+$","")))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"已有同步渠道，不支持直接更换站点地址，请先处理原站点管控记录");
                if(!r.enabled()&&managed.stream().anyMatch(a->Boolean.TRUE.equals(a.getDisabledByGuard())))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"仍有自动隔离渠道，请先恢复或处理后再停用接入");
                String token=resolveToken(r,saved);
                if(r.enabled()&&token.isBlank()) throw new IllegalArgumentException("启用接入前请填写管理员个人访问令牌");
                Config next=new Config(r.baseUrl(),token.isEmpty()?"":encrypt(token),r.enabled(),r.endpointType());
                final String json;
                try {json=mapper.writeValueAsString(next);} catch(Exception e){throw new IllegalStateException("接入配置编码失败");}
                if(json.length()>1000) throw new IllegalArgumentException("接入配置过长，请缩短地址");
                transactions.executeWithoutResult(status->{
                    repository.save(new AppSetting(SETTING,json,OffsetDateTime.now()));
                    audit.record("UPDATE_PROJECT_CONNECTION","new-api","更新接入配置，enabled="+r.enabled());
                });
                return view();
        }
    }
    private synchronized byte[] key(boolean create) throws Exception {
        if(!Files.exists(keyFile)) {
            if(!create) throw new IllegalStateException();
            Files.createDirectories(keyFile.getParent());
            byte[] fresh=new byte[32];new SecureRandom().nextBytes(fresh);
            try {
                if(keyFile.getFileSystem().supportedFileAttributeViews().contains("posix"))
                    Files.createFile(keyFile,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                else Files.createFile(keyFile);
                Files.write(keyFile,fresh,StandardOpenOption.WRITE);
            } catch(FileAlreadyExistsException ignored) { }
        }
        byte[] key=Files.readAllBytes(keyFile);
        if(key.length!=32) throw new IllegalStateException();
        return key;
    }
    private String encrypt(String plaintext) {
        try {
            byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key(true),"AES"),new GCMParameterSpec(128,nonce));
            cipher.updateAAD(SETTING.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted=cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return "v1:"+Base64.getEncoder().encodeToString(nonce)+":"+Base64.getEncoder().encodeToString(encrypted);
        } catch(Exception e) {throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"无法加密凭据，请检查服务器密钥文件权限");}
    }
    private String decrypt(String encrypted) {
        if(encrypted.isEmpty()) return "";
        try {
            String[] parts=encrypted.split(":");if(parts.length!=3||!parts[0].equals("v1")) throw new IllegalStateException();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key(false),"AES"),new GCMParameterSpec(128,Base64.getDecoder().decode(parts[1])));
            cipher.updateAAD(SETTING.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(Base64.getDecoder().decode(parts[2])),StandardCharsets.UTF_8);
        } catch(Exception e) {throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"无法解密凭据，请恢复原服务器密钥文件");}
    }
}
