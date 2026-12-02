package ai.kent.code;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Settings and catalog for the selected account. No network request is made just by opening settings. */
final class ConnectionPanel {
    private final Activity host;
    private final SecureKeyStore keys;
    private final BooleanSupplier running;
    private final Runnable changed;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ModelCatalog discovery;
    private final ModelProbe probe;
    private AlertDialog progress;
    private AtomicBoolean stop;
    ConnectionPanel(Activity host, SecureKeyStore keys, BooleanSupplier running, Runnable changed) {
        this.host = host; this.keys = keys; this.running = running; this.changed = changed;
        discovery = new ModelCatalog(keys); probe = new ModelProbe(keys);
    }

    private boolean editable() {
        if (!running.getAsBoolean()) return true;
        toast("Сначала приостановите задачу."); return false;
    }
    void close() {
        if (stop != null) stop.set(true);
        discovery.cancel(); probe.cancel(); worker.shutdownNow();
        if (progress != null) progress.dismiss();
    }

    void open() {
        if (!editable()) return;
        List<ConnectionProfile> profiles = keys.profiles();
        ArrayList<String> names = new ArrayList<>();
        for (ConnectionProfile p : profiles)
            names.add((p.id.equals(keys.provider()) ? "● " : "") + p.name + "\n" + p.baseUrl);
        new AlertDialog.Builder(host).setTitle("Подключения API").setItems(names.toArray(new String[0]),
                (d,i) -> edit(profiles.get(i), null)).setPositiveButton("Добавить", (d,w) ->
                new AlertDialog.Builder(host).setTitle("Новое подключение").setItems(ConnectionProfile.LABELS,
                        (which,i) -> edit(null, ConnectionProfile.KINDS[i])).show())
                .setNegativeButton("Закрыть",null).show();
    }

