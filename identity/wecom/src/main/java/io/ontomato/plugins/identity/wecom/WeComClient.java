package io.ontomato.plugins.identity.wecom;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;

/**
 * Thread-safe WeCom self-built app HTTP client with instance-scoped access token caching.
 * Validates external JSON response boundaries strictly and never includes credentials,
 * access tokens, or raw upstream errmsg text in exception messages.
 */
final class WeComClient implements AutoCloseable {

    private static final int ERRCODE_INVALID_TOKEN = 40014;
    private static final int ERRCODE_EXPIRED_TOKEN = 42001;
    private static final int ERRCODE_INVALID_CODE = 40029;
    static final int ERRCODE_INVALID_TAG_ID = 40068;
    static final int ERRCODE_INVALID_TAG_MEMBER = 40070;
    static final int ERRCODE_DEPARTMENT_NOT_FOUND = 60003;
    static final int ERRCODE_NO_PRIVILEGE = 60011;
    static final int ERRCODE_USER_NOT_FOUND = 60111;
    private static final int MAX_TARGET_ID_CODE_POINTS = 64;

    private static final int STATUS_ACTIVE = 1;
    private static final int STATUS_DISABLED = 2;
    private static final int STATUS_UNACTIVATED = 4;
    private static final int STATUS_DEPARTED = 5;

    record WeComDepartment(long id, String name, long parentId, long order) {}

    record WeComUser(String userId, String name, int status, List<Long> departmentIds) {
        boolean isInactive() {
            return status == STATUS_DISABLED || status == STATUS_DEPARTED;
        }
    }

    record WeComAgentScope(List<String> allowUserIds, List<Long> allowPartyIds, List<Long> allowTagIds) {}

    record WeComTagMembers(List<String> userIds, List<Long> partyIds) {}

    static final class WeComApiException extends IOException {
        private final int errCode;

        WeComApiException(String operation, int errCode) {
            super("WeCom " + operation + " failed (errcode=" + errCode + ")");
            this.errCode = errCode;
        }

        int errCode() {
            return errCode;
        }

        boolean isMemberScopeError() {
            return errCode == ERRCODE_NO_PRIVILEGE || errCode == ERRCODE_USER_NOT_FOUND;
        }

        boolean isTagScopeError() {
            return errCode == ERRCODE_INVALID_TAG_ID
                    || errCode == ERRCODE_INVALID_TAG_MEMBER
                    || errCode == ERRCODE_NO_PRIVILEGE;
        }

        boolean isDepartmentScopeError() {
            return errCode == ERRCODE_DEPARTMENT_NOT_FOUND || errCode == ERRCODE_NO_PRIVILEGE;
        }
    }

    private record CachedToken(String value, Instant expiresAt) {}

    private final WeComConfig config;
    private final Clock clock;
    private final HttpClient httpClient;
    private final Object tokenLock = new Object();
    private volatile CachedToken cachedToken;

