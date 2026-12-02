package ai.kent.code;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Routes within a single account and its explicitly authorized candidate list. */
final class ModelRouting {
    static final String[] MODES = {"pinned", "quality", "balanced", "economy"};
    static final String[] LABELS = {"Закреплённая модель", "Качество · порядок пользователя", "Баланс", "Экономия"};
    static final class Choice {
        final String model, fallback, reason, binding;
        final boolean automatic;
        Choice(String model, String fallback, String reason, String binding) {
            this(model,fallback,reason,binding,false);
        }
        Choice(String model, String fallback, String reason, String binding, boolean automatic) {
            this.automatic = automatic;
            this.model = model; this.fallback = fallback; this.reason = reason; this.binding = binding;
        }
    }

    static String upstreamList(String raw) {
        if (raw.trim().isEmpty()) return "";
        List<String> providers = new ArrayList<>();
        for (String slug : raw.split("[,\\s]+")) {
            if (!slug.matches("[a-z0-9][a-z0-9._-]{0,80}(/[a-z0-9][a-z0-9._-]{0,80}){0,3}") || providers.size() >= 16)
                throw new IllegalArgumentException("Проверьте slugs upstream. Можно указать до 16 имён через запятую.");
            if (!providers.contains(slug)) providers.add(slug);
        }
        return String.join(",", providers);
    }

    static void applyUpstream(ConnectionProfile p, JSONObject body) throws JSONException {
        if (!p.kind.equals("openrouter") || p.upstreams.isEmpty()) return;
        JSONArray allowed = new JSONArray(Arrays.asList(p.upstreams.split(",")));
        body.put("provider", new JSONObject().put("only", allowed).put("order", allowed)
                .put("allow_fallbacks", false).put("require_parameters", true));
    }

