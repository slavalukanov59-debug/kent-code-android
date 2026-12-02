package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.Toast;

import java.io.IOException;
import java.util.concurrent.Executor;

/** The editor holds the revision the user saw, including across Activity recreation. */
final class WorkspaceEditor {
    private final Activity activity;
    private final SafeWorkspace workspace;
    private final SharedPreferences draft;
    private final Executor io;
    private final Runnable changed;
    private AlertDialog dialog;
    private EditText editor;
    private String path, original;
    private boolean saving;

    WorkspaceEditor(Activity activity, SafeWorkspace workspace, Executor io, Runnable changed) {
        this.activity = activity;
        this.workspace = workspace;
        this.io = io;
        this.changed = changed;
        draft = activity.getSharedPreferences("kent_open_editor", Activity.MODE_PRIVATE);
    }

    void restore() {
        String saved = draft.getString("path", "");
        if (!saved.isEmpty()) open(saved, draft.getString("original", ""));
    }

    void open(String relative, String content) {
        path = relative;
        original = content;
        boolean restore = relative.equals(draft.getString("path", ""));
        editor = new EditText(activity);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextSize(14);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setMinLines(4);
        editor.setMaxLines(18);
        editor.setHorizontallyScrolling(true);
        editor.setSaveEnabled(false);
        editor.setFilters(new InputFilter[] { new InputFilter.LengthFilter(SafeWorkspace.MAX_WRITE_BYTES) });
        editor.setText(restore ? draft.getString("body", content) : content);
        int start = restore ? draft.getInt("start", 0) : 0;
        int end = restore ? draft.getInt("end", start) : start;
        editor.setSelection(bound(start), bound(end));
        dialog = new AlertDialog.Builder(activity).setTitle(path).setView(editor)
                .setPositiveButton("Сохранить", null).setNegativeButton("Закрыть", null)
                .setNeutralButton("Удалить", null).create();
        dialog.setCancelable(false);
        dialog.setOnKeyListener((d, key, event) -> {
            if (key != android.view.KeyEvent.KEYCODE_BACK || event.getAction() != android.view.KeyEvent.ACTION_UP) return false;
            close(); return true;
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> save(editor.getText().toString()));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> close());
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> new AlertDialog.Builder(activity)
                    .setMessage("Удалить " + path + "?").setNegativeButton("Назад", null)
                    .setPositiveButton("Удалить", (d, w) -> save(null)).show());
        });
        dialog.show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    void persist() {
        if (editor == null) return;
        draft.edit().putString("path", path).putString("original", original)
                .putString("body", editor.getText().toString()).putInt("start", editor.getSelectionStart())
                .putInt("end", editor.getSelectionEnd()).apply();
    }

    private int bound(int value) { return Math.min(editor.length(), Math.max(0, value)); }

    private void save(String updated) {
        if (saving) return;
        saving = true;
        editor.setEnabled(false);
        String target = path, base = original;
        io.execute(() -> {
            String failure = "";
            try {
                if (!workspace.applyReviewedChange(target, base, updated)) {
                    failure = "Файл изменился после открытия. Скопируйте нужные правки и откройте актуальную версию.";
                } else draft.edit().clear().apply();
            } catch (IOException e) {
                failure = e.getMessage() == null ? "Не удалось изменить файл" : e.getMessage();
            }
            String error = failure;
            activity.runOnUiThread(() -> {
                if (activity.isDestroyed()) return;
                saving = false;
                editor.setEnabled(true);
                if (error.isEmpty()) {
                    finish();
                    changed.run();
                } else {
                    editor.setError(error);
                    Toast.makeText(activity, error, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private void close() {
        if (saving) return;
        if (original.contentEquals(editor.getText())) { finish(); return; }
        new AlertDialog.Builder(activity).setMessage("Закрыть файл и отбросить несохранённый текст?")
                .setNegativeButton("Продолжить правку", null)
                .setPositiveButton("Отбросить", (d, w) -> finish()).show();
    }

    private void finish() {
        draft.edit().clear().apply();
        dialog.dismiss();
        editor = null;
        dialog = null;
    }
}
