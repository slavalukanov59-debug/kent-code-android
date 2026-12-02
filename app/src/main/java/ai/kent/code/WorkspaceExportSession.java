package ai.kent.code;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps a prepared archive and its SAF request together across Activity recreation. */
final class WorkspaceExportSession {
    enum Phase { IDLE, PREPARING, READY, PICKER_OPEN, SAVING }

    static final class Result {
        final String message;
        final WorkspaceZipExporter.Archive archive;

        Result(String message, WorkspaceZipExporter.Archive archive) {
            this.message = message;
            this.archive = archive;
        }
    }

    private static final String SAVED_ARCHIVE = "workspace_export_archive";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final WorkspaceZipExporter exporter;
    private final SecureKeyStore secrets;
    private final ContentResolver resolver;
    private final File cache;
    private Runnable listener;
    private Phase phase = Phase.IDLE;
    private WorkspaceZipExporter.Archive archive;
    private Result result;
    private boolean closed;
    private boolean offered;
    private java.lang.ref.WeakReference<android.app.AlertDialog> reviewDialog = new java.lang.ref.WeakReference<>(null);

    WorkspaceExportSession(Context context, WorkspaceZipExporter exporter, SecureKeyStore secrets, Bundle saved) {
        this.exporter = exporter;
        this.secrets = secrets;
        resolver = context.getContentResolver();
        cache = new File(context.getCacheDir(), "workspace-zip");
        Bundle pending = saved == null ? null : saved.getBundle(SAVED_ARCHIVE);
        if (pending != null) {
            offered = pending.getBoolean("offered");
            phase = offered || pending.getBoolean("awaitingReview") ? Phase.READY : Phase.PICKER_OPEN;
            String fileName = pending.getString("file", "");
            String title = pending.getString("title", "");
            long count = pending.getLong("count", -1);
            long availableCount = pending.getLong("availableCount", -1);
            long bytes = pending.getLong("bytes", -1);
            String sha = pending.getString("sha", "");
            if (fileName.matches("kent-workspace-[0-9]+\\.zip") && !title.isEmpty()
                    && count >= 0 && availableCount >= count && bytes > 0 && sha.matches("[0-9a-f]{64}")) {
                java.util.List<String> preview = pending.getStringArrayList("preview");
                archive = new WorkspaceZipExporter.Archive(new File(cache, fileName), title,
                        count, availableCount, bytes, sha, preview == null ? java.util.Collections.emptyList() : preview);
            }
            if (phase == Phase.READY && archive == null) {
                offered = false;
                phase = Phase.IDLE;
            }
        }
    }

    void saveState(Bundle out) {
        if (phase != Phase.PICKER_OPEN && phase != Phase.READY) return;
        Bundle pending = new Bundle();
        pending.putBoolean("offered", offered);
        pending.putBoolean("awaitingReview", phase == Phase.READY);
        if (archive != null) {
            pending.putString("file", archive.file.getName());
            pending.putString("title", archive.suggestedName);
            pending.putLong("count", archive.fileCount);
            pending.putLong("availableCount", archive.availableFileCount);
            pending.putLong("bytes", archive.bytes);
            pending.putString("sha", archive.sha256);
            pending.putStringArrayList("preview", new java.util.ArrayList<>(archive.previewFiles));
        }
        out.putBundle(SAVED_ARCHIVE, pending);
    }

    void listen(Runnable callback) { listener = callback; }
    Phase phase() { return phase; }
    Result result() { return result; }
    void clearResult() { result = null; }
    boolean isOffered() { return offered; }

    boolean offer(WorkspaceZipExporter.Archive prepared) {
        if (closed || phase != Phase.IDLE) return false;
        clearResult();
        archive = prepared;
        offered = true;
        setPhase(Phase.READY);
        return true;
    }

    void chooseOffered() {
        if (!offered) return;
        offered = false;
        setPhase(Phase.READY);
    }

