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

    private static AtomicFile file(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "edinet-credential-v1"));
    }

    private static SecretKey secret(boolean create) throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        var existing = store.getKey(ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (!create) return null;
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }

    static synchronized boolean save(Context context, String key) {
        if (!valid(key)) return false;
        var target = file(context);
        java.io.FileOutputStream output = null;
        try {
            var cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.ENCRYPT_MODE, secret(true));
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

    static synchronized String load(Context context) {
        try {
            byte[] saved;
            try (var in = file(context).openRead()) {
                saved = EdinetClient.boundedRead(in, 256);
            }
            if (saved.length < 44 || saved.length > 156) return "";
            var key = secret(false);
            if (key == null) return "";
            var cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, saved, 0, 12));
            String plain = new String(cipher.doFinal(saved, 12, saved.length - 12), StandardCharsets.UTF_8);
            return valid(plain) ? plain : "";
        } catch (Exception unavailable) {
            return "";
        }
    }

    static synchronized void clear(Context context) {
        file(context).delete();
    }

    private EdinetCredentials() {}
}