    private void edit(ConnectionProfile existing, String newKind) {
        String kind = existing == null ? newKind : existing.kind;
        LinearLayout form = form();
        String label = existing == null ? ConnectionProfile.LABELS[java.util.Arrays.asList(ConnectionProfile.KINDS).indexOf(kind)] : existing.name;
        EditText name = field(form, "Название", label);
        EditText base = field(form, "Базовый URL", existing != null ? existing.baseUrl : ConnectionProfile.defaultBase(kind));
        text(form, "При запуске адрес выше получит запрос, контекст задачи и прочитанные агентом файлы. " +
                (kind.equals("openrouter") ? "OpenRouter может передать их своему upstream. Список получателей задаётся в правилах выбора модели." :
                        "При смене адреса создайте отдельное подключение."));
        boolean endpointEditable = existing == null && (kind.equals("custom") || kind.equals("ollama") || kind.equals("lmstudio"));
        base.setEnabled(endpointEditable); name.setEnabled(existing == null);
        String[] protocols = kind.equals("custom") ? new String[]{"chat","responses","anthropic","gemini"} :
            kind.equals("openai") ? new String[]{"responses","chat"} : new String[]{ConnectionProfile.defaultDialect(kind)};
        Spinner protocol = new Spinner(host);
        protocol.setAdapter(new ArrayAdapter<>(host, android.R.layout.simple_spinner_dropdown_item, protocols));
        protocol.setSelection(existing == null ? 0 : java.util.Arrays.asList(protocols).indexOf(existing.dialect));
        protocol.setEnabled(existing == null && protocols.length > 1);
        text(form, "Протокол API"); form.addView(protocol);
        EditText credential = field(form, "Ключ API", "");
        credential.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        credential.setHint(existing != null && keys.prefs.contains(existing.id.equals("ai_flex") ? "api_key" :
                existing.id.equals("openrouter") ? "openrouter_key" : "credential." + existing.id)
                ? "Ключ сохранён. Пустое поле оставит его в хранилище." : "Введите ключ, если требуется");
        credential.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        credential.setSaveEnabled(false);
        EditText model = field(form, "Точный model ID", existing == null ? "" : keys.modelFor(existing.id));
        text(form, "Модель можно выбрать из каталога после сохранения подключения.");
        String id = existing == null ? "" : existing.id;
        Button advanced = button(form, "Бюджет и заголовки");
        LinearLayout details = new LinearLayout(host);
        details.setOrientation(LinearLayout.VERTICAL);
        form.addView(details);
        details.setVisibility(View.GONE);
        advanced.setOnClickListener(v -> details.setVisibility(details.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        EditText calls = number(details,"Предел запросов на задачу", keys.maxCalls(id));
        EditText minutes = number(details,"Предел времени запуска, мин", keys.maxMinutes(id));
        EditText output = number(details,"Максимум токенов ответа", keys.maxOutput(id));
        EditText timeout = number(details, "Ожидание данных модели, секунды", keys.readTimeoutSeconds(id));
        EditText context = number(details, "Рабочее окно при неизвестном пределе модели, токены", keys.fallbackContext(id));
        EditText money = field(details, "Расчётный бюджет задачи, USD", keys.maxUsd(id) == null ? "" : keys.maxUsd(id).toPlainString());
        money.setHint("Без денежного предела");
        money.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        EditText headers = field(details, "Дополнительные заголовки", "");
        headers.setSingleLine(false);
        headers.setMinLines(2);
        headers.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        headers.setSaveEnabled(false);
        headers.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        headers.setHint("X-Name: value, по одному на строку. Пустое поле сохранит текущие.");
        CheckBox removeHeaders = new CheckBox(host); removeHeaders.setText("Удалить сохранённые заголовки");
        details.addView(removeHeaders);
        TextView error = text(form, "");
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle(label).setView(scroll(form))
                .setNegativeButton("Отмена",null).setPositiveButton("Сохранить и выбрать",null)
                .setNeutralButton(existing == null ? null : "Удалить ключ", null).create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(-1).setOnClickListener(v -> {
                if (!editable()) return;
                try {
                    ConnectionProfile profile = existing == null ? ConnectionProfile.create(value(name), kind, (String)protocol.getSelectedItem(), value(base)) : existing;
                    keys.configure(profile, value(model), value(credential), Integer.parseInt(value(calls)),
                            Integer.parseInt(value(minutes)), Integer.parseInt(value(output)), value(money).replace(',', '.'), true,
                            removeHeaders.isChecked() ? "" : value(headers).isEmpty() ? null : value(headers), Integer.parseInt(value(context)), Integer.parseInt(value(timeout)));
                    credential.setText(""); headers.setText(""); dialog.dismiss(); changed.run(); catalog(profile);
                } catch (NumberFormatException e) { error.setText("Проверьте числовые пределы задачи."); }
                catch (Exception e) { error.setText(diagnostic(e)); }
            });
            if (existing != null) dialog.getButton(-3).setOnClickListener(v -> new AlertDialog.Builder(host)
                    .setMessage("Удалить сохранённый ключ подключения «" + existing.name + "»?")
                    .setNegativeButton("Отмена",null).setPositiveButton("Удалить",(a,b) -> {
                        if (!editable()) return;
                        try {keys.saveProviderKey(existing.id, ""); credential.setText(""); dialog.dismiss(); changed.run(); }
                        catch(Exception e) {error.setText("Не удалось обновить хранилище ключей.");}
                    }).show());
        });
        dialog.show();
    }

    void activeCatalog() { if (editable()) catalog(keys.profile(keys.provider())); }

