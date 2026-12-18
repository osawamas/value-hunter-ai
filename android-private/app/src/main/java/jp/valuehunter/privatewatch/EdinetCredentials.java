package jp.valuehunter.privatewatch;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Optional device-local credential, encrypted using Android Keystore. */
final class EdinetCredentials {
    private static final String ALIAS = "valuehunter-edinet-v1";
    private static final String TRANSFORM = "AES/GCM/NoPadding";

    static boolean valid(String key) {
        return key != null && key.matches("[A-Za-z0-9_-]{16,128}");
    }

    private static AtomicFile file(Context context, String slot) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), slot + "-credential-v1"));
    }

    private static SecretKey secret(boolean create, String slot) throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        var existing = store.getKey(alias(slot), null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (!create) return null;
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias(slot),
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }

    private static String alias(String slot) {
        return "edinet".equals(slot) ? ALIAS : "valuehunter-" + slot + "-v1";
    }

    static boolean save(Context context, String key) { return save(context, "edinet", key); }
    static String load(Context context) { return load(context, "edinet"); }
    static void clear(Context context) { clear(context, "edinet"); }

    static synchronized boolean save(Context context, String slot, String key) {
        if (!valid(key)) return false;
        var target = file(context, slot);
        java.io.FileOutputStream output = null;
        try {
            var cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.ENCRYPT_MODE, secret(true, slot));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) return false;
            byte[] encrypted = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
            output = target.startWrite();
            output.write(iv);
            output.write(encrypted);
            target.finishWrite(output);
            return true;
        } catch (Exception unavailable) {
            if (output != null) target.failWrite(output);
            return false;
        }
    }

    static synchronized String load(Context context, String slot) {
        try {
            byte[] saved;
            try (var in = file(context, slot).openRead()) {
                saved = EdinetClient.boundedRead(in, 256);
            }
            if (saved.length < 44 || saved.length > 156) return "";
            var key = secret(false, slot);
            if (key == null) return "";
            var cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, saved, 0, 12));
            String plain = new String(cipher.doFinal(saved, 12, saved.length - 12), StandardCharsets.UTF_8);
            return valid(plain) ? plain : "";
        } catch (Exception unavailable) {
            return "";
        }
    }

    static boolean stored(Context context, String slot) {
        return file(context, slot).getBaseFile().isFile();
    }

    static synchronized void clear(Context context, String slot) {
        file(context, slot).delete();
    }

    private EdinetCredentials() {}
}