    void prepare(String directory) {
        if (phase != Phase.IDLE) return;
        clearResult();
        setPhase(Phase.PREPARING);
        worker.execute(() -> {
            try {
                WorkspaceZipExporter.Archive prepared = prepareArchive(directory);
                main.post(() -> {
                    if (closed) {
                        closeArchive(prepared);
                        return;
                    }
                    archive = prepared;
                    setPhase(Phase.READY);
                });
            } catch (IOException | RuntimeException e) {
                main.post(() -> complete(errorMessage(e), null));
            }
        });
    }

    void review(android.app.Activity activity, Runnable chooseDestination) {
        android.app.AlertDialog existing = reviewDialog.get();
        if (existing != null && existing.getOwnerActivity() == activity && existing.isShowing()) return;
        if (archive == null) { cancelPicker("Подготовленный ZIP недоступен. Повторите экспорт."); return; }
        StringBuilder text = new StringBuilder(archive.suggestedName).append("\nФайлов: ").append(archive.fileCount)
                .append(" · ").append(android.text.format.Formatter.formatFileSize(activity, archive.bytes))
                .append("\n\nВ архив входят файлы выбранной рабочей папки. Настройки приложения, журнал задач и история правок хранятся отдельно.");
        for (String path : archive.previewFiles) text.append('\n').append(path);
        if (archive.fileCount > archive.previewFiles.size()) text.append("\n… ещё ").append(archive.fileCount - archive.previewFiles.size());
        text.append("\n\nSHA-256 ").append(archive.sha256);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(activity).setTitle("Состав ZIP").setMessage(text)
                .setPositiveButton("Выбрать место", (d, w) -> chooseDestination.run())
                .setNegativeButton("Отмена", (d, w) -> cancelPicker(null)).setOnCancelListener(d -> cancelPicker(null)).create();
        dialog.setOwnerActivity(activity);
        reviewDialog = new java.lang.ref.WeakReference<>(dialog);
        dialog.show();
    }

    String openPicker() {
        setPhase(Phase.PICKER_OPEN);
        return archive.suggestedName;
    }

    void cancelPicker(String message) {
        closeArchive(archive);
        archive = null;
        if (message == null) setPhase(Phase.IDLE);
        else complete(message, null);
    }

    void saveTo(Uri target) {
        WorkspaceZipExporter.Archive prepared = archive;
        archive = null;
        setPhase(Phase.SAVING);
        worker.execute(() -> {
            try {
                if (prepared == null) {
                    throw new IOException("Подготовленный архив недоступен. Запустите экспорт снова. "
                            + "Поставщик документов мог создать пустой файл.");
                }
                WorkspaceZipDestination.save(resolver, target, prepared);
                String name = displayName(target);
                main.post(() -> complete(name, prepared));
            } catch (IOException | RuntimeException e) {
                main.post(() -> complete(errorMessage(e), null));
            } finally {
                closeArchive(prepared);
            }
        });
    }

    void close() {
        closed = true;
        listener = null;
        closeArchive(archive);
        archive = null;
        if (phase == Phase.SAVING) worker.shutdown();
        else worker.shutdownNow();
    }

    private void complete(String message, WorkspaceZipExporter.Archive verified) {
        if (closed) return;
        result = new Result(message, verified);
        setPhase(Phase.IDLE);
    }

    private WorkspaceZipExporter.Archive prepareArchive(String directory) throws IOException {
        return exporter.stage(directory, cache, secrets.exportSecrets());
    }

    private void setPhase(Phase value) {
        phase = value;
        if (listener != null) listener.run();
    }

    private String displayName(Uri target) {
        try (Cursor cursor = resolver.query(target, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) return cursor.getString(column);
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    private static void closeArchive(WorkspaceZipExporter.Archive prepared) {
        if (prepared == null) return;
        try { prepared.close(); }
        catch (IOException ignored) { }
    }

    private static String errorMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? "Не удалось завершить экспорт." : message;
    }
}