    static Map<String,Long> candidates(String input) {
        Map<String,Long> allowed = new LinkedHashMap<>();
        for (String line : input.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] parts = line.trim().split("\\s*\\|\\s*", -1);
            String name = ConnectionProfile.cleanText(parts[0], 256, "model ID");
            long context = -1;
            if (parts.length > 1) {
                if (parts.length != 2 || !parts[1].matches("[1-9][0-9]{1,8}"))
                    throw new IllegalArgumentException("После | укажите длину общего контекста в токенах.");
                context = Long.parseLong(parts[1]);
            }
            if (allowed.containsKey(name) || allowed.size() >= 32)
                throw new IllegalArgumentException("Укажите до 32 разных моделей.");
            allowed.put(name,context);
        }
        return allowed;
    }

    static String mode(SecureKeyStore keys, String id) {
        return keys.prefs.getString("route.mode." + id, "pinned");
    }

    static String binding(ConnectionProfile p, SecureKeyStore keys) {
        return p.baseUrl + "\n" + p.dialect + "\n" + keys.epoch(p.id) + "\n" + p.upstreams;
    }

    static void requireSameAccount(MissionStore.Mission mission, ConnectionProfile profile, SecureKeyStore keys) {
        if (!mission.routeBinding.isEmpty() && !mission.routeBinding.equals(binding(profile, keys)))
            throw new IllegalStateException("Адрес, ключ или список получателей задачи изменился. Создайте новую задачу для этого подключения.");
        if (mission.routeBinding.isEmpty() && (!profile.upstreams.isEmpty() || !"legacy".equals(keys.epoch(profile.id))))
            throw new IllegalStateException("У старой задачи отсутствует подтверждение для изменённого подключения. Создайте новую задачу.");
    }

    static Choice choose(SecureKeyStore keys, String id, String prompt, boolean agent) {
        ConnectionProfile p = keys.profile(id);
        String mode = mode(keys,id);
        String binding = binding(p,keys);
        if (mode.equals("pinned")) {
            String model = keys.modelFor(id);
            if (model.isEmpty()) throw new IllegalStateException("Выберите модель в настройках подключения.");
            return new Choice(model, "", "Закреплена пользователем · " + p.name + " · " + model, binding);
        }
        long input = prompt.getBytes(StandardCharsets.UTF_8).length + (agent ? 24_000L : 4_000L);
        ModelCatalog.Result catalog = ModelCatalog.cached(keys,id);
        List<Candidate> options = new ArrayList<>();
        for (Map.Entry<String, Long> row : candidates(keys.prefs.getString("route.models." + id, "")).entrySet()) {
            String model = row.getKey();
            ModelCatalog.Entry e = catalog.find(model);
            if (e == null || catalog.stale() || e.retired || !keys.verified(id,model,agent ? "tools" : "text")) continue;
            if (!textModality(e.inputs) || !textModality(e.outputs) || (agent && Boolean.FALSE.equals(e.caps.opt("tools")))) continue;
            if (!fits(e,row.getValue(),input,keys.maxOutput(id))) continue;
            BigDecimal estimate = cost(e,input,keys.maxOutput(id));
            BigDecimal cap = keys.maxUsd(id);
            if (cap != null) {
                // Use the same context-based conservative reserve as the billable request path.
                BigDecimal reserve = e.context > 0 ? cost(e,e.context,keys.maxOutput(id)) : null;
                if (reserve == null || reserve.compareTo(cap) > 0) continue;
            }
            options.add(new Candidate(model, estimate));
        }
        if (options.isEmpty()) throw new IllegalStateException("Нет разрешённой модели с актуальным каталогом, проверкой, подходящим контекстом и бюджетом.");
        rank(options,mode);
        String fallback = keys.prefs.getBoolean("route.fallback." + id,false) && options.size() > 1 ? options.get(1).model : "";
        String reason = p.name + " · " + options.get(0).model + " · " + (agent ? "tools проверены" : "текст проверен")
                + ", контекст подходит, " + (options.get(0).price == null ? "цена неизвестна" : "цена из каталога")
                + " · " + LABELS[Arrays.asList(MODES).indexOf(mode)];
        return new Choice(options.get(0).model, fallback, reason, binding, true);
    }

    static void validateAutoRequest(SecureKeyStore keys, MissionStore.Mission m, JSONArray messages, JSONArray tools, int maxOutput) {
        if (!m.autoRouted) return;
        Map<String,Long> list = candidates(keys.prefs.getString("route.models." + m.provider, ""));
        ModelCatalog.Result catalog = ModelCatalog.cached(keys,m.provider);
        ModelCatalog.Entry e = catalog.find(m.model);
        if (!list.containsKey(m.model) || catalog.stale() || e == null || e.retired
                || !keys.verified(m.provider,m.model,tools.length() > 0 ? "tools" : "text"))
            throw new IllegalStateException("Нет действующего разрешения, каталога или проверки для модели этой задачи.");
        // UTF-8 bytes give a deliberately conservative local estimate for text and tool schemas.
        long tokens = (long)messages.toString().getBytes(StandardCharsets.UTF_8).length
                + tools.toString().getBytes(StandardCharsets.UTF_8).length + 128;
        if (!fits(e,list.get(m.model),tokens,maxOutput))
            throw new IllegalStateException("Текущая история и резерв ответа превышают доступный контекст модели.");
    }

    static final class Candidate {
        final String model;
        final BigDecimal price;
        Candidate(String model, BigDecimal price) { this.model=model; this.price=price; }
    }

    static void rank(List<Candidate> options, String mode) {
        if (mode.equals("quality")) return;
        if (!mode.equals("economy") && !mode.equals("balanced")) throw new IllegalStateException("Некорректный режим выбора модели.");
        BigDecimal lowest=null;
        for (Candidate c : options) if (c.price!=null && (lowest==null || c.price.compareTo(lowest)<0)) lowest=c.price;
        if (lowest == null) return;
        BigDecimal limit = lowest.multiply(new BigDecimal("1.25"));
        // TimSort is stable. Preserve user order among equal or sufficiently close estimates.
        Collections.sort(options, (a,b) -> {
            if (a.price == null || b.price == null) return a.price == b.price ? 0 : a.price == null ? 1 : -1;
            if (mode.equals("balanced") && a.price.compareTo(limit)<=0 && b.price.compareTo(limit)<=0) return 0;
            return a.price.compareTo(b.price);
        });
    }

    static BigDecimal cost(ModelCatalog.Entry e, long input, int output) {
        if (e.inputPrice == null || e.outputPrice == null) return null;
        return e.inputPrice.multiply(BigDecimal.valueOf(input)).add(e.outputPrice.multiply(BigDecimal.valueOf(output)))
                .add(e.requestPrice == null ? BigDecimal.ZERO : e.requestPrice);
    }

    static boolean fits(ModelCatalog.Entry e, long configured, long input, int output) {
        if (e.output > 0 && e.output < output) return false;
        long whole = e.runtimeContext > 0 ? e.runtimeContext : e.context;
        if (configured > 0) whole = whole > 0 ? Math.min(configured, whole) : configured;
        if (e.input > 0 && e.input < input) return false;
        if (whole > 0) return input <= whole - output;
        return e.input >= input && e.output >= output;
    }

    private static boolean textModality(JSONArray values) {
        if (values == null) return true;
        for (int i=0; i<values.length(); i++) if ("text".equals(values.opt(i))) return true;
        return false;
    }
}
