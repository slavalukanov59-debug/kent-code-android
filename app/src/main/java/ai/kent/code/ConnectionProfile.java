package ai.kent.code;

import java.net.URI;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/** Identity and immutable destination. Credentials live in a separate Keystore-backed slot. */
final class ConnectionProfile {
    static final String[] KINDS = {"ai_flex", "openrouter", "openai", "anthropic", "gemini", "custom", "ollama", "lmstudio"};
    static final String[] LABELS = {"AI-FLEX", "OpenRouter", "OpenAI", "Anthropic", "Gemini", "Свой API", "Ollama", "LM Studio"};
    private static final String[] BASES = {"https://ai-flex.online/v1", "https://openrouter.ai/api/v1",
            "https://api.openai.com/v1", "https://api.anthropic.com/v1", "https://generativelanguage.googleapis.com/v1beta",
            "", "http://127.0.0.1:11434", "http://127.0.0.1:1234/v1"};
    private static final String[] DIALECTS = {"chat", "chat", "responses", "anthropic", "gemini", "chat", "ollama", "chat"};
    final String id, name, kind, dialect, baseUrl, upstreams;
    final long createdAt;

    private ConnectionProfile(String id, String name, String kind, String dialect, String base, long createdAt) {
        this(id, name, kind, dialect, base, createdAt, "");
    }

    private ConnectionProfile(String id, String name, String kind, String dialect, String base, long createdAt, String upstreams) {
        this.upstreams = upstreams;
        if (!id.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("Некорректный ID подключения.");
        int index = index(kind);
        if (!dialect.equals(DIALECTS[index]) && !(kind.equals("openai") && dialect.equals("chat"))
                && !(kind.equals("custom") && (dialect.equals("responses") || dialect.equals("anthropic") || dialect.equals("gemini"))))
            throw new IllegalArgumentException("Несовместимый протокол.");
        this.id = id;
        this.name = cleanText(name, 100, "название подключения");
        this.kind = kind;
        this.dialect = dialect;
        this.baseUrl = normalize(base, dialect, kind);
        if (index < 5 && !baseUrl.equals(BASES[index]))
            throw new IllegalArgumentException("Для другого адреса создайте «Свой API».");
        this.createdAt = createdAt;
    }

    ConnectionProfile withUpstreams(String allowed) {
        if (allowed.isEmpty()) return this;
        if (!kind.equals("openrouter")) throw new IllegalStateException("Маршрут upstream доступен только на OpenRouter.");
        return new ConnectionProfile(id,name,kind,dialect,baseUrl,createdAt,ModelRouting.upstreamList(allowed));
    }

    static ConnectionProfile builtin(String id) {
        int i = index(id);
        return new ConnectionProfile(id, LABELS[i], id, DIALECTS[i], BASES[i], 0);
    }

    static String defaultBase(String kind) { return BASES[index(kind)]; }
    static String defaultDialect(String kind) { return DIALECTS[index(kind)]; }

    static ConnectionProfile create(String name, String kind, String dialect, String url) {
        return new ConnectionProfile(UUID.randomUUID().toString(), name, kind, dialect, url, System.currentTimeMillis());
    }

    static ConnectionProfile decode(String id, String json) throws JSONException {
        JSONObject data = new JSONObject(json);
        return new ConnectionProfile(id, data.getString("name"), data.getString("kind"), data.getString("dialect"),
                data.getString("baseUrl"), data.getLong("createdAt"));
    }

    String encode() throws JSONException {
        return new JSONObject().put("schema", 1).put("name", name).put("kind", kind).put("dialect", dialect)
                .put("baseUrl", baseUrl).put("createdAt", createdAt).toString();
    }

    private static int index(String kind) {
        for (int i = 0; i < KINDS.length; i++) if (KINDS[i].equals(kind)) return i;
        throw new IllegalArgumentException("Неизвестный тип подключения.");
    }

    static String cleanText(String value, int max, String field) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty() || text.length() > max || text.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Проверьте " + field + ".");
        return text;
    }

    static String normalize(String value, String dialect, String kind) {
        try {
            URI u = new URI(cleanText(value, 2048, "адрес API"));
            String host = u.getHost();
            if (host == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null
                    || u.getPort() > 65535 || u.getPort() == 0) throw new IllegalArgumentException();
            host = host.toLowerCase(Locale.ROOT);
            boolean loopback = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]");
            boolean localKind = kind.equals("ollama") || kind.equals("lmstudio") || kind.equals("custom");
            if (!"https".equals(u.getScheme()) && !("http".equals(u.getScheme()) && loopback && localKind))
                throw new IllegalArgumentException("Используйте HTTPS. HTTP доступен только на этом устройстве.");
            String path = u.getRawPath();
            if (!path.equals(u.normalize().getRawPath()) || path.contains("//") || path.contains("%") || path.contains("\\"))
                throw new IllegalArgumentException();
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            if (path.isEmpty() && !dialect.equals("ollama")) path = dialect.equals("gemini") ? "/v1beta" : "/v1";
            return new URI(u.getScheme(), null, host, u.getPort(), path, null, null).toASCIIString();
        } catch (Exception e) {
            throw new IllegalArgumentException("Проверьте базовый URL API. Нужен HTTPS или локальный HTTP, без ключей и параметров.");
        }
    }

    boolean keyOptional() { return kind.equals("custom") || kind.equals("ollama") || kind.equals("lmstudio"); }
    @Override public String toString() { return name; }
}