    WeComClient(WeComConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Exchanges an OAuth2 / Web Login code for an internal enterprise member userid. */
    Optional<String> getUserIdentityByCode(String code) throws IOException, InterruptedException {
        JsonObject body = getWithToken("auth/getuserinfo", "/cgi-bin/auth/getuserinfo",
                "code=" + encode(code));
        int errCode = requiredIntField(body, "errcode", "auth/getuserinfo");
        if (errCode == ERRCODE_INVALID_CODE) {
            return Optional.empty();
        }
        if (errCode != 0) {
            throw new WeComApiException("auth/getuserinfo", errCode);
        }
        String userId = optionalStringField(body, "userid", "auth/getuserinfo");
        return userId == null ? Optional.empty() : Optional.of(userId);
    }

    /** Reads a member for login admission; returns empty when outside the app's visible range (60011) or not found (60111). */
    Optional<WeComUser> getUserForLogin(String userId) throws IOException, InterruptedException {
        JsonObject body = getWithToken("user/get", "/cgi-bin/user/get",
                "userid=" + encode(userId));
        int errCode = requiredIntField(body, "errcode", "user/get");
        if (errCode == ERRCODE_NO_PRIVILEGE || errCode == ERRCODE_USER_NOT_FOUND) {
            return Optional.empty();
        }
        if (errCode != 0) {
            throw new WeComApiException("user/get", errCode);
        }
        return Optional.of(parseUser(body, "user/get"));
    }

    /** Reads an explicitly authorized member during directory verification; any non-zero errcode (including 60011/60111) fails fast. */
    WeComUser requireUser(String userId) throws IOException, InterruptedException {
        String operation = "user/get (userid=" + safeTargetId(userId) + ")";
        JsonObject body = getWithToken(operation, "/cgi-bin/user/get",
                "userid=" + encode(userId));
        int errCode = requiredIntField(body, "errcode", operation);
        if (errCode != 0) {
            throw new WeComApiException(operation, errCode);
        }
        return parseUser(body, operation);
    }

    /** Reads the self-built app's configured visible-range users, departments, and tags via agent/get. */
    WeComAgentScope getAgentVisibleScope(String agentId) throws IOException, InterruptedException {
        String safeAgentId = safeTargetId(agentId);
        String operation = "agent/get (agentid=" + safeAgentId + ")";
        JsonObject body = getWithToken(operation, "/cgi-bin/agent/get",
                "agentid=" + encode(agentId));
        int errCode = requiredIntField(body, "errcode", operation);
        if (errCode != 0) {
            throw new WeComApiException(operation, errCode);
        }
        long returnedAgentId = requiredPositiveLongField(body, "agentid", operation);
        if (!Long.toString(returnedAgentId).equals(agentId)) {
            throw new IOException("WeCom " + operation + " response 'agentid' (" + returnedAgentId
                    + ") does not match requested agent (" + safeAgentId + ")");
        }

        List<String> allowUserIds = new ArrayList<>();
        JsonObject allowUserInfos = optionalObjectField(body, "allow_userinfos", operation);
        JsonArray users = allowUserInfos == null ? null : optionalArrayField(allowUserInfos, "user", operation);
        if (users != null) {
            for (JsonElement element : users) {
                JsonObject userObj = requireObject(element, operation + " allow_userinfos.user item");
                allowUserIds.add(requiredStringField(userObj, "userid", operation));
            }
        }

        List<Long> allowPartyIds = new ArrayList<>();
        JsonObject allowPartys = optionalObjectField(body, "allow_partys", operation);
        JsonArray partyIds = allowPartys == null ? null : optionalArrayField(allowPartys, "partyid", operation);
        if (partyIds != null) {
            for (JsonElement element : partyIds) {
                allowPartyIds.add(requirePositiveLong(element, operation + " allow_partys.partyid"));
            }
        }

        List<Long> allowTagIds = new ArrayList<>();
        JsonObject allowTags = optionalObjectField(body, "allow_tags", operation);
        JsonArray tagIds = allowTags == null ? null : optionalArrayField(allowTags, "tagid", operation);
        if (tagIds != null) {
            for (JsonElement element : tagIds) {
                allowTagIds.add(requirePositiveLong(element, operation + " allow_tags.tagid"));
            }
        }

        return new WeComAgentScope(List.copyOf(allowUserIds), List.copyOf(allowPartyIds), List.copyOf(allowTagIds));
    }

    /** Reads members and departments attached to one visible tag via tag/get. */
    WeComTagMembers getTagMembers(long tagId) throws IOException, InterruptedException {
        String operation = "tag/get (tagid=" + tagId + ")";
        JsonObject body = getWithToken(operation, "/cgi-bin/tag/get",
                "tagid=" + tagId);
        int errCode = requiredIntField(body, "errcode", operation);
        if (errCode != 0) {
            throw new WeComApiException(operation, errCode);
        }
        JsonArray rawUsers = optionalArrayField(body, "userlist", operation);
        JsonArray rawParties = optionalArrayField(body, "partylist", operation);
        if (rawUsers == null && rawParties == null) {
            throw new IOException("WeCom " + operation
                    + " response is missing both 'userlist' and 'partylist'");
        }
        List<String> userIds = new ArrayList<>();
        if (rawUsers != null) {
            for (JsonElement element : rawUsers) {
                JsonObject userObj = requireObject(element, operation + " userlist item");
                userIds.add(requiredStringField(userObj, "userid", operation));
            }
        }
        List<Long> partyIds = new ArrayList<>();
        if (rawParties != null) {
            for (JsonElement element : rawParties) {
                partyIds.add(requirePositiveLong(element, operation + " partylist"));
            }
        }
        return new WeComTagMembers(List.copyOf(userIds), List.copyOf(partyIds));
    }

    /** Reads all departments within the self-built app's visible range. */
    List<WeComDepartment> listDepartments() throws IOException, InterruptedException {
        JsonObject body = getWithToken("department/list", "/cgi-bin/department/list", null);
        int errCode = requiredIntField(body, "errcode", "department/list");
        if (errCode != 0) {
            throw new WeComApiException("department/list", errCode);
        }
        JsonArray rawList = requiredArrayField(body, "department", "department/list");
        List<WeComDepartment> departments = new ArrayList<>();
        for (JsonElement element : rawList) {
            JsonObject item = requireObject(element, "department/list item");
            long id = requiredPositiveLongField(item, "id", "department/list");
            String itemOp = "department/list (department_id=" + id + ")";
            String name = requiredStringField(item, "name", itemOp);
            long parentId = requiredNonNegativeLongField(item, "parentid", itemOp);
            long order = optionalLongField(item, "order", 0L, itemOp);
            departments.add(new WeComDepartment(id, name, parentId, order));
        }
        return List.copyOf(departments);
    }

    /** Reads direct members of one visible department (current WeCom API requires per-department calls). */
    List<WeComUser> listDepartmentUsers(long departmentId) throws IOException, InterruptedException {
        String operation = "user/list (department_id=" + departmentId + ")";
        JsonObject body = getWithToken(operation, "/cgi-bin/user/list",
                "department_id=" + departmentId);
        int errCode = requiredIntField(body, "errcode", operation);
        if (errCode != 0) {
            throw new WeComApiException(operation, errCode);
        }
        JsonArray rawList = requiredArrayField(body, "userlist", operation);
        List<WeComUser> users = new ArrayList<>();
        for (JsonElement element : rawList) {
            users.add(parseUser(requireObject(element, operation + " item"), operation));
        }
        return List.copyOf(users);
    }

    private JsonObject getWithToken(String operation, String path, String extraQuery)
            throws IOException, InterruptedException {
        String token = accessToken();
        JsonObject body = getJson(operation, buildApiUri(path, token, extraQuery));
        int errCode = requiredIntField(body, "errcode", operation);
        if (errCode == ERRCODE_INVALID_TOKEN || errCode == ERRCODE_EXPIRED_TOKEN) {
            String refreshed = refreshAccessTokenIfMatches(token);
            body = getJson(operation, buildApiUri(path, refreshed, extraQuery));
        }
        return body;
    }

    private String accessToken() throws IOException, InterruptedException {
        Instant now = clock.instant();
        CachedToken current = cachedToken;
        if (current != null && now.isBefore(current.expiresAt())) {
            return current.value();
        }
        synchronized (tokenLock) {
            now = clock.instant();
            current = cachedToken;
            if (current != null && now.isBefore(current.expiresAt())) {
                return current.value();
            }
            return fetchAndStoreToken();
        }
    }

    /** Refreshes the cached token only when it still matches the token rejected by WeCom. */
    private String refreshAccessTokenIfMatches(String failedToken) throws IOException, InterruptedException {
        synchronized (tokenLock) {
            CachedToken current = cachedToken;
            if (current != null && !failedToken.equals(current.value())
                    && clock.instant().isBefore(current.expiresAt())) {
                return current.value();
            }
            return fetchAndStoreToken();
        }
    }

    private String fetchAndStoreToken() throws IOException, InterruptedException {
        URI uri = URI.create(config.apiBaseUrl() + "/cgi-bin/gettoken?corpid=" + encode(config.corpId())
                + "&corpsecret=" + encode(config.secret()));
        JsonObject body = getJson("gettoken", uri);
        int errCode = requiredIntField(body, "errcode", "gettoken");
        if (errCode != 0) {
            throw new WeComApiException("gettoken", errCode);
        }
        String token = requiredStringField(body, "access_token", "gettoken");
        long expiresIn = requiredPositiveLongField(body, "expires_in", "gettoken");
        cachedToken = new CachedToken(token, clock.instant().plusSeconds(expiresIn));
        return token;
    }

    private URI buildApiUri(String path, String token, String extraQuery) {
        StringBuilder sb = new StringBuilder(config.apiBaseUrl())
                .append(path)
                .append("?access_token=")
                .append(encode(token));
        if (extraQuery != null && !extraQuery.isEmpty()) {
            sb.append('&').append(extraQuery);
        }
        return URI.create(sb.toString());
    }

    private JsonObject getJson(String operation, URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(Duration.ofMillis(config.readTimeoutMs()))
                .header("Accept", "application/json")
                .build();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new IOException("WeCom " + operation + " timed out");
        } catch (IOException e) {
            String causeType = e.getClass().getSimpleName();
            String detail = causeType.isEmpty() ? e.getClass().getName() : causeType;
            throw new IOException("WeCom " + operation + " request failed (" + detail + ")");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("WeCom " + operation + " returned HTTP " + response.statusCode());
        }
        try {
            JsonElement parsed = JsonParser.parseString(response.body());
            if (!parsed.isJsonObject()) {
                throw new IOException("WeCom " + operation + " returned a non-object JSON payload");
            }
            return parsed.getAsJsonObject();
        } catch (JsonSyntaxException e) {
            throw new IOException("WeCom " + operation + " returned malformed JSON");
        }
    }

