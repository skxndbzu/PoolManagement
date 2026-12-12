package com.poolguard.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

@Component
public class SmtpCredentialCipher {
    private static final String SETTING = "notification.smtp";
    private final Path keyFile;
    public SmtpCredentialCipher(@Value("${poolguard.credentials.smtp-key-file:./data/smtp.key}") String path) {
        this.keyFile=Path.of(path).toAbsolutePath();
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
    public String encrypt(String plaintext) {
        return encryptFor(SETTING, plaintext);
    }
    public String encryptFor(String purpose, String plaintext) {
        try {
            byte[] nonce=new byte[12];new SecureRandom().nextBytes(nonce);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key(true),"AES"),new GCMParameterSpec(128,nonce));
            cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted=cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return "v1:"+Base64.getEncoder().encodeToString(nonce)+":"+Base64.getEncoder().encodeToString(encrypted);
        } catch(Exception e) {throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"无法加密凭据，请检查服务器密钥文件权限");}
    }
    public String decrypt(String encrypted) {
        return decryptFor(SETTING, encrypted);
    }
    public String decryptFor(String purpose, String encrypted) {
        if(encrypted.isEmpty()) return "";
        try {
            String[] parts=encrypted.split(":");if(parts.length!=3||!parts[0].equals("v1")) throw new IllegalStateException();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key(false),"AES"),new GCMParameterSpec(128,Base64.getDecoder().decode(parts[1])));
            cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(Base64.getDecoder().decode(parts[2])),StandardCharsets.UTF_8);
        } catch(Exception e) {throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"无法解密凭据，请恢复原服务器密钥文件");}
    }
}
