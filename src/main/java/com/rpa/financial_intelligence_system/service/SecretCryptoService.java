package com.rpa.financial_intelligence_system.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * 密钥加密服务：使用 AES-256-GCM 对 API Key 等敏感配置进行加密存储。
 */
@Service
public class SecretCryptoService {

    private static final Logger log = LoggerFactory.getLogger(SecretCryptoService.class);

    /** GCM 认证标签长度（比特）。 */
    private static final int GCM_TAG_BITS = 128;
    /** GCM 初始向量长度（字节）。 */
    private static final int IV_LENGTH = 12;

    private static SecretKeySpec key = null;
    private static final SecureRandom random = new SecureRandom();

    public SecretCryptoService(@Value("${app.jwt-secret}") String masterSecret) {
        try {
            // 将主密钥做 SHA-256 派生，得到固定 256 位 AES 密钥
            key = new SecretKeySpec(
                    MessageDigest.getInstance("SHA-256").digest(masterSecret.getBytes(StandardCharsets.UTF_8)),
                    "AES");
        } catch (Exception e) {
            log.error("无法初始化密钥加密组件: {}", e.getMessage(), e);
            throw new IllegalStateException("无法初始化密钥加密组件", e);
        }
    }

    /**
     * 加密明文，输出格式为 Base64(IV + 密文)。
     */
    public static String encrypt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] encrypted = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] result = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, result, 0, iv.length);
            System.arraycopy(encrypted, 0, result, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(result);
        } catch (Exception e) {
            log.error("API Key 加密失败: {}", e.getMessage(), e);
            throw new IllegalStateException("API Key 加密失败", e);
        }
    }

    /**
     * 解密 Base64(IV + 密文)，空值返回空字符串。
     */
    public String decrypt(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        try {
            byte[] all = Base64.getDecoder().decode(value);
            byte[] iv = Arrays.copyOfRange(all, 0, IV_LENGTH);
            byte[] encrypted = Arrays.copyOfRange(all, IV_LENGTH, all.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(c.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("API Key 解密失败，请确认 JWT_SECRET 未被修改: {}", e.getMessage(), e);
            throw new IllegalStateException("API Key 解密失败，请确认 JWT_SECRET 未被修改", e);
        }
    }

    public static void main(String[] args) {
        try {
            var masterSecret = "change-this-very-long-secret-before-production-2026";
            // 将主密钥做 SHA-256 派生，得到固定 256 位 AES 密钥
            key = new SecretKeySpec(
                    MessageDigest.getInstance("SHA-256").digest(masterSecret.getBytes(StandardCharsets.UTF_8)),
                    "AES");
        } catch (Exception e) {
            log.error("无法初始化密钥加密组件: {}", e.getMessage(), e);
            throw new IllegalStateException("无法初始化密钥加密组件", e);
        }
        System.err.println(encrypt("sk-2a7f7ee189f34f7bbfff9cde701b375b"));

    }

}
