package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.*;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

final class ModelRoutingPanel {
    static void open(Activity host, SecureKeyStore keys, ConnectionProfile profile,
                     BooleanSupplier running, Runnable changed) {
        LinearLayout form = new LinearLayout(host);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding=(int)(16*host.getResources().getDisplayMetrics().density);
        form.setPadding(padding,padding,padding,padding);
        Spinner mode = new Spinner(host);
        mode.setAdapter(new ArrayAdapter<>(host,android.R.layout.simple_spinner_dropdown_item,ModelRouting.LABELS));
        int selected = Arrays.asList(ModelRouting.MODES).indexOf(ModelRouting.mode(keys,profile.id));
        mode.setSelection(Math.max(0,selected));
        form.addView(mode);
        TextView hint = new TextView(host);
        hint.setText("Автовыбор действует в этом подключении. Укажите по одной модели на строку, начиная с предпочтительной. При неизвестном контексте добавьте | и число токенов. Нужны актуальный каталог и проверка модели. Баланс сохраняет ваш порядок среди цен в пределах 25% от минимальной оценки.");
        form.addView(hint);
        EditText models = field(host,form,"Разрешённые model ID",keys.prefs.getString("route.models." + profile.id,""));
        models.setMinLines(3);
        CheckBox fallback = new CheckBox(host);
        fallback.setText("Разрешить одну резервную модель из этого списка при временной ошибке первого запроса");
        fallback.setChecked(keys.prefs.getBoolean("route.fallback." + profile.id,false));
        form.addView(fallback);
        EditText upstreams = null;
        if ("openrouter".equals(profile.kind)) {
            TextView detail = new TextView(host);
            detail.setText("Upstream OpenRouter. Пустое поле разрешает маршрутизацию OpenRouter. Чтобы ограничить получателей, укажите slugs через запятую. Slug без варианта разрешает все подходящие endpoints этого провайдера.");
            form.addView(detail);
            upstreams = field(host,form,"Допустимые slugs upstream",profile.upstreams);
        }
        final EditText providers = upstreams;
        TextView error = new TextView(host);
        form.addView(error);
        ScrollView scroll = new ScrollView(host);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Маршрут · " + profile.name)
                .setView(scroll).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(-1).setOnClickListener(v -> {
            try {
                if (running.getAsBoolean()) throw new IllegalStateException("Сначала приостановите задачу.");
                String raw = models.getText().toString().trim();
                String selectedMode = ModelRouting.MODES[mode.getSelectedItemPosition()];
                if (ModelRouting.candidates(raw).isEmpty() && !"pinned".equals(selectedMode))
                    throw new IllegalArgumentException("Для автовыбора укажите разрешённые модели.");
                String slugs = providers == null ? "" : ModelRouting.upstreamList(providers.getText().toString().trim());
                SecureKeyStore.checked(keys.prefs.edit().putString("route.mode." + profile.id,selectedMode)
                    .putString("route.models." + profile.id,raw).putString("route.upstreams." + profile.id,slugs)
                    .putBoolean("route.fallback." + profile.id,fallback.isChecked()));
                dialog.dismiss();
                changed.run();
            } catch (RuntimeException e) { error.setText(e.getMessage()); }
        }));
        dialog.show();
    }

    private static EditText field(Activity a, LinearLayout form, String label, String value) {
        TextView name = new TextView(a);
        name.setText(label);
        form.addView(name);
        EditText field = new EditText(a);
        field.setText(value);
        form.addView(field);
        return field;
    }
}
