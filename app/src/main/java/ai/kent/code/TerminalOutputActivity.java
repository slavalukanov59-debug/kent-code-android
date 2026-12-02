package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Displays collected files and exports the user's selection through the system picker. */
public final class TerminalOutputActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout list;
    private KentLocalData data;
    private DiagnosticsStore.Record record;
    private JSONObject selected;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Файлы проверки");
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        list.setPadding(padding, padding, padding, padding);
        scroll.addView(list);
        setContentView(scroll);
        try {
            data = KentLocalData.get(this);
            String job = getIntent().getStringExtra("job_id");
            record = job == null ? null : data.diagnostics.get(job);
            if (record == null || !data.keys.bridgeEnabled()) throw new IOException("Проверка или мост Termux недоступны.");
            if (state != null && state.containsKey("file")) selected = new JSONObject(state.getString("file"));
            label("Получение списка из Termux…");
            worker.execute(() -> {
                try {
                    JSONObject reply = fetch(new JSONObject());
                    post(() -> render(reply));
                } catch (Exception failure) { showError(failure); }
            });
        } catch (Exception failure) { showError(failure); }
    }

    private JSONObject fetch(JSONObject request) throws Exception {
        if (!data.keys.bridgeEnabled()) throw new IOException("Мост Termux отключён.");
        return TerminalOutputs.read(data.localTermux, record, request, Thread.currentThread()::isInterrupted);
    }

    private void render(JSONObject reply) {
        list.removeAllViews();
        try {
            JSONArray files = reply.getJSONArray("files");
            if (files.length() == 0) label("Мост не вернул изменённых файлов.");
            for (int i = 0; i < files.length(); i++) {
                JSONObject entry = files.getJSONObject(i);
                String path = entry.getString("path");
                TerminalOutputs.validateSelection(new JSONArray().put(path));
                label(path + "\n" + entry.getString("kind") + " · " + entry.getLong("size")
                        + " байт\nДо: " + entry.getString("expected_sha256") + "\nПосле: " + entry.getString("sha256"));
                if ("text".equals(entry.getString("kind"))) action("Посмотреть diff", () -> diff(path, 0));
                if (!"absent".equals(entry.getString("sha256"))) action("Сохранить файл…", () -> choose(entry));
            }
            JSONArray notes = reply.optJSONArray("notes");
            if (notes != null) for (int i = 0; i < notes.length(); i++) label(notes.getString(i));
        } catch (Exception invalid) { showError(invalid); }
    }

    private void diff(String path, int offset) {
        worker.execute(() -> {
            try {
                JSONObject page = fetch(new JSONObject().put("path", path).put("view", "diff").put("offset", offset));
                String text = page.getString("text");
                int next = page.getInt("nextOffset"), total = page.getInt("total");
                post(() -> {
                    TextView source = new TextView(this);
                    source.setTextIsSelectable(true);
                    source.setText(SensitiveData.redact(text));
                    ScrollView scroll = new ScrollView(this);
                    scroll.addView(source);
                    AlertDialog.Builder view = new AlertDialog.Builder(this).setTitle(path).setView(scroll)
                            .setNegativeButton("Закрыть", null);
                    if (next > offset && next < total) view.setPositiveButton("Далее", (d, w) -> diff(path, next));
                    view.show();
                });
            } catch (Exception failure) { showError(failure); }
        });
    }

    private void choose(JSONObject entry) {
        selected = entry;
        try {
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,
                            new File(entry.getString("path")).getName()), 1);
        } catch (Exception failure) { showError(failure); }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (selected != null) state.putString("file", selected.toString());
    }

    @Override protected void onActivityResult(int request, int code, Intent result) {
        super.onActivityResult(request, code, result);
        if (request != 1 || code != RESULT_OK || result == null || result.getData() == null || selected == null) return;
        Uri uri = result.getData();
        JSONObject file = selected;
        selected = null;
        label("Проверка и сохранение файла…");
        worker.execute(() -> {
            try {
                TerminalOutputs.export(getApplicationContext(), data.localTermux, record, file, uri);
                post(() -> label("Сохранён файл " + file.optString("path") + ". SHA-256 подтверждён."));
            } catch (Exception failure) { showError(failure); }
        });
    }

    private void label(String message) {
        TextView text = new TextView(this);
        text.setText(message);
        text.setTextIsSelectable(true);
        list.addView(text);
    }

    private void action(String name, Runnable callback) {
        Button button = new Button(this);
        button.setText(name);
        button.setOnClickListener(v -> callback.run());
        list.addView(button);
    }

    private void post(Runnable action) { runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) action.run(); }); }
    private void showError(Exception failure) {
        post(() -> label(failure instanceof IOException && failure.getMessage() != null
                ? SensitiveData.redact(failure.getMessage()) : "Не удалось прочитать или сохранить результат."));
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
    }
}