    private static WeComUser parseUser(JsonObject obj, String operation) throws IOException {
        String userId = requiredStringField(obj, "userid", operation);
        String userOp = operation.contains("userid=")
                ? operation
                : operation + " (userid=" + safeTargetId(userId) + ")";
        String name = optionalStringField(obj, "name", userOp);
        int status = requiredIntField(obj, "status", userOp);
        if (status != STATUS_ACTIVE && status != STATUS_DISABLED
                && status != STATUS_UNACTIVATED && status != STATUS_DEPARTED) {
            throw new IOException("WeCom " + userOp + " returned unexpected user status: " + status);
        }
        JsonArray rawDepts = requiredArrayField(obj, "department", userOp);
        List<Long> departmentIds = new ArrayList<>(rawDepts.size());
        for (JsonElement element : rawDepts) {
            departmentIds.add(requirePositiveLong(element, userOp + " department"));
        }
        return new WeComUser(userId, name, status, List.copyOf(departmentIds));
    }

    private static String safeTargetId(String raw) {
        return WeComIdentityPlugin.truncateByCodePoints(
                WeComIdentityPlugin.sanitizeInlineToken(raw), MAX_TARGET_ID_CODE_POINTS);
    }

    private static JsonObject requireObject(JsonElement element, String context) throws IOException {
        if (element == null || !element.isJsonObject()) {
            throw new IOException("WeCom " + context + " must be a JSON object");
        }
        return element.getAsJsonObject();
    }

