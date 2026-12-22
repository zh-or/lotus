package or.lotus.core.common;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * AES-GCM 加解密工具类。
 * <p>
 * 密文格式为: IV(12字节) || ciphertext || authTag(16字节), Base64 方法返回该格式的标准 Base64 编码。
 * 同一个密钥下使用随机 96 位 IV, 建议消息量接近 2^32 次时轮换密钥。
 */
public final class Aes {
    private final SecretKey secretKey;
    // 密钥长度：256位
    private static final int AES_KEY_SIZE = 256;
    // GCM 推荐的 IV 长度：12字节 (96位)
    private static final int GCM_IV_LENGTH = 12;
    // GCM 认证标签长度：128位
    private static final int GCM_TAG_LENGTH = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG_LENGTH / 8;

    private static final ThreadLocal<SecureRandom> SECURE_RANDOM = ThreadLocal.withInitial(SecureRandom::new);

    private static final ThreadLocal<Cipher> CIPHER_CACHE = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (Exception e) {
            throw new IllegalStateException("AES/GCM/NoPadding is not available", e);
        }
    });

    /** 使用随机生成的 256 位密钥创建实例, 可通过 {@link #secretKeyToBase64()} 导出密钥 */
    public Aes() {
        try {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");
            keyGen.init(AES_KEY_SIZE);
            this.secretKey = keyGen.generateKey();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("AES algorithm is not available", e);
        }
    }

    /**
     * @param secretKey Base64 编码的密钥, 应为 {@link #secretKeyToBase64()} 的返回值, 不可为 null 或空
     */
    public Aes(String secretKey) {
        this(decodeKey(secretKey));
    }

    /**
     * @param secretKey 原始密钥字节, 长度必须为 16/24/32 字节(AES-128/192/256), 不可为 null 或空
     */
    public Aes(byte[] secretKey) {
        if(secretKey == null || secretKey.length == 0) {
            throw new IllegalArgumentException("secretKey must not be null or empty");
        }
        if(secretKey.length != 16 && secretKey.length != 24 && secretKey.length != 32) {
            throw new IllegalArgumentException("Invalid AES key length: " + secretKey.length + " bytes, expected 16, 24 or 32");
        }
        this.secretKey = new SecretKeySpec(secretKey, 0, secretKey.length, "AES");
    }

    private static byte[] decodeKey(String secretKey) {
        if(secretKey == null || secretKey.trim().isEmpty()) {
            throw new IllegalArgumentException("secretKey must not be null or empty");
        }
        try {
            return Base64.base64ToByteArray(secretKey.trim());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("secretKey is not valid Base64", e);
        }
    }

    /** 把当前SecretKey转换为base64并返回 */
    public String secretKeyToBase64() {
        return Base64.byteArrayToBase64(secretKeyBytes());
    }

    public byte[] secretKeyBytes() {
        return this.secretKey.getEncoded();
    }

    /** 加密 */
    public byte[] encrypt(byte[] data) {
        if(data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        try {
            Cipher cipher = CIPHER_CACHE.get();
            byte[] iv = new byte[GCM_IV_LENGTH];
            SECURE_RANDOM.get().nextBytes(iv);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, parameterSpec);
            byte[] cipherText = cipher.doFinal(data);
            byte[] encryptedData = new byte[GCM_IV_LENGTH + cipherText.length];
            System.arraycopy(iv, 0, encryptedData, 0, GCM_IV_LENGTH);
            System.arraycopy(cipherText, 0, encryptedData, GCM_IV_LENGTH, cipherText.length);
            return encryptedData;
        } catch (GeneralSecurityException e) {
            throw new AesException("AES encrypt failed", e);
        }
    }

    /** 解密 */
    public byte[] decrypt(byte[] data) {
        if(data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if(data.length < GCM_IV_LENGTH + GCM_TAG_BYTES) {
            throw new IllegalArgumentException("Invalid encrypted data length: " + data.length);
        }
        try {
            Cipher cipher = CIPHER_CACHE.get();
            byte[] iv = new byte[GCM_IV_LENGTH];
            byte[] cipherText = new byte[data.length - GCM_IV_LENGTH];
            System.arraycopy(data, 0, iv, 0, GCM_IV_LENGTH);
            System.arraycopy(data, GCM_IV_LENGTH, cipherText, 0, cipherText.length);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, parameterSpec);
            return cipher.doFinal(cipherText);
        } catch (BadPaddingException e) {
            throw new AesException("AES decrypt failed: invalid key or corrupted data", e);
        } catch (GeneralSecurityException e) {
            throw new AesException("AES decrypt failed", e);
        }
    }

    /** 加密并把加密结果转换为base64返回 */
    public String encryptByBase64(byte[] data) {
        return Base64.byteArrayToBase64(encrypt(data));
    }

    /** 加密并把加密结果转换为base64返回 */
    public String encryptByBase64(String data) {
        if(data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        return Base64.byteArrayToBase64(encrypt(data.getBytes(StandardCharsets.UTF_8)));
    }

    /** 从base64解密并把返回值转换为String */
    public String decryptByBase64ToString(String data) {
        return new String(decryptByBase64(data), StandardCharsets.UTF_8);
    }

    /** 从base64解密 */
    public byte[] decryptByBase64(String data) {
        if(data == null || data.trim().isEmpty()) {
            throw new IllegalArgumentException("data must not be null or empty");
        }
        byte[] res;
        try {
            res = Base64.base64ToByteArray(data.trim());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("data is not valid Base64", e);
        }
        return decrypt(res);
    }

    /** AES 加解密失败时抛出的运行时异常 */
    public static class AesException extends RuntimeException {
        public AesException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
