package ai.kent.code;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;

/** Read-only results from a particular checked snapshot. Only the user's SAF destination is written. */
final class TerminalOutputs {
    private TerminalOutputs() {}
    private static final long MAX_BYTES = 8 * 1024 * 1024L;

    static void validateSelection(JSONArray paths) throws Exception {
        if (paths.length() > 4) throw new IOException("Можно выбрать до четырёх файлов результата.");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < paths.length(); i++) {
            Object value = paths.get(i);
            if (!(value instanceof String)) throw new IOException("Путь результата должен быть строкой.");
            String path = (String) value;
            if (path.length() > 256 || path.contains(":") || path.isEmpty() || !seen.add(path))
                throw new IOException("Недопустимый путь результата.");
            CommandResult.workDir(path, false);
            for (String part : path.split("/")) {
                if (part.startsWith(".") || SafeWorkspace.isCredentialName(part.toLowerCase(Locale.ROOT)))
                    throw new IOException("Служебные файлы и файлы ключей недоступны.");
            }
            if (!path.toLowerCase(Locale.ROOT).matches(".+\\.(apk|jar|txt|md|java|kt|kts|xml|py|js|ts|json|csv|yaml|yml|c|cpp|h|hpp|gradle|html|css|log)"))
                throw new IOException("Формат файла результата не поддерживается.");
        }
    }

    static JSONObject read(LocalTermuxBridge bridge, DiagnosticsStore.Record record, JSONObject query,
                           BooleanSupplier cancelled) throws Exception {
        if (record.snapshotSha.isEmpty()) throw new IOException("Отсутствует контрольная сумма снимка.");
        JSONObject reply = bridge.inspect(query.put("mode", "outputs").put("executionId", record.id), cancelled);
        if (!"outputs".equals(reply.optString("status")) || !record.id.equals(reply.optString("executionId"))
                || !record.snapshotSha.equals(reply.optString("archiveSha256")))
            throw new IOException("Мост не подтвердил результаты этого снимка. Срок хранения — 24 часа.");
        if (query.has("path") && !query.getString("path").equals(reply.optString("path")))
            throw new IOException("Мост вернул другой файл.");
        return reply;
    }

    static void export(Context context, LocalTermuxBridge bridge, DiagnosticsStore.Record record,
                       JSONObject entry, Uri target) throws Exception {
        if (!ContentResolver.SCHEME_CONTENT.equals(target.getScheme())) throw new IOException("Недоступный документ.");
        String file = entry.getString("path");
        validateSelection(new JSONArray().put(file));
        long size = entry.getLong("size");
        String hash = entry.getString("sha256");
        String kind = entry.getString("kind");
        if (size < 0 || size > MAX_BYTES || !hash.matches("[a-f0-9]{64}"))
            throw new IOException("Неподдерживаемые размер или SHA-256.");
        File temporary = File.createTempFile("kent-output-", ".tmp", context.getCacheDir());
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (OutputStream out = Files.newOutputStream(temporary.toPath())) {
                long offset = 0;
                while (offset < size) {
                    JSONObject reply = read(bridge, record, new JSONObject().put("path", file)
                            .put("view", "bytes").put("offset", offset), Thread.currentThread()::isInterrupted);
                    if (reply.getLong("offset") != offset || reply.getLong("size") != size
                            || !hash.equals(reply.getString("sha256")))
                        throw new IOException("Метаданные файла изменились.");
                    byte[] bytes = Base64.getDecoder().decode(reply.getString("data"));
                    if (bytes.length == 0 || bytes.length > Math.min(9216L, size - offset))
                        throw new IOException("Неверная длина блока.");
                    digest.update(bytes);
                    out.write(bytes);
                    offset += bytes.length;
                }
            }
            if (!hash.equals(hex(digest.digest()))) throw new IOException("Сумма полученного файла не совпала.");
            String lower = file.toLowerCase(Locale.ROOT);
            if ("apk".equals(kind) || "jar".equals(kind)) {
                if (!lower.endsWith("." + kind)) throw new IOException("Имя файла не соответствует типу.");
                try (ZipFile zip = new ZipFile(temporary)) {
                    if ("apk".equals(kind) ? zip.getEntry("AndroidManifest.xml") == null :
                            !zip.stream().anyMatch(e -> e.getName().endsWith(".class") || e.getName().equals("META-INF/MANIFEST.MF")))
                        throw new IOException("Неверный формат артефакта.");
                }
            } else if ("text".equals(kind) && !lower.endsWith(".jar") && !lower.endsWith(".apk") && size <= 48 * 1024) {
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(temporary.toPath()))).toString();
                if (SensitiveData.containsCredential(text, new SecureKeyStore(context).exportSecrets()))
                    throw new IOException("Файл содержит закрытые учётные данные.");
            } else throw new IOException("Неподдерживаемый тип результата.");

            ContentResolver resolver = context.getContentResolver();
            try (OutputStream out = resolver.openOutputStream(target, "wt")) {
                if (out == null) throw new IOException("Документ не открывается для записи.");
                Files.copy(temporary.toPath(), out);
            }
            long saved = 0;
            try (InputStream input = resolver.openInputStream(target)) {
                if (input == null) throw new IOException("Документ не открывается для проверки.");
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    saved += count;
                    if (saved > size) throw new IOException("Размер сохранённого файла не совпал.");
                    digest.update(buffer, 0, count);
                }
            }
            if (saved != size || !hash.equals(hex(digest.digest()))) throw new IOException("Сохранение не подтверждено.");
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static String hex(byte[] value) {
        StringBuilder text = new StringBuilder(2 * value.length);
        for (byte b : value) text.append(String.format(Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }
}
