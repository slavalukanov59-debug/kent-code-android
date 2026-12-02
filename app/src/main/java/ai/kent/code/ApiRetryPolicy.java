package ai.kent.code;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Conservative retry policy for transient HTTP errors.
 * A timed-out POST is NOT retried automatically: it might have reached
 * the provider and already incurred billing.
 */
public final class ApiRetryPolicy {
    private ApiRetryPolicy() {}

    public static final int MAX_ATTEMPTS = 2;

    public static boolean isTransient(int status) {
        return status == 429 || status == 500 || status == 502 ||
                status == 503 || status == 504 || status == 529;
    }

    public static long waitMillis(int attemptNumber) {
        long ceiling = Math.min(10_000L, 2500L * Math.max(1, attemptNumber));
        return java.util.concurrent.ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1);
    }

    static long retryAfterMillis(String header, long now) {
        if (header == null || header.length() > 128) return 0;
        String value = header.trim();
        try {
            return Math.max(0L, Math.multiplyExact(Long.parseLong(value), 1000L));
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        } catch (NumberFormatException ignored) {
            try {
                return Math.max(0L, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli() - now);
            } catch (java.time.DateTimeException | ArithmeticException e) {
                return 0;
            }
        }
    }

    static boolean shouldRetry(int status, String code) {
        return !billing(code) && isTransient(status);
    }

    static String description(int status, String code) {
        if (status == 402 || billing(code)) return "Лимит оплаты или кредиты исчерпаны. Проверьте аккаунт провайдера.";
        if (status == 401) return "Endpoint отклонил API-ключ (HTTP 401). Проверьте подключение и ключ.";
        if (status == 403) return "Доступ запрещён (HTTP 403). Проверьте права ключа на эту модель и ресурс.";
        if (status == 413 || "context_length_exceeded".equals(code) || "context_window_exceeded".equals(code))
            return "Запрос превышает предел контекста или размера. Сократите цель или предел рабочего окна и сохраните место для ответа.";
        if ("unsupported_parameter".equals(code) || "unsupported_value".equals(code))
            return "API отклонил параметр. Проверьте параметры выбранной модели и протокол подключения.";
        if (status == 404 && ("model_not_found".equals(code) || "model_not_available".equals(code)))
            return "Модель с выбранным ID недоступна (HTTP 404). Проверьте model ID и права этого ключа.";
        if (status == 404) return "API не нашёл ресурс по указанному адресу (HTTP 404). Проверьте базовый URL и протокол.";
        if (status == 429) return "Провайдер ограничил частоту запросов (HTTP 429). Продолжите позже.";
        if (status == 400 || status == 404 || status == 422) return "Проверьте модель и формат запроса (HTTP " + status + ").";
        if (status >= 300 && status < 400) return "Провайдер вернул перенаправление (HTTP " + status + ").";
        if (status == 200) return "Провайдер вернул ошибку в теле ответа.";
        return "Сбой запроса к провайдеру (HTTP " + status + ").";
    }

    static String networkDescription(Throwable error) {
        if (error instanceof javax.net.ssl.SSLException || error instanceof java.security.cert.CertificateException)
            return "Ошибка TLS. Проверьте сертификат сервера, имя узла и дату на устройстве.";
        if (error instanceof java.net.UnknownHostException) return "DNS не смог определить адрес сервера. Проверьте адрес и сеть.";
        if (error instanceof java.net.NoRouteToHostException || error instanceof java.net.ConnectException)
            return "Соединение с сервером недоступно. Проверьте сеть и доступность выбранного адреса.";
        return "";
    }

    private static boolean billing(String code) {
        String value = code == null ? "" : code.toLowerCase(Locale.ROOT);
        return value.equals("402") || value.contains("insufficient_quota") ||
                value.contains("insufficient_credit") || value.contains("billing") ||
                value.equals("payment_required");
    }
}
