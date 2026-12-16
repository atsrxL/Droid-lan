package net.droidlan;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

final class BackupCodec {
    // v1: magic (8), version (1), salt (16), IV (12), ciphertext, GCM tag (16).
    // The entire fixed-length header is AAD. The version fixes all KDF parameters.
    private static final byte[] MAGIC = {'D', 'R', 'O', 'I', 'D', 'L', 'A', 'N'};
    private static final byte VERSION = 1;
    private static final int SALT_OFFSET = MAGIC.length + 1;
    private static final int SALT_BYTES = 16;
    private static final int IV_OFFSET = SALT_OFFSET + SALT_BYTES;
    private static final int IV_BYTES = 12;
    private static final int HEADER_BYTES = IV_OFFSET + IV_BYTES;
    private static final int TAG_BYTES = 16;
    private static final int OVERHEAD = HEADER_BYTES + TAG_BYTES;
    private static final int MAX_PLAINTEXT = 1 << 20;
    private static final int ITERATIONS = 600000;
    private static final SecureRandom RANDOM = new SecureRandom();

    private BackupCodec() {}

    // Format detection only. Recognize even unsupported versions for routing to decrypt().
    static boolean isEncrypted(byte[] data) {
        if (data == null || data.length < MAGIC.length) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    static byte[] encrypt(byte[] plaintext, char[] password) throws GeneralSecurityException {
        if (plaintext == null || plaintext.length > MAX_PLAINTEXT) {
            throw new GeneralSecurityException("Invalid backup plaintext size");
        }
        if (password == null || password.length < 8) {
            throw new GeneralSecurityException("Backup password must have at least 8 characters");
        }
        byte[] result = new byte[OVERHEAD + plaintext.length];
        byte[] salt = new byte[SALT_BYTES];
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(iv);
        System.arraycopy(MAGIC, 0, result, 0, MAGIC.length);
        result[MAGIC.length] = VERSION;
        System.arraycopy(salt, 0, result, SALT_OFFSET, SALT_BYTES);
        System.arraycopy(iv, 0, result, IV_OFFSET, IV_BYTES);
        Cipher cipher = initCipher(Cipher.ENCRYPT_MODE, password, salt, iv);
        cipher.updateAAD(result, 0, HEADER_BYTES);
        cipher.doFinal(plaintext, 0, plaintext.length, result, HEADER_BYTES);
        return result;
    }

    static byte[] decrypt(byte[] data, char[] password) throws GeneralSecurityException {
        if (data == null || data.length < OVERHEAD || data.length > OVERHEAD + MAX_PLAINTEXT
                || !isEncrypted(data) || data[MAGIC.length] != VERSION) {
            throw new GeneralSecurityException("Invalid or unsupported backup container");
        }
        if (password == null) {
            throw new GeneralSecurityException("Missing backup password");
        }
        byte[] salt = Arrays.copyOfRange(data, SALT_OFFSET, IV_OFFSET);
        byte[] iv = Arrays.copyOfRange(data, IV_OFFSET, HEADER_BYTES);
        Cipher cipher = initCipher(Cipher.DECRYPT_MODE, password, salt, iv);
        cipher.updateAAD(data, 0, HEADER_BYTES);
        return cipher.doFinal(data, HEADER_BYTES, data.length - HEADER_BYTES);
    }

    private static Cipher initCipher(int mode, char[] password, byte[] salt, byte[] iv)
            throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, ITERATIONS, 256);
        byte[] key = null;
        try {
            key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, iv));
            return cipher;
        } finally {
            spec.clearPassword();
            if (key != null) {
                Arrays.fill(key, (byte) 0);
            }
        }
    }
}
