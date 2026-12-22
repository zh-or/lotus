package or.lotus.core.common;

import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.Charset;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

public class Aes {
    private SecretKey secretKey;
    // 密钥长度：256位
    private static final int AES_KEY_SIZE = 256;
    // GCM 推荐的 IV 长度：12字节 (96位)
    private static final int GCM_IV_LENGTH = 12;
    // GCM 认证标签长度：128位
    private static final int GCM_TAG_LENGTH = 128;
    private static Charset charset = Charset.forName("utf-8");

    private static final ThreadLocal<Cipher> ENCRYPT_CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    });

    /**
     * @param secretKey 如果为空则创建全新的 SecretKey, 传入的secretKey应为 secretKeyToBase64() 的返回值
     * */
    public Aes(String secretKey) throws NoSuchAlgorithmException {
        this(Base64.base64ToByteArray(secretKey));
    }
    
    /**
     * @param secretKey 如果为空则创建全新的 SecretKey, 传入的secretKey应为 secretKeyBytes() 的返回值
     * */
    public Aes(byte[] secretKey) throws NoSuchAlgorithmException {
        if(secretKey == null) {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");
            keyGen.init(AES_KEY_SIZE);
            this.secretKey = keyGen.generateKey();
        } else {
            this.secretKey =  new SecretKeySpec(secretKey, 0, secretKey.length, "AES");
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
    public byte[] encrypt(byte[] data) throws IllegalBlockSizeException, BadPaddingException, InvalidAlgorithmParameterException, InvalidKeyException {
        Cipher cipher = ENCRYPT_CIPHER.get();
        byte[] iv = new byte[GCM_IV_LENGTH];
        SecureRandom secureRandom = new SecureRandom();
        secureRandom.nextBytes(iv);
        GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, parameterSpec);
        byte[] cipherText = cipher.doFinal(data);
        byte[] encryptedData = new byte[GCM_IV_LENGTH + cipherText.length];
        System.arraycopy(iv, 0, encryptedData, 0, GCM_IV_LENGTH);
        System.arraycopy(cipherText, 0, encryptedData, GCM_IV_LENGTH, cipherText.length);
        return encryptedData;
    }

    /** 解密 */
    public byte[] decrypt(byte[] data) throws InvalidAlgorithmParameterException, InvalidKeyException, IllegalBlockSizeException, BadPaddingException {
        byte[] iv = new byte[GCM_IV_LENGTH];
        byte[] cipherText = new byte[data.length - GCM_IV_LENGTH];
        System.arraycopy(data, 0, iv, 0, GCM_IV_LENGTH);
        System.arraycopy(data, GCM_IV_LENGTH, cipherText, 0, cipherText.length);
        Cipher cipher = ENCRYPT_CIPHER.get();
        GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
        cipher.init(Cipher.DECRYPT_MODE, secretKey, parameterSpec);
        return cipher.doFinal(cipherText);
    }

    /** 加密并把加密结果转换为base64返回 */
    public String encryptByBase64(byte[] data) throws InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException, InvalidKeyException {
        return Base64.byteArrayToBase64(encrypt(data));
    }

    /** 加密并把加密结果转换为base64返回 */
    public String encryptByBase64(String data) throws InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException, InvalidKeyException {
        return Base64.byteArrayToBase64(encrypt(data.getBytes(charset)));
    }

    /** 从base64解密并把返回值转换为String */
    public String decryptByBase64ToString(String data) throws InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException, InvalidKeyException {
        return new String(decryptByBase64(data), charset);
    }

    /** 从base64解密 */
    public byte[] decryptByBase64(String data) throws InvalidAlgorithmParameterException, IllegalBlockSizeException, BadPaddingException, InvalidKeyException {
        byte[] res = Base64.base64ToByteArray(data);
        return decrypt(res);
    }

}
