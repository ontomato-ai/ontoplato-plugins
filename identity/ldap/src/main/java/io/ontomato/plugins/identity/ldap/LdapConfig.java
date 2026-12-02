package io.ontomato.plugins.identity.ldap;

import java.util.Locale;
import java.util.Map;

/** Parsed settings for the standard LDAP/LDAPS password plugin. */
record LdapConfig(
        String url,
        String userDn,
        String searchBase,
        String searchFilter,
        String bindDn,
        String bindPassword,
        String displayNameAttr,
        String emailAttr,
        int connectTimeoutMs,
        int readTimeoutMs,
        boolean tlsRejectUnauthorized) {

    static final String USERNAME_PLACEHOLDER = "${username}";
    static final int DEFAULT_TIMEOUT_MS = 5000;

    boolean isSearchMode() {
        return !searchBase.isEmpty();
    }

    boolean isLdaps() {
        return url.toLowerCase(Locale.ROOT).startsWith("ldaps://");
    }

    static LdapConfig fromSettings(Map<String, Object> settings) {
        if (settings == null) {
            throw new IllegalArgumentException("LDAP plugin settings are required");
        }
        String url = stringValue(settings, "url");
        if (url.isEmpty()) {
            throw new IllegalArgumentException("settings.url is required");
        }
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        if (!lowerUrl.startsWith("ldap://") && !lowerUrl.startsWith("ldaps://")) {
            throw new IllegalArgumentException("settings.url must start with ldap:// or ldaps://");
        }

        String userDn = stringValue(settings, "userDn");
        String searchBase = stringValue(settings, "searchBase");
        String searchFilter = stringValue(settings, "searchFilter");
        String bindDn = stringValue(settings, "bindDn");
        String bindPassword = rawStringValue(settings, "bindPassword");

        boolean hasSearch = !searchBase.isEmpty() || !searchFilter.isEmpty();
        if (hasSearch) {
            if (searchBase.isEmpty() || searchFilter.isEmpty()) {
                throw new IllegalArgumentException("settings.searchBase and settings.searchFilter must both be set");
            }
            if (!searchFilter.contains(USERNAME_PLACEHOLDER)) {
                throw new IllegalArgumentException("settings.searchFilter must contain ${username}");
            }
            if (bindDn.isEmpty() || bindPassword.isEmpty()) {
                throw new IllegalArgumentException("settings.bindDn and settings.bindPassword are required in search mode");
            }
        } else {
            if (userDn.isEmpty() || !userDn.contains(USERNAME_PLACEHOLDER)) {
                throw new IllegalArgumentException(
                        "Either settings.userDn (containing ${username}) or settings.searchBase + settings.searchFilter is required");
            }
        }

        String displayNameAttr = stringValue(settings, "displayNameAttr");
        if (displayNameAttr.isEmpty()) {
            displayNameAttr = "cn";
        }
        String emailAttr = stringValue(settings, "emailAttr");
        if (emailAttr.isEmpty()) {
            emailAttr = "mail";
        }

        int defaultTimeout = positiveInt(settings, "timeoutMs", DEFAULT_TIMEOUT_MS);
        int connectTimeoutMs = positiveInt(settings, "connectTimeoutMs", defaultTimeout);
        int readTimeoutMs = positiveInt(settings, "readTimeoutMs", defaultTimeout);
        boolean tlsRejectUnauthorized = booleanValue(settings, "tlsRejectUnauthorized", true);

        return new LdapConfig(
                url,
                userDn,
                searchBase,
                searchFilter,
                bindDn,
                bindPassword,
                displayNameAttr,
                emailAttr,
                connectTimeoutMs,
                readTimeoutMs,
                tlsRejectUnauthorized);
    }

    private static String stringValue(Map<String, Object> settings, String key) {
        return rawStringValue(settings, key).trim();
    }

    private static String rawStringValue(Map<String, Object> settings, String key) {
        Object raw = settings.get(key);
        if (raw == null) {
            return "";
        }
        if (!(raw instanceof String value)) {
            throw new IllegalArgumentException("settings." + key + " must be a string");
        }
        return value;
    }

    private static int positiveInt(Map<String, Object> settings, String key, int defaultValue) {
        Object raw = settings.get(key);
        if (raw == null) {
            return defaultValue;
        }
        int parsed;
        if (raw instanceof Number number) {
            double d = number.doubleValue();
            if (d != Math.rint(d) || d <= 0 || d > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("settings." + key + " must be a positive integer");
            }
            parsed = number.intValue();
        } else if (raw instanceof String text && !text.isBlank()) {
            try {
                parsed = Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("settings." + key + " must be a positive integer", e);
            }
        } else {
            throw new IllegalArgumentException("settings." + key + " must be a positive integer");
        }
        if (parsed <= 0) {
            throw new IllegalArgumentException("settings." + key + " must be a positive integer");
        }
        return parsed;
    }

    private static boolean booleanValue(Map<String, Object> settings, String key, boolean defaultValue) {
        Object raw = settings.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw instanceof String text) {
            String trimmed = text.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed)) {
                return true;
            }
            if ("false".equals(trimmed)) {
                return false;
            }
        }
        throw new IllegalArgumentException("settings." + key + " must be a boolean");
    }
}