    private void catalog(ConnectionProfile p) {
        LinearLayout form = form();
        String selected = keys.modelFor(p.id);
        EditText model = field(form, "Выбранный model ID", selected);
        text(form, p.name + " · " + p.dialect + "\n" + p.baseUrl);
        EditText search = field(form, "Поиск моделей", "");
        LinearLayout filters = new LinearLayout(host);
        CheckBox favorites = new CheckBox(host); favorites.setText("Избранные"); filters.addView(favorites);
        CheckBox tools = new CheckBox(host); tools.setText("С tools"); filters.addView(tools);
        form.addView(filters);
        TextView status = text(form, "");
        ListView list = new ListView(host);
        form.addView(list,new LinearLayout.LayoutParams(-1,(int)(148 * host.getResources().getDisplayMetrics().density)));
        List<ModelCatalog.Entry> visible = new ArrayList<>();
        ArrayAdapter<ModelCatalog.Entry> adapter = new ArrayAdapter<>(host,android.R.layout.simple_list_item_1,visible);
        list.setAdapter(adapter);
        ModelCatalog.Result cached;
        try { cached = ModelCatalog.cached(keys,p.id); }
        catch (RuntimeException e) { cached = null; }
        final ModelCatalog.Result result = cached;
        String favKey = "favorites." + p.id;
        Set<String> favs = new HashSet<>(keys.prefs.getStringSet(favKey, java.util.Collections.emptySet()));
        Runnable update = () -> {
            String q = value(search).toLowerCase(Locale.ROOT);
            visible.clear();
            if (result != null) for (ModelCatalog.Entry e : result.entries) {
                if (favorites.isChecked() && !favs.contains(e.id)) continue;
                if (tools.isChecked() && !e.caps.optBoolean("tools") && !keys.toolsVerified(p.id, e.id)) continue;
                if (e.toString().toLowerCase(Locale.ROOT).contains(q)) visible.add(e);
            }
            adapter.notifyDataSetChanged();
            String m = value(model);
            status.setText((result == null ? "Ошибка кеша. Обновите каталог." : result.status())
                    + "\n" + (keys.verified(p.id,m,"text") ? "Есть ответ модели" : "Ответ модели не проверен")
                    + (keys.verified(p.id,m,"text") && !p.keyOptional() ? " · ключ принят" : "")
                    + " · " + (keys.streamEnabled(p.id,m) ? "Поток проверен" : "Поток не проверен")
                    + " · " + (keys.toolsVerified(p.id,m) ? "Инструменты проверены" : "Инструменты не проверены")
                    + (!m.isEmpty() && result != null && !result.partial && result.updatedAt > 0 && result.find(m) == null
                            ? "\nID отсутствует в текущем каталоге. Можно оставить ручной ID или выбрать другую модель." : "")
                    + (keys.disabledForModel(p.id,m,"tools") ? "\nИнструменты отключены вручную." : "")
                    + (keys.disabledForModel(p.id,m,"stream") ? "\nПоток отключён вручную." : ""));
        };
        search.addTextChangedListener(watch(update)); model.addTextChangedListener(watch(update));
        favorites.setOnCheckedChangeListener((v,c) -> update.run()); tools.setOnCheckedChangeListener((v,c) -> update.run());
        list.setOnItemClickListener((v,view,i,row) -> model.setText(visible.get(i).id));
        Button star = button(form, "Добавить / убрать из избранного");
        star.setOnClickListener(v -> {
            String m = value(model);
            if (m.isEmpty() || !editable()) return;
            if (!favs.remove(m)) favs.add(m);
            SecureKeyStore.checked(keys.prefs.edit().putStringSet(favKey, new HashSet<>(favs))); update.run();
            toast(favs.contains(m) ? "В избранном" : "Удалено из избранного");
        });
        Button refresh = button(form,"Обновить каталог"), check = button(form,"Проверить модель и инструменты");
        Button info = button(form,"Сведения о выбранной модели");
        Button route = button(form,"Правила выбора модели");
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Модели").setView(scroll(form))
                .setPositiveButton("Выбрать",null).setNegativeButton("Закрыть",null).create();
        info.setOnClickListener(v -> {
            String m = value(model);
            if (m.isEmpty()) {model.setError("Выберите модель");return;}
            ModelCatalog.Entry e = result == null ? null : result.find(m);
            String summary = e == null ? "Для этого model ID нет метаданных." : describe(e);
            AlertDialog.Builder details = new AlertDialog.Builder(host).setTitle(m).setMessage(summary).setPositiveButton("Закрыть",null);
            details.setNegativeButton("Мои ограничения",(d,w) -> {
                if (!editable()) return;
                String[] labels = {"Отключить инструменты","Отключить поток"};
                boolean[] off = {keys.disabledForModel(p.id,m,"tools"), keys.disabledForModel(p.id,m,"stream")};
                new AlertDialog.Builder(host).setTitle("Ограничения для " + m)
                        .setMultiChoiceItems(labels,off,(dlg,i,checked) -> off[i] = checked)
                        .setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(dlg,which) -> {
                            if (editable()) {keys.restrictModel(p.id,m,off[0],off[1]);update.run();}
                        }).show();
            });
            if ((p.kind.equals("openrouter") || p.kind.equals("ollama")) && editable()) {
                details.setNeutralButton(p.kind.equals("openrouter") ? "Получить upstream" : "Уточнить контекст",(d,w) -> {
                    dialog.dismiss();
                    work("Сведения о модели",cancel -> {
                        String epoch = keys.epoch(p.id);
                        ModelCatalog.Result enriched = discovery.modelDetails(p,m,keys.loadProviderKey(p.id),
                                ModelCatalog.cached(keys,p.id),cancel);
                        if (cancel.getAsBoolean() || !epoch.equals(keys.epoch(p.id))) throw new InterruptedException();
                        enriched.save(keys,p.id);
                        return describe(enriched.find(m));
                    },() -> catalog(p));
                });
            }
            details.show();
        });
        route.setOnClickListener(v -> {
            if (editable()) {dialog.dismiss(); ModelRoutingPanel.open(host, keys, p, running, changed);}
        });
        refresh.setOnClickListener(v -> {
            if (!editable()) return;
            dialog.dismiss();
            work("Загрузка каталога",(cancel) -> {
                String epoch = keys.epoch(p.id);
                ModelCatalog.Result incoming = discovery.fetch(p, keys.loadProviderKey(p.id), cancel);
                if (cancel.getAsBoolean() || !epoch.equals(keys.epoch(p.id))) throw new InterruptedException();
                incoming.save(keys,p.id);
                return incoming.status();
            }, () -> catalog(p));
        });
        check.setOnClickListener(v -> {
            if (!editable()) return;
            final String m;
            try {m = ConnectionProfile.cleanText(value(model),256,"model ID");}
            catch (RuntimeException e) {model.setError(e.getMessage());return;}
            new AlertDialog.Builder(host).setTitle("Проверить " + m + "?")
                    .setMessage("До четырёх потенциально платных запросов, до 128 выходных токенов каждый. " +
                            "Отправятся короткий тест и результат функции echo. Файлы проекта не отправляются.")
                    .setNegativeButton("Отмена",null).setPositiveButton("Проверить",(a,b) -> {
                        if (!editable()) return;
                        keys.selectModel(p.id,m); dialog.dismiss(); changed.run();
                        work("Проверка модели", cancel -> probe.test(p,m,cancel), () -> catalog(p));
                    }).show();
        });
        dialog.setOnShowListener(d -> dialog.getButton(-1).setOnClickListener(v -> {
            if (!editable()) return;
            try {
                String m = ConnectionProfile.cleanText(value(model),256,"model ID");
                keys.selectModel(p.id,m); dialog.dismiss(); changed.run();
            } catch (Exception e) {model.setError(diagnostic(e));}
        }));
        update.run(); dialog.show();
    }

    private static String describe(ModelCatalog.Entry e) {
        StringBuilder text = new StringBuilder("Источник: ").append(e.source);
        if (!e.author.isEmpty()) text.append("\nАвтор: ").append(e.author);
        if (e.retired) text.append("\nИстёк опубликованный срок доступности");
        if (e.context > 0) text.append("\nОбщий контекст: ").append(e.context);
        if (e.runtimeContext > 0) text.append("\nВыделено при запуске: ").append(e.runtimeContext);
        if (e.input > 0) text.append("\nВход: ").append(e.input);
        if (e.output > 0) text.append("\nВыход: ").append(e.output);
        if (e.inputs != null) text.append("\nТипы входа: ").append(list(e.inputs));
        if (e.outputs != null) text.append("\nТипы выхода: ").append(list(e.outputs));
        if (e.parameters != null) text.append("\nПараметры: ").append(list(e.parameters));
        if (e.endpoints != null) text.append("\nЗаявленные API: ").append(list(e.endpoints));
        if (e.upstreams != null) text.append("\nЗаявленные upstream: ").append(list(e.upstreams));
        if (e.inputPrice != null) text.append("\nВход, USD / млн токенов: ").append(e.inputPrice.movePointRight(6).toPlainString());
        if (e.outputPrice != null) text.append("\nВыход, USD / млн токенов: ").append(e.outputPrice.movePointRight(6).toPlainString());
        return text.toString();
    }

    private static String list(org.json.JSONArray values) {
        ArrayList<String> names = new ArrayList<>();
        for (int i = 0; i < values.length(); i++) names.add(values.optString(i));
        return String.join(", ",names);
    }

    interface Job { String run(BooleanSupplier cancelled) throws Exception; }
    private void work(String title, Job job, Runnable after) {
        AtomicBoolean token = new AtomicBoolean(); stop = token;
        progress = new AlertDialog.Builder(host).setTitle(title).setMessage("Выполняется запрос…")
                .setNegativeButton("Отменить",(d,w) -> {token.set(true); discovery.cancel(); probe.cancel();}).create();
        progress.setCancelable(false); progress.show();
        AlertDialog active = progress;
        worker.submit(() -> {
            String result;
            try { result = job.run(token::get); } catch (Exception e) { result = diagnostic(e); }
            final String info = result;
            host.runOnUiThread(() -> {
                if (host.isDestroyed() || host.isFinishing() || token != stop) return;
                if (active.isShowing()) active.dismiss();
                progress = null;
                if (token.get()) {after.run();return;}
                new AlertDialog.Builder(host).setTitle(title).setMessage(info)
                        .setPositiveButton("К моделям",(a,b) -> after.run()).show();
            });
        });
    }
    private static String diagnostic(Exception e) {
        if (e instanceof java.net.UnknownHostException) return "Сервер не найден. Проверьте адрес и сеть.";
        if (e instanceof java.net.SocketTimeoutException) return "Истекло время ожидания. Проверку можно повторить.";
        if (e instanceof javax.net.ssl.SSLException) return "Ошибка проверки TLS-сертификата.";
        if (e instanceof org.json.JSONException) return "Ответ не соответствует формату выбранного API.";
        if (e instanceof java.net.ConnectException) return "Не удалось подключиться к выбранному адресу.";
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException || e instanceof java.io.IOException) {
            String msg = e.getMessage() == null ? "" : SensitiveData.redact(e.getMessage());
            return msg == null || msg.trim().isEmpty() ? "Ошибка подключения или хранилища." : msg.substring(0, Math.min(260,msg.length()));
        }
        return "Проверьте адрес, ключ, модель и доступность API.";
    }
    private LinearLayout form() {
        LinearLayout l = new LinearLayout(host); l.setOrientation(LinearLayout.VERTICAL);
        int px = (int)(16 * host.getResources().getDisplayMetrics().density); l.setPadding(px,px/2,px,px); return l;
    }
    private ScrollView scroll(LinearLayout form) {ScrollView s = new ScrollView(host); s.addView(form);return s;}
    private TextView text(LinearLayout form,String s) {TextView t = new TextView(host);t.setText(s);form.addView(t);return t;}
    private EditText field(LinearLayout form,String label,String val) {
        text(form,label);
        EditText f = new EditText(host);f.setContentDescription(label);f.setSingleLine();f.setText(val);form.addView(f);return f;
    }
    private EditText number(LinearLayout form,String label,int value) {
        EditText f = field(form,label,String.valueOf(value));f.setInputType(InputType.TYPE_CLASS_NUMBER);return f;
    }
    private Button button(LinearLayout form,String label) {Button b = new Button(host);b.setText(label);form.addView(b);return b;}
    private static String value(EditText f) {return f.getText().toString().trim();}
    private static TextWatcher watch(Runnable action) {return new TextWatcher(){
        public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
        public void onTextChanged(CharSequence s,int start,int before,int count) {action.run();}
        public void afterTextChanged(Editable s) {}
    };}
    private void toast(String msg) {Toast.makeText(host,msg,Toast.LENGTH_SHORT).show();}
}
