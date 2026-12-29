package com.harness.llm.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 数据库 API Key 加解密工具（AES-256-GCM）。
 *
 * 为什么要加密落库而不是明文或 Hash？
 * - 不能用 bcrypt/SHA Hash：调用上游大模型时必须还原出明文 Key；
 * - 用 AES-256-GCM 可逆加密 + 外部主密钥（LLM_MASTER_KEY）：
 *   即使整份数据库备份泄露，没有主密钥也无法还原任何 API Key。
 * - 每次加密生成随机 12 字节 IV，保证同一 Key 每次加密密文不同。
 */
@Component
public class ApiKeyCrypto {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyCrypto.class);
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_LENGTH_BYTES = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final SecretKeySpec keySpec;
    private final SecureRandom secureRandom = new SecureRandom();

    public ApiKeyCrypto(@Value("${LLM_MASTER_KEY:}") String masterKey) {
        String effectiveSeed = masterKey;
        if (effectiveSeed == null || effectiveSeed.isBlank()) {
            log.warn("[LLM] 未配置环境变量 LLM_MASTER_KEY，当前使用本地开发默认派生密钥；生产环境请务必显式设置 LLM_MASTER_KEY。");
            effectiveSeed = "geoai-local-dev-only-master-key";
        }
        this.keySpec = deriveAes256Key(effectiveSeed);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.trim().getBytes(StandardCharsets.UTF_8));

            ByteBuffer buffer = ByteBuffer.allocate(iv.length + cipherBytes.length);
            buffer.put(iv);
            buffer.put(cipherBytes);
            return Base64.getEncoder().encodeToString(buffer.array());
        } catch (Exception ex) {
            throw new IllegalStateException("API Key 加密失败", ex);
        }
    }

    public String decrypt(String encryptedBase64) {
        if (encryptedBase64 == null || encryptedBase64.isBlank()) {
            return null;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(encryptedBase64);
            ByteBuffer buffer = ByteBuffer.wrap(combined);
            byte[] iv = new byte[IV_LENGTH_BYTES];
            buffer.get(iv);
            byte[] cipherBytes = new byte[buffer.remaining()];
            buffer.get(cipherBytes);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] plainBytes = cipher.doFinal(cipherBytes);
            return new String(plainBytes, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.error("[LLM] API Key 解密失败（请检查 LLM_MASTER_KEY 是否变更）: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * 生成前端安全展示用的脱敏尾号（例如 sk-****a9f2），绝不返回完整 Key。
     */
    public String mask(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        String s = plaintext.trim();
        if (s.length() <= 8) {
            return "****";
        }
        int prefixLen = s.startsWith("sk-") || s.startsWith("pk-") ? 3 : 2;
        return s.substring(0, prefixLen) + "****" + s.substring(s.length() - 4);
    }

    private static SecretKeySpec deriveAes256Key(String seed) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = sha256.digest(seed.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, "AES");
        } catch (Exception ex) {
            throw new IllegalStateException("初始化 AES-256 密钥失败", ex);
        }
    }
}
