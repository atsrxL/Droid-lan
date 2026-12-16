package net.droidlan;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Random;

public final class BackupCodecTest {
    private static final int MAX_SIZE = 1 << 20;
    private static final int VERSION_OFFSET = 8;
    private static final int SALT_OFFSET = 9;
    private static final int IV_OFFSET = 25;
    private static final int HEADER_SIZE = 37;

    public static void main(String[] args) throws GeneralSecurityException {
        char[] password = "多配置备份密码甲".toCharArray();
        char[] originalPassword = password.clone();
        byte[] chinese = "家中路由器\n备用配置\n密钥材料".getBytes(StandardCharsets.UTF_8);
        byte[] original = chinese.clone();
        byte[] first = BackupCodec.encrypt(chinese, password);
        byte[] second = BackupCodec.encrypt(chinese, password);
        check(Arrays.equals(chinese, original), "encrypt modified plaintext");
        check(!Arrays.equals(Arrays.copyOfRange(first, SALT_OFFSET, IV_OFFSET),
                Arrays.copyOfRange(second, SALT_OFFSET, IV_OFFSET)), "salt reused");
        check(!Arrays.equals(Arrays.copyOfRange(first, IV_OFFSET, HEADER_SIZE),
                Arrays.copyOfRange(second, IV_OFFSET, HEADER_SIZE)), "IV reused");
        check(BackupCodec.isEncrypted(first), "container detection failed");
        check(!BackupCodec.isEncrypted(null) && !BackupCodec.isEncrypted(new byte[0])
                && !BackupCodec.isEncrypted(chinese), "unexpected container detection");

        byte[] saved = first.clone();
        check(Arrays.equals(original, BackupCodec.decrypt(first, password)), "Chinese round trip");
        char[] wrong = "另一个备份密码乙".toCharArray();
        char[] savedWrong = wrong.clone();
        expectFailure(() -> BackupCodec.decrypt(first, wrong), "wrong password");
        check(Arrays.equals(wrong, savedWrong), "decrypt modified wrong password");
        check(Arrays.equals(first, saved), "decrypt modified container");

        for (int offset : new int[] {0, VERSION_OFFSET, SALT_OFFSET, IV_OFFSET,
                HEADER_SIZE, first.length - 1}) {
            byte[] damaged = first.clone();
            damaged[offset] ^= 1;
            expectFailure(() -> BackupCodec.decrypt(damaged, password), "changed byte " + offset);
        }
        expectFailure(() -> BackupCodec.decrypt(Arrays.copyOf(first, HEADER_SIZE), password),
                "missing tag");
        expectFailure(() -> BackupCodec.decrypt(Arrays.copyOf(first, first.length - 1), password),
                "truncated container");
        expectFailure(() -> BackupCodec.encrypt(chinese, "1234567".toCharArray()), "short password");

        byte[] empty = BackupCodec.encrypt(new byte[0], password);
        check(BackupCodec.decrypt(empty, password).length == 0, "empty round trip");
        byte[] random = new byte[MAX_SIZE];
        new Random(814L).nextBytes(random);
        byte[] largest = BackupCodec.encrypt(random, password);
        check(Arrays.equals(random, BackupCodec.decrypt(largest, password)), "1 MiB round trip");
        expectFailure(() -> BackupCodec.encrypt(new byte[MAX_SIZE + 1], password), "oversize export");
        expectFailure(() -> BackupCodec.decrypt(Arrays.copyOf(largest, largest.length + 1), password),
                "oversize import");
        check(Arrays.equals(password, originalPassword), "codec modified password");
        System.out.println("BackupCodecTest passed");
    }

    private interface Operation {
        void run() throws GeneralSecurityException;
    }

    private static void expectFailure(Operation operation, String label) {
        try {
            operation.run();
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("Accepted " + label);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
