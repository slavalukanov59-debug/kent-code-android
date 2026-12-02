package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.widget.EditText;
import android.widget.Toast;

/** Notes are scoped to both the local project and the provider account which may receive them. */
final class ProjectNotes {
    private static final int LIMIT = 3600;
    private ProjectNotes() {}

    private static SharedPreferences store(Context context) {
        return context.getSharedPreferences("kent_project_notes", Context.MODE_PRIVATE);
    }

    private static String key(SecureKeyStore keys, String id, String project) {
        return ProjectHistory.hash(project) + "." + ProjectHistory.hash(id + "\n" + ModelRouting.binding(keys.profile(id), keys));
    }

    static String read(Context context, SecureKeyStore keys, String id, String project) {
        if (project.isEmpty()) return "";
        return store(context).getString(key(keys, id, project), "");
    }

    static void edit(Activity host, SecureKeyStore keys, String project) {
        if (project == null || project.isEmpty()) return;
        String id = keys.provider();
        SharedPreferences store = store(host);
        String slot = key(keys, id, project);
        EditText text = new EditText(host);
        text.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        text.setMinLines(3);
        text.setMaxLines(8);
        text.setFilters(new InputFilter[] { new InputFilter.LengthFilter(LIMIT) });
        text.setText(store.getString(slot, ""));
        String profile = keys.profile(id).name;
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Заметки · " + project)
                .setMessage("Этот текст входит в контекст задач проекта для подключения «" + profile + "».")
                .setView(text).setNegativeButton("Закрыть", null).setPositiveButton("Сохранить", null)
                .setNeutralButton("Удалить", null).create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String note = text.getText().toString().trim();
                try {
                    if (SensitiveData.containsCredential(note, keys.exportSecrets())) {
                        text.setError("Уберите закрытые учётные данные."); return;
                    }
                    SharedPreferences.Editor change = store.edit();
                    if (note.isEmpty()) change.remove(slot); else change.putString(slot, note);
                    SecureKeyStore.checked(change);
                    dialog.dismiss();
                } catch (RuntimeException failure) { text.setError("Не удалось сохранить заметку."); }
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                    new AlertDialog.Builder(host).setTitle("Удалить заметки проекта?")
                            .setMessage("Будут удалены заметки этого проекта для всех подключений на устройстве.")
                            .setNegativeButton("Назад", null).setPositiveButton("Удалить", (confirm, which) -> {
                                String prefix = ProjectHistory.hash(project) + ".";
                                SharedPreferences.Editor change = store.edit();
                                for (String saved : store.getAll().keySet()) if (saved.startsWith(prefix)) change.remove(saved);
                                if (change.commit()) dialog.dismiss();
                                else Toast.makeText(host, "Не удалось удалить заметки.", Toast.LENGTH_LONG).show();
                            }).show());
        });
        dialog.show();
    }
}