    private static JsonObject optionalObjectField(JsonObject obj, String key, String operation) throws IOException {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonObject()) {
            throw new IOException("WeCom " + operation + " field '" + key + "' must be a JSON object");
        }
        return element.getAsJsonObject();
    }

    private static JsonArray requiredArrayField(JsonObject obj, String key, String operation) throws IOException {
        JsonElement element = obj.get(key);
        if (element == null || !element.isJsonArray()) {
            throw new IOException("WeCom " + operation + " response is missing array field '" + key + "'");
        }
        return element.getAsJsonArray();
    }

    private static JsonArray optionalArrayField(JsonObject obj, String key, String operation) throws IOException {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonArray()) {
            throw new IOException("WeCom " + operation + " field '" + key + "' must be a JSON array");
        }
        return element.getAsJsonArray();
    }

    private static String requiredStringField(JsonObject obj, String key, String operation) throws IOException {
        String value = optionalStringField(obj, key, operation);
        if (value == null) {
            throw new IOException("WeCom " + operation + " record is missing non-blank '" + key + "'");
        }
        return value;
    }

    private static String optionalStringField(JsonObject obj, String key, String operation) throws IOException {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IOException("WeCom " + operation + " field '" + key + "' must be a string");
        }
        String trimmed = element.getAsString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int requiredIntField(JsonObject obj, String key, String operation) throws IOException {
        long value = requiredExactLong(obj.get(key), operation + " field '" + key + "'");
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IOException("WeCom " + operation + " field '" + key + "' is out of integer range");
        }
        return (int) value;
    }

    private static long requiredPositiveLongField(JsonObject obj, String key, String operation) throws IOException {
        return requirePositiveLong(obj.get(key), operation + " field '" + key + "'");
    }

    private static long requiredNonNegativeLongField(JsonObject obj, String key, String operation) throws IOException {
        long value = requiredExactLong(obj.get(key), operation + " field '" + key + "'");
        if (value < 0) {
            throw new IOException("WeCom " + operation + " field '" + key + "' must be non-negative");
        }
        return value;
    }

    private static long optionalLongField(JsonObject obj, String key, long fallback, String operation) throws IOException {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        return requiredExactLong(element, operation + " field '" + key + "'");
    }

    private static long requirePositiveLong(JsonElement element, String context) throws IOException {
        long value = requiredExactLong(element, context);
        if (value <= 0) {
            throw new IOException("WeCom " + context + " must be a positive integer");
        }
        return value;
    }

    private static long requiredExactLong(JsonElement element, String context) throws IOException {
        if (element == null || !element.isJsonPrimitive()) {
            throw new IOException("WeCom " + context + " must be an integer");
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isNumber()) {
            throw new IOException("WeCom " + context + " must be an integer");
        }
        try {
            return new BigDecimal(primitive.getAsString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IOException("WeCom " + context + " must be an integer", e);
        }
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        httpClient.close();
    }
}
