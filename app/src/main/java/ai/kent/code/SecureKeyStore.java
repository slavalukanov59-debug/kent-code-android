package ai.kent.code;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Local encrypted credential storage; no API key is part of the APK or GitHub. */
public final class SecureKeyStore {
    private static final String ALIAS = "kent_ai_flex_api_v1";
    final SharedPreferences prefs, ledger;
    private Context appContext;

    public SecureKeyStore(Context context) {
        this(context.getSharedPreferences("kent_settings", Context.MODE_PRIVATE),
                context.getSharedPreferences("kent_request_ledger", Context.MODE_PRIVATE));
        appContext = context.getApplicationContext();
    }

    SecureKeyStore(SharedPreferences prefs) {
        this(prefs, prefs);
    }

    private SecureKeyStore(SharedPreferences prefs, SharedPreferences ledger) {
        this.prefs = prefs;
        this.ledger = ledger;
    }


    /** Checks an opaque key without logging it, before HTTP Authorization. */
    public static void validateApiKey(String value) {
        ApiKeyValidator.check(value);
    }

    // The alias is shared by all providers and activity instances.
    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build());
        return generator.generateKey();
    }

    public void save(String secret) throws Exception { saveProviderKey("ai_flex", secret); }
    public String load() throws Exception { return loadProviderKey("ai_flex"); }

    public String provider() {
        // Old installs with a selected provider retain that exact credential slot.
        return prefs.getString("ai_provider", !prefs.contains("api_key") &&
                (prefs.contains("openrouter_key") || prefs.contains("openrouter_model")) ? "openrouter" : "ai_flex");
    }

    public void provider(String id) {
        profile(id);
        checked(prefs.edit().putString("ai_provider", id));
    }

    ConnectionProfile profile(String id) {
        return storedProfile(id).withUpstreams(prefs.getString("route.upstreams." + id, ""));
    }

    private ConnectionProfile storedProfile(String id) {
        if ("ai_flex".equals(id) || "openrouter".equals(id)) return ConnectionProfile.builtin(id);
        try {
            String json = prefs.getString("connection." + id, null);
            if (json != null) return ConnectionProfile.decode(id, json);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException("Данные подключения повреждены.", e);
        }
        throw new IllegalStateException("Подключение не найдено.");
    }

    java.util.List<ConnectionProfile> profiles() {
        java.util.List<ConnectionProfile> result = new java.util.ArrayList<>();
        result.add(profile("ai_flex"));
        result.add(profile("openrouter"));
        for (String id : prefs.getAll().keySet()) if (id.startsWith("connection.")) result.add(profile(id.substring(11)));
        result.sort(java.util.Comparator.comparingLong(p -> p.createdAt));
        return result;
    }

    static void checked(SharedPreferences.Editor edit) {
        if (!edit.commit()) throw new IllegalStateException("Не удалось сохранить данные на устройстве.");
    }

    private static String modelSlot(String id) {
        return "ai_flex".equals(id) ? "model" : "openrouter".equals(id) ? "openrouter_model" : "model." + id;
    }

    private static String keySlot(String id) {
        return "ai_flex".equals(id) ? "api_key" : "openrouter".equals(id) ? "openrouter_key" : "credential." + id;
    }

    public String modelFor(String id) {
        // Preserve the implicit choice from 0.9 for an already configured credential.
        String legacy = "";
        if ("ai_flex".equals(id) && prefs.contains("api_key")) legacy = "deepseek-v4.1-flash-1017";
        if ("openrouter".equals(id) && prefs.contains("openrouter_key")) legacy = "anthropic/claude-sonnet-5.5";
        return prefs.getString(modelSlot(id), legacy);
    }

    void selectModel(String id, String model) {
        profile(id);
        checked(prefs.edit().putString("ai_provider",id)
                .putString(modelSlot(id),ConnectionProfile.cleanText(model,256,"model ID")));
    }

    public String model() { return modelFor(provider()); }
    public void model(String m) {
        checked(prefs.edit().putString(modelSlot(provider()), ConnectionProfile.cleanText(m, 256, "model ID")));
    }

    public String loadActiveKey() throws Exception { return loadProviderKey(provider()); }

    public String loadProviderKey(String id) throws Exception {
        profile(id);
        String packed = prefs.getString(keySlot(id), "");
        return decrypt(packed);
    }

    private static String decrypt(String packed) throws Exception {
        if (packed == null || packed.isEmpty()) return "";
        String[] parts = packed.split(":", 2);
        if (parts.length != 2) throw new IllegalStateException("Неверный формат сохранённого ключа.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128,
                Base64.decode(parts[0], Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private String encrypt(String value) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
                Base64.encodeToString(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    private void replaceKey(SharedPreferences.Editor edit, String id, String value) throws Exception {
        if (value.isEmpty()) edit.remove(keySlot(id));
        else { validateApiKey(value); edit.putString(keySlot(id), encrypt(value)); }
        edit.putString("credential_epoch." + id, java.util.UUID.randomUUID().toString());
        edit.remove("catalog." + id);
    }

    public void saveProviderKey(String id, String value) throws Exception {
        profile(id);
        SharedPreferences.Editor edit = prefs.edit();
        replaceKey(edit, id, value == null ? "" : value.trim());
        checked(edit);
    }

    // One preferences transaction binds a new account, its ciphertext, limits and model.
    void configure(ConnectionProfile p, String model, String replacement, int calls, int minutes, int output,
                   String usd, boolean activate) throws Exception {
        configure(p, model, replacement, calls, minutes, output, usd, activate, null);
    }

    void configure(ConnectionProfile p, String model, String replacement, int calls, int minutes, int output,
                   String usd, boolean activate, String newHeaders) throws Exception {
        configure(p, model, replacement, calls, minutes, output, usd, activate, newHeaders, fallbackContext(p.id));
    }

    int fallbackContext(String id) { return prefs.getInt("fallbackContext." + id, 32768); }

    void configure(ConnectionProfile p, String model, String replacement, int calls, int minutes, int output,
                   String usd, boolean activate, String newHeaders, int context) throws Exception {
        configure(p, model, replacement, calls, minutes, output, usd, activate, newHeaders, context, readTimeoutSeconds(p.id));
    }

    int readTimeoutSeconds(String id) { return prefs.getInt("readTimeout." + id, 90); }

    void setReadTimeoutSeconds(String id, int value) {
        checked(prefs.edit().putInt("readTimeout." + id, validTimeout(value)));
    }

    private static int validTimeout(int value) {
        if (value < 15 || value > 600)
            throw new IllegalArgumentException("Таймаут чтения должен быть от 15 до 600 секунд.");
        return value;
    }

    void configure(ConnectionProfile p, String model, String replacement, int calls, int minutes, int output,
                   String usd, boolean activate, String newHeaders, int context, int timeout) throws Exception {
        if (context < 512 || context > 1_000_000)
            throw new IllegalArgumentException("Рабочее окно должно быть от 512 до 1 000 000 токенов.");
        if (calls < 1 || calls > 500 || minutes < 1 || minutes > 360 || output < 32 || output > 32768)
            throw new IllegalArgumentException("Пределы: 1–500 вызовов, 1–360 минут, 32–32768 токенов ответа.");
        if (!usd.isEmpty() && (!usd.matches("[0-9]{1,6}(\\.[0-9]{1,6})?") || new java.math.BigDecimal(usd).signum() <= 0))
            throw new IllegalArgumentException("Бюджет USD должен быть положительным числом.");
        SharedPreferences.Editor edit = prefs.edit();
        if (!p.id.equals("ai_flex") && !p.id.equals("openrouter")) {
            if (prefs.contains("connection." + p.id) && !profile(p.id).encode().equals(p.encode()))
                throw new IllegalStateException("Для изменения адреса создайте отдельное подключение.");
            edit.putString("connection." + p.id, p.encode());
        }
        if (!model.isEmpty()) model = ConnectionProfile.cleanText(model, 256, "model ID");
        edit.putString(modelSlot(p.id), model);
        if (!replacement.isEmpty()) replaceKey(edit, p.id, replacement.trim());
        edit.putInt("readTimeout." + p.id, validTimeout(timeout)).putInt("fallbackContext." + p.id, context).putInt("maxCalls." + p.id, calls).putInt("maxMinutes." + p.id, minutes)
                .putInt("maxOutput." + p.id, output).putString("maxUsd." + p.id, usd);
        if (newHeaders != null) {
            org.json.JSONObject headers = parseHeaders(newHeaders);
            if (headers.length() == 0) edit.remove("headers." + p.id);
            else edit.putString("headers." + p.id, encrypt(headers.toString()));
            edit.putString("credential_epoch." + p.id, java.util.UUID.randomUUID().toString()).remove("catalog." + p.id);
        }
        if (activate) edit.putString("ai_provider", p.id);
        checked(edit);
    }

    static org.json.JSONObject parseHeaders(String block) throws org.json.JSONException {
        org.json.JSONObject headers = new org.json.JSONObject();
        if (block.length() > 8192) throw new IllegalArgumentException("Слишком большие заголовки.");
        for (String line : block.split("\\n")) {
            if (line.trim().isEmpty()) continue;
            int split = line.indexOf(':');
            if (split < 1) throw new IllegalArgumentException("Укажите заголовок в формате Name: value.");
            String name = line.substring(0,split).trim().toLowerCase(java.util.Locale.ROOT);
            String value = line.substring(split+1).trim();
            if ((!name.startsWith("x-") && !name.startsWith("openai-") && !name.equals("anthropic-beta"))
                    || !name.matches("[a-z][a-z0-9-]{0,62}") || name.equals("x-api-key") || name.equals("x-goog-api-key")
                    || name.startsWith("x-forwarded-") || name.equals("x-http-method-override") || name.equals("x-original-url")
                    || value.isEmpty() || value.length() > 2048 || value.chars().anyMatch(c -> c < 32 || c >= 127)
                    || headers.has(name) || headers.length() >= 8)
                throw new IllegalArgumentException("Разрешены до 8 разных дополнительных заголовков X-*, OpenAI-* или anthropic-beta.");
            headers.put(name,value);
        }
        return headers;
    }

    private org.json.JSONObject headers(String id) throws Exception {
        String packed = prefs.getString("headers." + id, "");
        return packed.isEmpty() ? new org.json.JSONObject() : new org.json.JSONObject(decrypt(packed));
    }

    void applyHeaders(ConnectionProfile profile, java.net.HttpURLConnection connection) throws Exception {
        java.net.URL target = connection.getURL(), origin = new java.net.URL(profile.baseUrl);
        int targetPort = target.getPort() < 0 ? target.getDefaultPort() : target.getPort();
        int originPort = origin.getPort() < 0 ? origin.getDefaultPort() : origin.getPort();
        if (!target.getProtocol().equals(origin.getProtocol()) || !target.getHost().equalsIgnoreCase(origin.getHost())
                || targetPort != originPort || connection.getInstanceFollowRedirects())
            throw new IllegalArgumentException("Получатель заголовков не совпадает с подключением.");
        org.json.JSONObject h = headers(profile.id);
        java.util.Iterator<String> names = h.keys();
        while (names.hasNext()) { String name = names.next(); connection.setRequestProperty(name,h.getString(name)); }
    }

    int maxCalls(String id) { return prefs.getInt("maxCalls." + id, 40); }
    int maxMinutes(String id) { return prefs.getInt("maxMinutes." + id, 30); }
    int maxOutput(String id) { return prefs.getInt("maxOutput." + id, 4096); }
    java.math.BigDecimal maxUsd(String id) {
        String value = prefs.getString("maxUsd." + id, "");
        return value.isEmpty() ? null : new java.math.BigDecimal(value);
    }

    String epoch(String id) { return prefs.getString("credential_epoch." + id, "legacy"); }

    private String evidenceKey(String id, String model, String capability) {
        String upstreams = prefs.getString("route.upstreams." + id, "");
        return "checked." + id + "." + epoch(id) + (upstreams.isEmpty() ? "" : ".routes[" + upstreams + "]")
                + "." + capability + "." + model;
    }

    void markVerified(String id, String model, String capability) {
        checked(prefs.edit().putLong(evidenceKey(id, model, capability), System.currentTimeMillis()));
    }

    boolean unsupportedStreamOptions(String id,String model) {
        return prefs.getBoolean(evidenceKey(id,model,"no_stream_options"),false);
    }

    void noteUnsupportedParameter(String id,String model,String parameter) {
        if ("stream_options".equals(parameter)) checked(prefs.edit().putBoolean(evidenceKey(id,model,"no_stream_options"),true));
        else if ("tools".equals(parameter) || "stream".equals(parameter)) checked(prefs.edit().remove(evidenceKey(id,model,parameter)));
    }

    boolean disabledForModel(String id, String model, String capability) {
        return prefs.getBoolean("modelDisabled." + id + "." + capability + "." + model, false);
    }

    void restrictModel(String id, String model, boolean toolsOff, boolean streamOff) {
        checked(prefs.edit().putBoolean("modelDisabled." + id + ".tools." + model, toolsOff)
                .putBoolean("modelDisabled." + id + ".stream." + model, streamOff));
    }

    boolean verified(String id, String model, String capability) {
        if (disabledForModel(id,model,capability)) return false;
        long age = System.currentTimeMillis() - prefs.getLong(evidenceKey(id, model, capability), 0);
        return age >= 0 && age < java.util.concurrent.TimeUnit.DAYS.toMillis(30);
    }
    boolean streamEnabled(String id, String model) { return verified(id, model, "stream"); }
    boolean toolsVerified(String id, String model) { return verified(id, model, "tools"); }

    String githubProjectIdentity(String project) {
        if (project.isEmpty()) return "no_selected_project";
        return appContext == null ? project : ProjectPermissions.directoryIdentity(appContext, project);
    }

    public boolean hasGitHubToken() { return prefs.contains("github_token"); }

    public void saveGitHubToken(String token) throws Exception {
        String value = token == null ? "" : token.trim();
        SharedPreferences.Editor edit = prefs.edit();
        if (value.isEmpty()) {
            edit.remove("github_token");
        } else {
            GitHubClient.validateToken(value);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            edit.putString("github_token", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
                    Base64.encodeToString(encrypted, Base64.NO_WRAP));
        }
        edit.putString("github.scopeEpoch", java.util.UUID.randomUUID().toString());
        if (!edit.commit()) throw new IllegalStateException("Не удалось сохранить настройки токена GitHub.");
    }

    public String loadGitHubToken() throws Exception {
        String packed = prefs.getString("github_token", "");
        if (packed == null || packed.isEmpty()) return "";
        String[] parts = packed.split(":", 2);
        if (parts.length != 2) throw new IllegalStateException("Не удалось прочитать сохранённый токен GitHub.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128,
                Base64.decode(parts[0], Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    /** Loopback token encrypted with the same AndroidKeystore AES key as API credentials. */
    public void saveBridgeToken(String value) throws Exception {
        if (value == null || value.trim().isEmpty()) {
            prefs.edit().remove("bridge_token").apply();
            return;
        }
        if (!value.trim().matches("[0-9a-f]{48}"))
            throw new IllegalArgumentException("Токен должен содержать 48 символов 0-9/a-f");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] encrypted = cipher.doFinal(value.trim().getBytes(StandardCharsets.UTF_8));
        String packed = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
                Base64.encodeToString(encrypted, Base64.NO_WRAP);
        prefs.edit().putString("bridge_token", packed).apply();
    }

    public String bridgeToken() throws Exception {
        String value = prefs.getString("bridge_token", "");
        if (value == null || value.isEmpty()) return "";
        String[] parts = value.split(":", 2);
        if (parts.length != 2) throw new IllegalStateException("Неверный формат токена");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128,
                Base64.decode(parts[0], Base64.NO_WRAP)));
        return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    public boolean bridgeEnabled() { return prefs.getBoolean("termux_bridge_enabled", false); }
    public void bridgeEnabled(boolean enabled) { prefs.edit().putBoolean("termux_bridge_enabled", enabled).apply(); }

    boolean bridgeAutoStart() { return prefs.getBoolean("termux_bridge_auto_start", false); }
    void bridgeAutoStart(boolean enabled) { prefs.edit().putBoolean("termux_bridge_auto_start", enabled).apply(); }

    /** Explicit opt-in for text writes within the default workspace on a new mission. */
    public boolean autopilotEnabled() { return prefs.getBoolean("autopilot_enabled", false); }
    public void autopilotEnabled(boolean enabled) {
        prefs.edit().putBoolean("autopilot_enabled", enabled).apply();
    }

    boolean developerMode() { return prefs.getBoolean("developer_mode", false); }

    void developerMode(boolean enabled) {
        prefs.edit().putBoolean("developer_mode", enabled).apply();
    }

    String developerProject() { return prefs.getString("developer_project", ""); }

    void developerProject(String project) {
        prefs.edit().putString("developer_project", project).apply();
    }

    String[] exportSecrets() {
        try {
            java.util.List<String> values = new java.util.ArrayList<>();
            for (ConnectionProfile profile : profiles()) {
                values.add(loadProviderKey(profile.id));
                org.json.JSONObject h = headers(profile.id);
                java.util.Iterator<String> names = h.keys();
                while (names.hasNext()) values.add(h.getString(names.next()));
            }
            values.add(bridgeToken());
            values.add(loadGitHubToken());
            return values.toArray(new String[0]);
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось проверить ключи приложения перед экспортом.", e);
        }
    }
}
