package ai.kent.code;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Export the helper that was packaged with this build and check the document provider's copy. */
final class TermuxSetup {
    private TermuxSetup() {}

    static void saveHelper(Context context, Uri uri) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()))
            throw new IOException("Недоступный документ.");
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        byte[] buffer = new byte[8192];
        long size = 0;
        ContentResolver resolver = context.getContentResolver();
        try (InputStream source = context.getAssets().open("termux/kent_bridge_server.py");
             OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Не удалось открыть документ.");
            int count;
            while ((count = source.read(buffer)) != -1) {
                out.write(buffer, 0, count);
                hash.update(buffer, 0, count);
                size += count;
            }
        }
        byte[] expected = hash.digest();
        try (InputStream saved = resolver.openInputStream(uri)) {
            if (saved == null) throw new IOException("Не удалось проверить документ.");
            int count;
            while ((count = saved.read(buffer)) != -1) {
                size -= count;
                if (size < 0) throw new IOException("Неверный размер помощника.");
                hash.update(buffer, 0, count);
            }
            if (size != 0 || !MessageDigest.isEqual(expected, hash.digest()))
                throw new IOException("Сумма помощника не совпала.");
        }
    }
}
