package io.ontomato.plugins.identity.wecom;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.ontomato.dataengine.identity.spi.DirectorySnapshot.AbsencePolicy;

/** Validated configuration for the WeCom self-built app identity plugin. */
record WeComConfig(
        String corpId,
        String agentId,
        String secret,
        String apiBaseUrl,
        String webLoginBaseUrl,
        String oauthBaseUrl,
        int connectTimeoutMs,
        int readTimeoutMs,
        LoginCodeCase loginCodeCase,
        List<String> rootOrgPath,
        boolean includeRootDepartment,
        AbsencePolicy absencePolicy,
        String domainHint) {

    static final String DEFAULT_API_BASE_URL = "https://qyapi.weixin.qq.com";
    static final String DEFAULT_WEB_LOGIN_BASE_URL = "https://login.work.weixin.qq.com";
    static final String DEFAULT_OAUTH_BASE_URL = "https://open.weixin.qq.com";
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 3000;
    static final int DEFAULT_READ_TIMEOUT_MS = 5000;

    enum LoginCodeCase {
        PRESERVE,
        LOWER
    }

    static WeComConfig fromSettings(Map<String, Object> settings) {
        if (settings == null) {
            throw new IllegalArgumentException("WeCom settings are required");
        }
        String corpId = requiredString(settings, "corpId");
        String agentId = requiredAgentId(settings);
        String secret = requiredString(settings, "secret");

        String apiBaseUrl = normalizeBaseUrl(optionalString(settings, "apiBaseUrl"), DEFAULT_API_BASE_URL, "apiBaseUrl");
        String webLoginBaseUrl = normalizeBaseUrl(optionalString(settings, "webLoginBaseUrl"),
                DEFAULT_WEB_LOGIN_BASE_URL, "webLoginBaseUrl");
        String oauthBaseUrl = normalizeBaseUrl(optionalString(settings, "oauthBaseUrl"),
                DEFAULT_OAUTH_BASE_URL, "oauthBaseUrl");

        int connectTimeoutMs = positiveInt(settings, "connectTimeoutMs", DEFAULT_CONNECT_TIMEOUT_MS);
        int readTimeoutMs = positiveInt(settings, "readTimeoutMs", DEFAULT_READ_TIMEOUT_MS);
        LoginCodeCase loginCodeCase = parseLoginCodeCase(optionalString(settings, "loginCodeCase"));
        List<String> rootOrgPath = parseRootOrgPath(settings.get("rootOrgPath"));
        boolean includeRootDepartment = booleanValue(settings, "includeRootDepartment", false);
        AbsencePolicy absencePolicy = parseAbsencePolicy(optionalString(settings, "absencePolicy"));
        String domainHint = optionalString(settings, "domainHint");

        return new WeComConfig(
                corpId,
                agentId,
                secret,
                apiBaseUrl,
                webLoginBaseUrl,
                oauthBaseUrl,
                connectTimeoutMs,
                readTimeoutMs,
                loginCodeCase,
                rootOrgPath,
                includeRootDepartment,
                absencePolicy,
                domainHint);
    }

    String normalizeLoginCode(String rawUserId) {
        String trimmed = rawUserId.trim();
        return loginCodeCase == LoginCodeCase.LOWER ? trimmed.toLowerCase(Locale.ROOT) : trimmed;
    }

    private static String requiredString(Map<String, Object> settings, String key) {
        String value = optionalString(settings, key);
        if (value == null) {
            throw new IllegalArgumentException("WeCom setting '" + key + "' is required");
        }
        return value;
    }

    private static String requiredAgentId(Map<String, Object> settings) {
        Object raw = settings.get("agentId");
        if (raw instanceof Number number) {
            long id = number.longValue();
            if (id <= 0 || id != number.doubleValue()) {
                throw new IllegalArgumentException("WeCom setting 'agentId' must be a positive integer");
            }
            return Long.toString(id);
        }
        if (raw instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.matches("^[1-9][0-9]*$")) {
                try {
                    long id = Long.parseLong(trimmed);
                    if (id > 0) {
                        return Long.toString(id);
                    }
                } catch (NumberFormatException ignored) {
                    // Fall through to validation error.
                }
            }
        }
        throw new IllegalArgumentException("WeCom setting 'agentId' must be a positive integer");
    }

    private static String optionalString(Map<String, Object> settings, String key) {
        Object raw = settings.get(key);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String text)) {
            throw new IllegalArgumentException("WeCom setting '" + key + "' must be a string");
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String normalizeBaseUrl(String raw, String fallback, String key) {
        String value = raw == null ? fallback : raw;
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("WeCom setting '" + key + "' must be a valid https URL", e);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("WeCom setting '" + key + "' must be an https base URL without userinfo, query, or fragment");
        }
        if ("http".equalsIgnoreCase(scheme)) {
            if (!isLoopbackHost(host)) {
                throw new IllegalArgumentException("WeCom setting '" + key + "' must use https for non-loopback hosts");
            }
        } else if (!"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("WeCom setting '" + key + "' must use https");
        }
        return value.replaceAll("/+$", "");
    }

    private static boolean isLoopbackHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(normalized)
                || "127.0.0.1".equals(normalized)
                || "::1".equals(normalized)
                || "[::1]".equals(normalized);
    }

    private static int positiveInt(Map<String, Object> settings, String key, int fallback) {
        Object raw = settings.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number number) {
            int value = number.intValue();
            if (value > 0 && value == number.doubleValue()) {
                return value;
            }
        } else if (raw instanceof String text) {
            try {
                int value = Integer.parseInt(text.trim());
                if (value > 0) {
                    return value;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to validation error.
            }
        }
        throw new IllegalArgumentException("WeCom setting '" + key + "' must be a positive integer");
    }

    private static boolean booleanValue(Map<String, Object> settings, String key, boolean fallback) {
        Object raw = settings.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw instanceof String text) {
            String normalized = text.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(normalized)) {
                return true;
            }
            if ("false".equals(normalized)) {
                return false;
            }
        }
        throw new IllegalArgumentException("WeCom setting '" + key + "' must be a boolean");
    }

    private static LoginCodeCase parseLoginCodeCase(String raw) {
        if (raw == null) {
            return LoginCodeCase.LOWER;
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "preserve" -> LoginCodeCase.PRESERVE;
            case "lower" -> LoginCodeCase.LOWER;
            default -> throw new IllegalArgumentException(
                    "WeCom setting 'loginCodeCase' must be 'preserve' or 'lower'");
        };
    }

    private static AbsencePolicy parseAbsencePolicy(String raw) {
        if (raw == null) {
            return AbsencePolicy.REVOKE_DOMAIN;
        }
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "revoke_domain" -> AbsencePolicy.REVOKE_DOMAIN;
            case "ignore" -> AbsencePolicy.IGNORE;
            default -> throw new IllegalArgumentException(
                    "WeCom setting 'absencePolicy' must be 'revoke_domain' or 'ignore'");
        };
    }

    private static List<String> parseRootOrgPath(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> items)) {
            throw new IllegalArgumentException("WeCom setting 'rootOrgPath' must be a list of non-blank strings");
        }
        List<String> segments = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException("WeCom setting 'rootOrgPath' entries must be non-blank strings");
            }
            segments.add(text.trim());
        }
        return List.copyOf(segments);
    }
}
