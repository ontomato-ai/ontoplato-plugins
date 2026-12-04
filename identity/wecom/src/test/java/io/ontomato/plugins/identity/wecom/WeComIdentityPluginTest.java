package io.ontomato.plugins.identity.wecom;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.ontomato.dataengine.identity.spi.DirectorySnapshot;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.AbsencePolicy;
import io.ontomato.dataengine.identity.spi.IdentityPlugin.BeginRequest;
import io.ontomato.dataengine.identity.spi.IdentityPlugin.CompleteRequest;

class WeComIdentityPluginTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void describeDeclaresBilingualMetadataAndBuiltinIcon() {
        var plugin = new WeComIdentityPlugin();
        var desc = plugin.describe();
        assertNotNull(desc.pluginVersion());
        assertEquals("WeCom", desc.displayName().get("en"));
        assertEquals("企业微信", desc.displayName().get("zh-CN"));
        assertEquals("builtin", desc.icon().type());
        assertEquals("building", desc.icon().name());
        assertTrue(desc.buttonLabel().containsKey("en"));
        assertTrue(desc.buttonLabel().containsKey("zh-CN"));
        assertTrue(desc.directoryDescription().containsKey("en"));
        assertTrue(desc.directoryDescription().containsKey("zh-CN"));
    }

    @Test
    void validatesRequiredAndOptionalSettings() {
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(null));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "agentId", 1000002, "secret", "s")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", "abc", "secret", "s")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 0, "secret", "s")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", "1" + "0".repeat(499), "secret", "s")));
        IllegalArgumentException badUriEx = assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s",
                "apiBaseUrl", "https://qyapi.example.com/%ZZ?corpsecret=TOP-SECRET")));
        assertNull(badUriEx.getCause());
        assertFalse(badUriEx.getMessage().contains("TOP-SECRET"), badUriEx.getMessage());
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", "ftp://bad.example.com")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", "http://qyapi.example.com")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "webLoginBaseUrl", "http://login.example.com")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "loginCodeCase", "upper")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "absencePolicy", "delete")));
        assertThrows(IllegalArgumentException.class, () -> WeComConfig.fromSettings(Map.of(
                "corpId", "ww123", "agentId", 1000002, "secret", "s", "rootOrgPath", List.of("  "))));

        WeComConfig defaults = WeComConfig.fromSettings(Map.of(
                "corpId", "ww123456",
                "agentId", 1000002,
                "secret", "app-secret"));
        assertEquals("1000002", defaults.agentId());
        assertEquals(WeComConfig.LoginCodeCase.LOWER, defaults.loginCodeCase());
        assertEquals(List.of(), defaults.rootOrgPath());
        assertFalse(defaults.includeRootDepartment());
        assertEquals(AbsencePolicy.REVOKE_DOMAIN, defaults.absencePolicy());
        assertEquals("zhangsan", defaults.normalizeLoginCode(" ZhangSan "));

        WeComConfig preserved = WeComConfig.fromSettings(Map.of(
                "corpId", "ww123456",
                "agentId", 1000002,
                "secret", "app-secret",
                "apiBaseUrl", "http://localhost:18080/",
                "loginCodeCase", "preserve"));
        assertEquals("http://localhost:18080", preserved.apiBaseUrl());
        assertEquals("ZhangSan", preserved.normalizeLoginCode(" ZhangSan "));
    }

    @Test
    void beginLoginBranchesBetweenSystemBrowserWebLoginAndWeComWebViewOAuth2() throws Exception {
        var plugin = new WeComIdentityPlugin();
        try (var instance = plugin.create(Map.of(
                "corpId", "wwcorp123",
                "agentId", "1000002",
                "secret", "secret-val"), FIXED_CLOCK)) {
            var redirect = instance.redirect().orElseThrow();
            URI callback = URI.create("https://platform.example.com/app/api/data-query/sso/identity-plugins/wecom/callback");
            String flowId = "0123456789abcdef0123456789abcdef";

            // 1. System browser -> WeCom new Web Login (QR + desktop quick login)
            var webZh = redirect.beginLogin(new BeginRequest(callback, flowId, "zh-CN",
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X) Chrome/131.0"));
            assertEquals("state", webZh.flowParameter());
            assertEquals(Map.of(), webZh.protocolState());
            assertEquals("login.work.weixin.qq.com", webZh.authorizationUri().getHost());
            assertEquals("/wwlogin/sso/login", webZh.authorizationUri().getPath());
            Map<String, String> webZhQuery = parseQuery(webZh.authorizationUri().getRawQuery());
            assertEquals("CorpApp", webZhQuery.get("login_type"));
            assertEquals("wwcorp123", webZhQuery.get("appid"));
            assertEquals("1000002", webZhQuery.get("agentid"));
            assertEquals(callback.toString(), webZhQuery.get("redirect_uri"));
            assertEquals(flowId, webZhQuery.get("state"));
            assertEquals("zh", webZhQuery.get("lang"));
            assertNull(webZh.authorizationUri().getFragment());

            var webEn = redirect.beginLogin(new BeginRequest(callback, flowId, "en-US", ""));
            assertEquals("en", parseQuery(webEn.authorizationUri().getRawQuery()).get("lang"));

            // 2. WeCom embedded WebView (wxwork case-insensitive) -> OAuth2 snsapi_base
            var wx = redirect.beginLogin(new BeginRequest(callback, flowId, "zh-CN",
                    "Mozilla/5.0 (iPhone) Mobile/15E148 WxWork/4.1.20 MicroMessenger/7.0.1"));
            assertEquals("state", wx.flowParameter());
            assertEquals("open.weixin.qq.com", wx.authorizationUri().getHost());
            assertEquals("/connect/oauth2/authorize", wx.authorizationUri().getPath());
            assertEquals("wechat_redirect", wx.authorizationUri().getFragment());
            Map<String, String> wxQuery = parseQuery(wx.authorizationUri().getRawQuery());
            assertEquals("wwcorp123", wxQuery.get("appid"));
            assertEquals(callback.toString(), wxQuery.get("redirect_uri"));
            assertEquals("code", wxQuery.get("response_type"));
            assertEquals("snsapi_base", wxQuery.get("scope"));
            assertEquals(flowId, wxQuery.get("state"));
            assertEquals("1000002", wxQuery.get("agentid"));
        }
    }

    @Test
    void completeLoginVerifiesCodeAndEnforcesVisibleRangeAndStatusConsistently() throws Exception {
        AtomicInteger tokenCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            if ("/cgi-bin/gettoken".equals(path)) {
                tokenCalls.incrementAndGet();
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-1\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/auth/getuserinfo".equals(path)) {
                return switch (q.getOrDefault("code", "")) {
                    case "ok-code" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"ZhangSan\"}");
                    case "external-code" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"openid\":\"ext-open-1\"}");
                    case "outside-code" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"OutOfScope\"}");
                    case "disabled-code" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"DisabledUser\"}");
                    case "departed-code" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"DepartedUser\"}");
                    case "expired-code" -> json(200, "{\"errcode\":40029,\"errmsg\":\"invalid code\"}");
                    case "ip-error" -> json(200, "{\"errcode\":60020,\"errmsg\":\"not allow to access from your ip\"}");
                    default -> json(200, "{\"errcode\":40029,\"errmsg\":\"invalid code\"}");
                };
            }
            if ("/cgi-bin/user/get".equals(path)) {
                return switch (q.getOrDefault("userid", "")) {
                    case "ZhangSan" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"ZhangSan\",\"name\":\"张三\",\"status\":1,\"department\":[2]}");
                    case "OutOfScope" -> json(200, "{\"errcode\":60011,\"errmsg\":\"no privilege to access/modify contact/party/agent\"}");
                    case "DisabledUser" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"DisabledUser\",\"name\":\"禁用\",\"status\":2,\"department\":[2]}");
                    case "DepartedUser" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"DepartedUser\",\"name\":\"离职\",\"status\":5,\"department\":[2]}");
                    default -> json(200, "{\"errcode\":60111,\"errmsg\":\"userid not found\"}");
                };
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            URI callback = URI.create("https://platform.example.com/api/data-query/sso/identity-plugins/wecom/callback");
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "TOP-SECRET-VALUE",
                    "apiBaseUrl", server.baseUrl(),
                    "loginCodeCase", "lower",
                    "domainHint", "dom-main"), FIXED_CLOCK)) {
                var redirect = instance.redirect().orElseThrow();

                // Happy path: lowercase normalized loginCode, display name from user/get, domainHint forwarded.
                var verified = redirect.completeLogin(new CompleteRequest(callback,
                        Map.of("code", List.of("ok-code"), "state", List.of("s1")), Map.of())).orElseThrow();
                assertEquals("zhangsan", verified.identity().loginCode());
                assertEquals("张三", verified.identity().userName());
                assertNull(verified.identity().mobileNumber());
                assertNull(verified.identity().email());
                assertEquals("dom-main", verified.domainHint());

                // Missing, blank, or duplicated code -> rejected cleanly.
                assertEquals(Optional.empty(), redirect.completeLogin(new CompleteRequest(callback, Map.of(), Map.of())));
                assertEquals(Optional.empty(), redirect.completeLogin(new CompleteRequest(callback,
                        Map.of("code", List.of("  ")), Map.of())));
                assertEquals(Optional.empty(), redirect.completeLogin(new CompleteRequest(callback,
                        Map.of("code", List.of("a", "b")), Map.of())));

                // Invalid code (40029), external user (openid), out-of-visible-range (60011), disabled (2), departed (5) -> all rejected.
                for (String code : List.of("expired-code", "external-code", "outside-code", "disabled-code", "departed-code")) {
                    assertEquals(Optional.empty(), redirect.completeLogin(new CompleteRequest(callback,
                            Map.of("code", List.of(code)), Map.of())), "Expected rejection for " + code);
                }

                // Token was cached across all calls.
                assertEquals(1, tokenCalls.get());

                // Upstream API error (60020 untrusted IP) throws with errcode only, never leaking secret, token, or raw errmsg.
                Exception error = assertThrows(Exception.class, () -> redirect.completeLogin(
                        new CompleteRequest(callback, Map.of("code", List.of("ip-error")), Map.of())));
                assertTrue(error.getMessage().contains("60020"));
                assertFalse(error.getMessage().contains("TOP-SECRET-VALUE"));
                assertFalse(error.getMessage().contains("tok-1"));
                assertFalse(error.getMessage().contains("not allow to access"));
            }
        }
    }

    @Test
    void tokenRefreshRetriesOnceOn42001AndConcurrentStaleFailureDoesNotOverwriteNewToken() throws Exception {
        AtomicInteger tokenSeq = new AtomicInteger();
        CountDownLatch bothSawExpired = new CountDownLatch(2);
        CountDownLatch allowFirstRefresh = new CountDownLatch(1);
        AtomicReference<String> firstToken = new AtomicReference<>();

        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            if ("/cgi-bin/gettoken".equals(path)) {
                int seq = tokenSeq.incrementAndGet();
                String token = "tok-" + seq;
                firstToken.compareAndSet(null, token);
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"" + token + "\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/auth/getuserinfo".equals(path)) {
                String tok = q.get("access_token");
                if ("tok-1".equals(tok)) {
                    bothSawExpired.countDown();
                    try {
                        bothSawExpired.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if ("c2".equals(q.get("code"))) {
                        try {
                            allowFirstRefresh.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return json(200, "{\"errcode\":42001,\"errmsg\":\"access_token expired\"}");
                }
                if ("tok-2".equals(tok)) {
                    allowFirstRefresh.countDown();
                    return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"user-" + q.get("code") + "\"}");
                }
                return json(200, "{\"errcode\":40014,\"errmsg\":\"unexpected token " + tok + "\"}");
            }
            if ("/cgi-bin/user/get".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"" + q.get("userid")
                        + "\",\"name\":\"User\",\"status\":1,\"department\":[1]}");
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            URI callback = URI.create("https://platform.example.com/api/data-query/sso/identity-plugins/wecom/callback");
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl()), FIXED_CLOCK);
                 ExecutorService pool = Executors.newFixedThreadPool(2)) {
                var redirect = instance.redirect().orElseThrow();
                Future<Optional<io.ontomato.dataengine.identity.spi.IdentityPlugin.RedirectIdentity>> f1 = pool.submit(
                        () -> redirect.completeLogin(new CompleteRequest(callback, Map.of("code", List.of("c1")), Map.of())));
                Future<Optional<io.ontomato.dataengine.identity.spi.IdentityPlugin.RedirectIdentity>> f2 = pool.submit(
                        () -> redirect.completeLogin(new CompleteRequest(callback, Map.of("code", List.of("c2")), Map.of())));

                assertEquals("user-c1", f1.get(10, TimeUnit.SECONDS).orElseThrow().identity().loginCode());
                assertEquals("user-c2", f2.get(10, TimeUnit.SECONDS).orElseThrow().identity().loginCode());
                // Only initial tok-1 + ONE single refresh tok-2 (second thread reused tok-2 instead of evicting it!).
                assertEquals(2, tokenSeq.get());
            }
        }
    }

    @Test
    void readDirectoryEnumeratesEveryVisibleDepartmentMergesMembersAndMapsRootMembers() throws Exception {
        List<String> userListQueries = new CopyOnWriteArrayList<>();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            if ("/cgi-bin/gettoken".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-dir\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/agent/get".equals(path)) {
                return json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": []},
                          "allow_partys": {"partyid": [1]},
                          "allow_tags": {"tagid": []}
                        }
                        """);
            }
            if ("/cgi-bin/department/list".equals(path)) {
                return json(200, """
                        {
                          "errcode": 0,
                          "errmsg": "ok",
                          "department": [
                            {"id": 1, "name": "Acme Corp", "parentid": 0, "order": 1},
                            {"id": 3, "name": "Sales", "parentid": 1, "order": 20},
                            {"id": 2, "name": "R&D", "parentid": 1, "order": 10},
                            {"id": 4, "name": "Platform", "parentid": 2, "order": 5}
                          ]
                        }
                        """);
            }
            if ("/cgi-bin/user/list".equals(path)) {
                userListQueries.add(exchange.getRequestURI().getRawQuery());
                return switch (q.getOrDefault("department_id", "")) {
                    case "1" -> json(200, """
                            {
                              "errcode": 0,
                              "userlist": [
                                {"userid": "CEO", "name": "首席执行官", "department": [1], "status": 1}
                              ]
                            }
                            """);
                    case "2" -> json(200, """
                            {
                              "errcode": 0,
                              "userlist": [
                                {"userid": "Alice", "name": "爱丽丝", "department": [2, 4, 999], "status": 1},
                                {"userid": "DisabledEmp", "name": "已禁用", "department": [2], "status": 2}
                              ]
                            }
                            """);
                    case "4" -> json(200, """
                            {
                              "errcode": 0,
                              "userlist": [
                                {"userid": "Alice", "name": "爱丽丝", "department": [2, 4, 999], "status": 1},
                                {"userid": "NewHire", "name": "未激活新员工", "department": [4], "status": 4},
                                {"userid": "LeftEmp", "name": "已离职", "department": [4], "status": 5}
                              ]
                            }
                            """);
                    case "3" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                    default -> json(200, "{\"errcode\":60003,\"errmsg\":\"department not found\"}");
                };
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl(),
                    "loginCodeCase", "lower"), FIXED_CLOCK)) {
                DirectorySnapshot snap = instance.directory().orElseThrow()
                        .readDirectory(new LinkedHashSet<>(List.of("dom-a", "dom-b")));

                // Verify per-department queries with NO fetch_child parameter.
                assertEquals(4, userListQueries.size());
                assertTrue(userListQueries.stream().noneMatch(q -> q.contains("fetch_child")));

                assertEquals(2, snap.domains().size());
                assertEquals(List.of(), snap.globalDepartures());
                var domA = snap.domains().getFirst();
                assertEquals("dom-a", domA.domainId());
                assertEquals(List.of(List.of()), domA.managedScope().rootOrgPaths());
                assertEquals(List.of(), domA.managedScope().managedAttributeKeys());
                assertEquals(AbsencePolicy.REVOKE_DOMAIN, domA.managedScope().absencePolicy());

                // Root dept (parentid=0) skipped by default; remaining sorted by (order, id).
                assertEquals(
                        List.of(List.of("R&D"), List.of("R&D", "Platform"), List.of("Sales")),
                        domA.organizations().stream().map(DirectorySnapshot.SnapshotOrganization::path).toList());

                Map<String, DirectorySnapshot.SnapshotMember> byLogin = new HashMap<>();
                domA.members().forEach(m -> byLogin.put(m.loginCode(), m));
                assertEquals(Set.of("ceo", "alice", "newhire"), byLogin.keySet(),
                        "Disabled (2) and departed (5) excluded; unactivated (4) included");

                // Direct member of parentid=0 root maps to empty path [] (domain root).
                assertEquals(List.of(List.of()), byLogin.get("ceo").orgPaths());
                assertEquals("首席执行官", byLogin.get("ceo").profile().userName());

                // Multi-department member merged, invisible dept 999 ignored, no mobile/email/attributes.
                assertEquals(List.of(List.of("R&D"), List.of("R&D", "Platform")), byLogin.get("alice").orgPaths());
                assertNull(byLogin.get("alice").profile().mobileNumber());
                assertNull(byLogin.get("alice").profile().email());
                assertEquals(Map.of(), byLogin.get("alice").attributes());
            }
        }
    }

    @Test
    void readDirectorySupportsSubtreeRootOrgPathAndPartialVisibleRangeWithoutStrippingSubtrees() throws Exception {
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            if ("/cgi-bin/gettoken".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-sub\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/agent/get".equals(path)) {
                return json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[10,20]},\"allow_tags\":{\"tagid\":[]}}");
            }
            if ("/cgi-bin/department/list".equals(path)) {
                // App visible range contains two sub-departments whose parent (id=1) is NOT visible.
                return json(200, """
                        {
                          "errcode": 0,
                          "department": [
                            {"id": 10, "name": "研发部", "parentid": 1, "order": 1},
                            {"id": 11, "name": "前端组", "parentid": 10, "order": 1},
                            {"id": 20, "name": "运维部", "parentid": 1, "order": 2}
                          ]
                        }
                        """);
            }
            if ("/cgi-bin/user/list".equals(path)) {
                if ("11".equals(q.get("department_id"))) {
                    return json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"dev1\",\"name\":\"开发\",\"department\":[11],\"status\":1}]}");
                }
                return json(200, "{\"errcode\":0,\"userlist\":[]}");
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl(),
                    "rootOrgPath", List.of("企业微信"),
                    "absencePolicy", "ignore"), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(List.of(List.of("企业微信")), dom.managedScope().rootOrgPaths());
                assertEquals(AbsencePolicy.IGNORE, dom.managedScope().absencePolicy());
                assertEquals(
                        List.of(
                                List.of("企业微信"),
                                List.of("企业微信", "研发部"),
                                List.of("企业微信", "研发部", "前端组"),
                                List.of("企业微信", "运维部")),
                        dom.organizations().stream().map(DirectorySnapshot.SnapshotOrganization::path).toList());
                assertEquals(1, dom.members().size());
                assertEquals(List.of(List.of("企业微信", "研发部", "前端组")), dom.members().getFirst().orgPaths());
            }
        }
    }

    @Test
    void readDirectoryRejectsEmptyDepartmentsAndDuplicateMappedTargetPaths() throws Exception {
        // 1. Two visible departments under DIFFERENT invisible parents hoisted to the same mapped path -> fail fast with IDs.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/cgi-bin/gettoken".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-dup\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/agent/get".equals(path)) {
                return json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[20,30]},\"allow_tags\":{\"tagid\":[]}}");
            }
            if ("/cgi-bin/department/list".equals(path)) {
                return json(200, """
                        {
                          "errcode": 0,
                          "department": [
                            {"id": 20, "name": "技术部", "parentid": 10, "order": 1},
                            {"id": 30, "name": "技术部 ", "parentid": 11, "order": 2}
                          ]
                        }
                        """);
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                Exception ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("20"));
                assertTrue(ex.getMessage().contains("30"));
            }
        }

        // 2. Empty department/list -> fail fast rather than emitting an empty snapshot.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/cgi-bin/gettoken".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-empty\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/agent/get".equals(path)) {
                return json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[]},\"allow_tags\":{\"tagid\":[]}}");
            }
            if ("/cgi-bin/department/list".equals(path)) {
                return json(200, "{\"errcode\":0,\"department\":[]}");
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
            }
        }
    }

    @Test
    void includeRootDepartmentKeepsCompanyRootNodeInOrgPaths() throws Exception {
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            if ("/cgi-bin/gettoken".equals(path)) {
                return json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"access_token\":\"tok-inc\",\"expires_in\":7200}");
            }
            if ("/cgi-bin/agent/get".equals(path)) {
                return json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[1]},\"allow_tags\":{\"tagid\":[]}}");
            }
            if ("/cgi-bin/department/list".equals(path)) {
                return json(200, """
                        {
                          "errcode": 0,
                          "department": [
                            {"id": 1, "name": "示例科技", "parentid": 0, "order": 1},
                            {"id": 2, "name": "产品部", "parentid": 1, "order": 2}
                          ]
                        }
                        """);
            }
            if ("/cgi-bin/user/list".equals(path)) {
                if ("1".equals(q.get("department_id"))) {
                    return json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"boss\",\"name\":\"负责人\",\"department\":[1],\"status\":1}]}");
                }
                return json(200, "{\"errcode\":0,\"userlist\":[]}");
            }
            return json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "secret",
                    "apiBaseUrl", server.baseUrl(),
                    "includeRootDepartment", true), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(
                        List.of(List.of("示例科技"), List.of("示例科技", "产品部")),
                        dom.organizations().stream().map(DirectorySnapshot.SnapshotOrganization::path).toList());
                assertEquals(List.of(List.of("示例科技")), dom.members().getFirst().orgPaths());
            }
        }
    }

    @Test
    void readDirectoryHandlesMixedVisibleScopeSafelyAndFailsFastOnOutsideMembers() throws Exception {
        // 1. allow_userinfos includes an active member whose only department (99) is outside department/list -> fail fast.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-m1\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": [{"userid": "Bob"}]},
                          "allow_partys": {"partyid": [10]},
                          "allow_tags": {"tagid": []}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, """
                        {"errcode": 0, "department": [{"id": 10, "name": "研发部", "parentid": 1, "order": 1}]}
                        """);
                case "/cgi-bin/user/list" -> json(200, """
                        {"errcode": 0, "userlist": [{"userid": "Alice", "name": "爱丽丝", "department": [10], "status": 1}]}
                        """);
                case "/cgi-bin/user/get" -> "Bob".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"Bob\",\"name\":\"鲍勃\",\"department\":[99],\"status\":1}")
                        : json(200, "{\"errcode\":60111}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("Bob (dept 99)"), ex.getMessage());
                assertTrue(ex.getMessage().contains("individually allowed members"), ex.getMessage());
            }
        }

        // 2. allow_tags includes a tag with an active member outside visible departments -> fail fast.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-m2\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": []},
                          "allow_partys": {"partyid": [10]},
                          "allow_tags": {"tagid": [5]}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, """
                        {"errcode": 0, "department": [{"id": 10, "name": "研发部", "parentid": 1, "order": 1}]}
                        """);
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/tag/get" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"TagOnly\"}],\"partylist\":[10]}");
                case "/cgi-bin/user/get" -> "TagOnly".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"TagOnly\",\"name\":\"标签成员\",\"department\":[88],\"status\":1}")
                        : json(200, "{\"errcode\":60111}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("TagOnly (dept 88)"), ex.getMessage());
                assertTrue(ex.getMessage().contains("visible tags"), ex.getMessage());
            }
        }

        // 3. allow_userinfos contains app creator already inside visible dept + an inactive member outside -> succeeds cleanly.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-m3\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": [{"userid": "ALICE"}, {"userid": "DisabledOut"}]},
                          "allow_partys": {"partyid": [10]},
                          "allow_tags": {"tagid": []}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, """
                        {"errcode": 0, "department": [{"id": 10, "name": "研发部", "parentid": 1, "order": 1}]}
                        """);
                case "/cgi-bin/user/list" -> json(200, """
                        {"errcode": 0, "userlist": [{"userid": "alice", "name": "爱丽丝", "department": [10], "status": 1}]}
                        """);
                case "/cgi-bin/user/get" -> "DisabledOut".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"DisabledOut\",\"name\":\"已禁用\",\"department\":[99],\"status\":2}")
                        : json(200, "{\"errcode\":60111}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(1, dom.members().size());
                assertEquals("alice", dom.members().getFirst().loginCode());
            }
        }
    }

    @Test
    void defaultLowerLoginCodeCaseUnifiesMixedCaseAcrossUserGetAndUserList() throws Exception {
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-case\",\"expires_in\":7200}");
                case "/cgi-bin/auth/getuserinfo" -> json(200, "{\"errcode\":0,\"userid\":\"Alice\"}");
                case "/cgi-bin/user/get" -> json(200, "{\"errcode\":0,\"userid\":\"Alice\",\"name\":\"爱丽丝\",\"status\":1,\"department\":[10]}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1,\"order\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"爱丽丝\",\"department\":[10],\"status\":1}]}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            URI callback = URI.create("https://platform.example.com/api/data-query/sso/identity-plugins/wecom/callback");
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var loginIdentity = instance.redirect().orElseThrow()
                        .completeLogin(new CompleteRequest(callback, Map.of("code", List.of("c1")), Map.of()))
                        .orElseThrow().identity();
                var syncMember = instance.directory().orElseThrow()
                        .readDirectory(Set.of("dom-a")).domains().getFirst().members().getFirst();
                assertEquals("alice", loginIdentity.loginCode());
                assertEquals("alice", syncMember.loginCode());
            }
        }
    }

    @Test
    void rejectsMalformedExternalPayloadsMissingRequiredProtocolFields() throws Exception {
        // 1. Missing errcode on auth/getuserinfo
        assertMalformedLoginResponse("{\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"status\":1,\"department\":[1]}", "'errcode'");
        // 2. Missing status on user/get
        assertMalformedLoginResponse("{\"errcode\":0,\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"department\":[1]}", "'status'");
        // 3. Unexpected status value on user/get
        assertMalformedLoginResponse("{\"errcode\":0,\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"status\":99,\"department\":[1]}", "unexpected user status");
        // 4. Missing, non-array, or non-positive department field on user/get must fail fast
        assertMalformedLoginResponse("{\"errcode\":0,\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"status\":1}", "'department'");
        assertMalformedLoginResponse("{\"errcode\":0,\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"status\":1,\"department\":\"1\"}", "'department'");
        assertMalformedLoginResponse("{\"errcode\":0,\"userid\":\"alice\"}", "{\"errcode\":0,\"userid\":\"alice\",\"name\":\"A\",\"status\":1,\"department\":[0]}", "department");

        // 5. Missing parentid or missing department array in department/list must fail fast instead of defaulting.
        for (Map.Entry<String, String> testCase : List.of(
                Map.entry("{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\"}]}", "'parentid'"),
                Map.entry("{\"errcode\":0,\"errmsg\":\"ok\"}", "'department'"))) {
            AtomicInteger unexpectedCalls = new AtomicInteger();
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad1\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]}}");
                case "/cgi-bin/department/list" -> json(200, testCase.getKey());
                default -> {
                    unexpectedCalls.incrementAndGet();
                    yield json(404, "{}");
                }
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    IOException ex = assertThrows(IOException.class,
                            () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                    assertEquals(0, unexpectedCalls.get());
                    assertTrue(ex.getMessage().contains(testCase.getValue()), ex.getMessage());
                    if ("'parentid'".equals(testCase.getValue())) {
                        assertTrue(ex.getMessage().contains("department_id=10"), ex.getMessage());
                    }
                }
            }
        }

        // 6. Missing/malformed department or missing userlist in user/list must fail fast instead of falling back.
        for (Map.Entry<String, String> testCase : List.of(
                Map.entry("{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"A\",\"status\":1}]}", "'department'"),
                Map.entry("{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"A\",\"status\":1,\"department\":\"10\"}]}", "'department'"),
                Map.entry("{\"errcode\":0,\"errmsg\":\"ok\"}", "'userlist'"))) {
            AtomicInteger unexpectedCalls = new AtomicInteger();
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad2\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, testCase.getKey());
                default -> {
                    unexpectedCalls.incrementAndGet();
                    yield json(404, "{}");
                }
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    IOException ex = assertThrows(IOException.class,
                            () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                    assertEquals(0, unexpectedCalls.get());
                    assertTrue(ex.getMessage().contains(testCase.getValue()), ex.getMessage());
                    assertTrue(ex.getMessage().contains("department_id=10"), ex.getMessage());
                    if ("'department'".equals(testCase.getValue())) {
                        assertTrue(ex.getMessage().contains("userid=alice"), ex.getMessage());
                    }
                }
            }
        }

        // 7. Missing/mismatched/invalid agentid or malformed optional scope fields in agent/get must fail fast
        //    before any subsequent API call is issued.
        for (Map.Entry<String, String> testCase : List.of(
                Map.entry("{\"errcode\":0}", "'agentid'"),
                Map.entry("{\"errcode\":0,\"allow_partys\":{\"partyid\":[10]}}", "'agentid'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000099,\"allow_partys\":{\"partyid\":[10]}}", "does not match"),
                Map.entry("{\"errcode\":0,\"agentid\":\"1000002\"}", "'agentid'"),
                Map.entry("{\"errcode\":0,\"agentid\":0}", "'agentid'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":[]}", "'allow_userinfos'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":\"10\"}", "'allow_partys'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000002,\"allow_tags\":123}", "'allow_tags'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000002,\"allow_tags\":{\"tagid\":\"5\"}}", "'tagid'"),
                Map.entry("{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[0]}}", "allow_partys.partyid"))) {
            AtomicInteger subsequentCalls = new AtomicInteger();
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad3\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, testCase.getKey());
                default -> {
                    subsequentCalls.incrementAndGet();
                    yield json(404, "{}");
                }
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    IOException ex = assertThrows(IOException.class,
                            () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                    assertEquals(0, subsequentCalls.get(), "Malformed agent/get should abort before follow-up calls");
                    assertTrue(ex.getMessage().contains(testCase.getValue()), ex.getMessage());
                    assertTrue(ex.getMessage().contains("agentid=1000002"), ex.getMessage());
                }
            }
        }

        // 7b. tag/get missing both userlist and partylist, or returning non-array fields, must fail fast.
        for (Map.Entry<String, String> testCase : List.of(
                Map.entry("{\"errcode\":0}", "missing both 'userlist' and 'partylist'"),
                Map.entry("{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"EmptyTag\"}", "missing both 'userlist' and 'partylist'"),
                Map.entry("{\"errcode\":0,\"userlist\":null,\"partylist\":null}", "missing both 'userlist' and 'partylist'"),
                Map.entry("{\"errcode\":0,\"userlist\":{},\"partylist\":[]}", "'userlist'"),
                Map.entry("{\"errcode\":0,\"userlist\":[],\"partylist\":\"10\"}", "'partylist'"))) {
            AtomicInteger unexpectedCalls = new AtomicInteger();
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad3b\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/tag/get" -> json(200, testCase.getKey());
                default -> {
                    unexpectedCalls.incrementAndGet();
                    yield json(404, "{}");
                }
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    IOException ex = assertThrows(IOException.class,
                            () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                    assertEquals(0, unexpectedCalls.get());
                    assertTrue(ex.getMessage().contains(testCase.getValue()), ex.getMessage());
                    assertTrue(ex.getMessage().contains("tagid=5"), ex.getMessage());
                }
            }
        }

        // 8. agent/get allow_partys referencing a department missing from department/list must fail fast.
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad4\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[]},\"allow_partys\":{\"partyid\":[10,99]},\"allow_tags\":{\"tagid\":[]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("99"), ex.getMessage());
            }
        }

        // 9. Explicitly authorized member returning 60011 or 60111 from user/get must abort directory sync, never skip as absent.
        for (int errCode : List.of(60011, 60111)) {
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-bad5\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"ghost\"}]},\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/user/get" -> json(200, "{\"errcode\":" + errCode + "}");
                default -> json(404, "{}");
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    WeComClient.WeComApiException error = assertThrows(WeComClient.WeComApiException.class,
                            () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                    assertEquals(errCode, error.errCode());
                    assertTrue(error.getMessage().contains("userid=ghost"), error.getMessage());
                }
            }
        }
    }

    @Test
    void readDirectoryAcceptsOmittedNullAndEmptyOptionalFieldsInAgentAndTagResponses() throws Exception {
        // 1. agent/get responses with matching agentid and unconfigured scope objects omitted, null, or empty {}.
        record AgentScopeCase(String agentJson, int expectedTagCalls) {}
        List<AgentScopeCase> validAgentCases = List.of(
                // [Observed live WeCom payload] No tags configured: allow_tags is omitted entirely.
                new AgentScopeCase("""
                        {
                          "errcode": 0,
                          "errmsg": "ok",
                          "agentid": 1000002,
                          "name": "OntoPlato",
                          "allow_userinfos": {"user": []},
                          "allow_partys": {"partyid": [10]},
                          "close": 0
                        }
                        """, 0),
                // [Synthetic boundary] Department-only scope: allow_userinfos and allow_tags both omitted.
                new AgentScopeCase(
                        "{\"errcode\":0,\"errmsg\":\"ok\",\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]}}", 0),
                // [Synthetic boundary] Explicit null and empty object {} for unconfigured scope entries.
                new AgentScopeCase(
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":null,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{}}", 0),
                // [Synthetic boundary] User-only scope: allow_partys and allow_tags omitted.
                new AgentScopeCase(
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"alice\"}]}}", 0),
                // [Synthetic boundary] Tag-only scope: allow_userinfos and allow_partys omitted; tag/get must be invoked.
                new AgentScopeCase(
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_tags\":{\"tagid\":[5]}}", 1),
                // [Synthetic boundary] All three scope objects omitted with matching agentid.
                new AgentScopeCase(
                        "{\"errcode\":0,\"errmsg\":\"ok\",\"agentid\":1000002}", 0)
        );
        for (AgentScopeCase testCase : validAgentCases) {
            AtomicInteger tagGetCalls = new AtomicInteger();
            try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-opt\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, testCase.agentJson());
                case "/cgi-bin/tag/get" -> {
                    tagGetCalls.incrementAndGet();
                    yield json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"R&D\",\"partylist\":[10]}");
                }
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"爱丽丝\",\"status\":1,\"department\":[10]}]}");
                default -> json(404, "{}");
            })) {
                var plugin = new WeComIdentityPlugin();
                try (var instance = plugin.create(Map.of(
                        "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                    var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                    assertEquals(testCase.expectedTagCalls(), tagGetCalls.get());
                    assertEquals(List.of(List.of("研发部")),
                            dom.organizations().stream().map(DirectorySnapshot.SnapshotOrganization::path).toList());
                    assertEquals(1, dom.members().size());
                    assertEquals("alice", dom.members().getFirst().loginCode());
                }
            }
        }

        // 2a. [Synthetic boundary] tag/get omitting partylist: verify userlist is actually read and verified via user/get.
        AtomicInteger tagUsersCalls = new AtomicInteger();
        AtomicInteger tagUserGetCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-tag-u\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5]}}");
                case "/cgi-bin/tag/get" -> {
                    tagUsersCalls.incrementAndGet();
                    yield json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"UsersOnly\",\"userlist\":[{\"userid\":\"TagMember\"}]}");
                }
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/user/get" -> {
                    tagUserGetCalls.incrementAndGet();
                    yield "TagMember".equals(q.get("userid"))
                            ? json(200, "{\"errcode\":0,\"userid\":\"TagMember\",\"name\":\"标签成员\",\"status\":1,\"department\":[10]}")
                            : json(200, "{\"errcode\":60111}");
                }
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(1, tagUsersCalls.get());
                assertEquals(1, tagUserGetCalls.get());
                assertEquals(1, dom.members().size());
                assertEquals("tagmember", dom.members().getFirst().loginCode());
                assertEquals(List.of(List.of("研发部")), dom.members().getFirst().orgPaths());
            }
        }

        // 2b. [Synthetic boundary] tag/get omitting userlist: verify partylist is actually read and validated against department/list.
        AtomicInteger tagPartiesOkCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-tag-p1\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_tags\":{\"tagid\":[5]}}");
            case "/cgi-bin/tag/get" -> {
                tagPartiesOkCalls.incrementAndGet();
                yield json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"PartiesOnly\",\"partylist\":[10]}");
            }
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"爱丽丝\",\"status\":1,\"department\":[10]}]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(1, tagPartiesOkCalls.get());
                assertEquals(1, dom.members().size());
                assertEquals("alice", dom.members().getFirst().loginCode());
            }
        }

        AtomicInteger tagPartiesMissingDeptCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-tag-p2\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_tags\":{\"tagid\":[5]}}");
            case "/cgi-bin/tag/get" -> {
                tagPartiesMissingDeptCalls.incrementAndGet();
                yield json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"MissingDept\",\"partylist\":[99]}");
            }
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertEquals(1, tagPartiesMissingDeptCalls.get());
                assertTrue(ex.getMessage().contains("tag 5 -> dept 99"), ex.getMessage());
            }
        }

        // 2c. [Synthetic boundary] tag/get with explicit empty arrays [] is valid for an empty tag.
        AtomicInteger emptyTagCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-tag-e\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5]}}");
            case "/cgi-bin/tag/get" -> {
                emptyTagCalls.incrementAndGet();
                yield json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"tagname\":\"EmptyTag\",\"userlist\":[],\"partylist\":[]}");
            }
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"name\":\"爱丽丝\",\"status\":1,\"department\":[10]}]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(1, emptyTagCalls.get());
                assertEquals(1, dom.members().size());
                assertEquals("alice", dom.members().getFirst().loginCode());
            }
        }
    }

    @Test
    void handlesEmptyUserDepartmentArrayAcrossLoginAndDirectory() throws Exception {
        // 1. SSO login succeeds when user/get returns an explicit empty department array [] (all member departments filtered).
        URI callback = URI.create("https://platform.example.com/api/data-query/sso/identity-plugins/wecom/callback");
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-solo\",\"expires_in\":7200}");
            case "/cgi-bin/auth/getuserinfo" -> json(200, "{\"errcode\":0,\"userid\":\"SoloUser\"}");
            case "/cgi-bin/user/get" -> json(200, "{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"SoloUser\",\"name\":\"独立成员\",\"status\":1,\"department\":[]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var identity = instance.redirect().orElseThrow()
                        .completeLogin(new CompleteRequest(callback, Map.of("code", List.of("c1")), Map.of()))
                        .orElseThrow().identity();
                assertEquals("solouser", identity.loginCode());
            }
        }

        // 2. Directory sync skips an inactive allow_userinfos member whose user/get returns department: [].
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-uopt\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"DisabledNoDept\"}]},\"allow_partys\":{\"partyid\":[10]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"alice\",\"status\":1,\"department\":[10]}]}");
                case "/cgi-bin/user/get" -> "DisabledNoDept".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"DisabledNoDept\",\"status\":2,\"department\":[]}")
                        : json(200, "{\"errcode\":60111}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                var dom = instance.directory().orElseThrow().readDirectory(Set.of("dom-a")).domains().getFirst();
                assertEquals(1, dom.members().size());
                assertEquals("alice", dom.members().getFirst().loginCode());
                assertEquals(List.of(List.of("研发部")), dom.members().getFirst().orgPaths());
            }
        }

        // 3. Directory sync still fails fast with IllegalStateException when an ACTIVE allow_userinfos member has department: [].
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-uact\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"ActiveNoDept\"}]},\"allow_partys\":{\"partyid\":[10]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/user/get" -> "ActiveNoDept".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"ActiveNoDept\",\"name\":\"无可见部门\",\"status\":1,\"department\":[]}")
                        : json(200, "{\"errcode\":60111}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = error.getMessage();
                assertTrue(msg.contains("no visible department"), msg);
                assertTrue(msg.contains("returned by WeCom"), msg);
                assertTrue(msg.contains("ActiveNoDept"), msg);
                assertFalse(msg.contains("[]"), msg);
                assertFalse(msg.contains("null"), msg);
                assertTrue(msg.contains("add their departments to the app visible range"), msg);
                assertTrue(msg.contains("remove them from individually allowed members"), msg);
            }
        }
    }

    @Test
    void readDirectoryCollectsAllActiveMembersWithoutVisibleDepartment() throws Exception {
        // 1. Multiple active allow_userinfos members with department: [] are collected in one error;
        //    inactive members, visible-department members, and case-duplicate userids are excluded.
        AtomicInteger userGetCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"SECRET-TOKEN-1\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {
                            "user": [
                              {"userid": "alice"},
                              {"userid": "zhangsan"},
                              {"userid": "disabled_out"},
                              {"userid": "lisi"},
                              {"userid": "ZHANGSAN"},
                              {"userid": "wangwu"}
                            ]
                          },
                          "allow_partys": {"partyid": [10]}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"Alice\",\"name\":\"爱丽丝\",\"status\":1,\"department\":[10]}]}");
                case "/cgi-bin/user/get" -> {
                    userGetCalls.incrementAndGet();
                    yield switch (q.get("userid")) {
                        case "zhangsan" -> json(200, "{\"errcode\":0,\"errmsg\":\"raw-upstream-msg\",\"userid\":\"zhangsan\",\"name\":\"张三\",\"status\":1,\"department\":[]}");
                        case "disabled_out" -> json(200, "{\"errcode\":0,\"userid\":\"disabled_out\",\"status\":2,\"department\":[]}");
                        case "lisi" -> json(200, "{\"errcode\":0,\"userid\":\"lisi\",\"name\":\"李四\",\"status\":4,\"department\":[]}");
                        case "wangwu" -> json(200, "{\"errcode\":0,\"userid\":\"wangwu\",\"name\":\"王五\",\"status\":1,\"department\":[]}");
                        default -> json(200, "{\"errcode\":60111}");
                    };
                }
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123",
                    "agentId", 1000002,
                    "secret", "TOP-SECRET-VALUE",
                    "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = error.getMessage();
                assertEquals(4, userGetCalls.get());
                assertEquals(
                        "WeCom visible range includes active members with no visible department returned by WeCom "
                                + "(their departments are outside the app visible range): zhangsan, lisi, wangwu; "
                                + "add their departments to the app visible range or remove them from individually allowed members",
                        msg);
                assertFalse(msg.contains("[]"), msg);
                assertFalse(msg.contains("TOP-SECRET-VALUE"), msg);
                assertFalse(msg.contains("SECRET-TOKEN-1"), msg);
                assertFalse(msg.contains("raw-upstream-msg"), msg);
            }
        }

        // 2. Mixed department: [] and non-empty department IDs across allow_userinfos and allow_tags.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-mix\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": [{"userid": "NoDeptUser"}, {"userid": "DeptUser"}]},
                          "allow_partys": {"partyid": [10]},
                          "allow_tags": {"tagid": [5]}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/tag/get" -> json(200, "{\"errcode\":0,\"userlist\":[{\"userid\":\"TagUser\"}],\"partylist\":[10]}");
                case "/cgi-bin/user/get" -> switch (q.get("userid")) {
                    case "NoDeptUser" -> json(200, "{\"errcode\":0,\"userid\":\"NoDeptUser\",\"status\":1,\"department\":[]}");
                    case "DeptUser" -> json(200, "{\"errcode\":0,\"userid\":\"DeptUser\",\"status\":1,\"department\":[99,100,99]}");
                    case "TagUser" -> json(200, "{\"errcode\":0,\"userid\":\"TagUser\",\"status\":1,\"department\":[88]}");
                    default -> json(200, "{\"errcode\":60111}");
                };
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = error.getMessage();
                assertTrue(msg.contains("NoDeptUser, DeptUser (dept 99, 100), TagUser (dept 88)"), msg);
                assertFalse(msg.contains("[]"), msg);
                assertTrue(msg.contains("individually allowed members or visible tags"), msg);
            }
        }

        // 3. More than 10 active members without visible department -> collects all 15, lists first 10 + "and 5 more".
        StringBuilder allowUsersJson = new StringBuilder();
        for (int i = 1; i <= 15; i++) {
            if (i > 1) {
                allowUsersJson.append(',');
            }
            allowUsersJson.append("{\"userid\":\"member_").append(String.format("%02d", i)).append("\"}");
        }
        AtomicInteger manyUserGetCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-many\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200,
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[" + allowUsersJson
                                + "]},\"allow_partys\":{\"partyid\":[10]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/user/get" -> {
                    manyUserGetCalls.incrementAndGet();
                    yield json(200, "{\"errcode\":0,\"userid\":\"" + q.get("userid") + "\",\"status\":1,\"department\":[]}");
                }
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException error = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = error.getMessage();
                assertEquals(15, manyUserGetCalls.get());
                assertTrue(msg.contains(
                        "member_01, member_02, member_03, member_04, member_05, member_06, member_07, member_08, member_09, member_10, and 5 more"), msg);
                assertFalse(msg.contains("member_11"), msg);
            }
        }
    }

    @Test
    void readDirectoryCollectsAllVisibleScopeTagAndDepartmentTreeValidationErrors() throws Exception {
        // 1. agent/get allow_partys referencing >10 missing departments -> collects all, lists first 10 + "and 2 more".
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-p1\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200,
                    "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10,91,92,93,94,95,96,97,98,99,100,101,102,91]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertTrue(msg.contains("91, 92, 93, 94, 95, 96, 97, 98, 99, 100, and 2 more"), msg);
                assertFalse(msg.contains("101"), msg);
            }
        }

        // 2. Multiple allow_tags referencing missing departments + an active member without visible department -> both sentences reported.
        AtomicInteger tagCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-t1\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200,
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"memberA\"}]},\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5,8]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/tag/get" -> {
                    tagCalls.incrementAndGet();
                    yield "5".equals(q.get("tagid"))
                            ? json(200, "{\"errcode\":0,\"userlist\":[],\"partylist\":[10,99,100]}")
                            : json(200, "{\"errcode\":0,\"userlist\":[],\"partylist\":[101]}");
                }
                case "/cgi-bin/user/get" -> json(200, "{\"errcode\":0,\"userid\":\"memberA\",\"status\":1,\"department\":[]}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertEquals(2, tagCalls.get());
                assertTrue(msg.contains("tag 5 -> dept 99, tag 5 -> dept 100, tag 8 -> dept 101"), msg);
                assertTrue(msg.contains("memberA"), msg);
                assertTrue(msg.contains("no visible department returned by WeCom"), msg);
            }
        }

        // 3. department/list duplicate department IDs -> collects all duplicate IDs at once.
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-d1\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10,20]}}");
            case "/cgi-bin/department/list" -> json(200, """
                    {
                      "errcode": 0,
                      "department": [
                        {"id": 10, "name": "A", "parentid": 1},
                        {"id": 10, "name": "A-dup", "parentid": 1},
                        {"id": 20, "name": "B", "parentid": 1},
                        {"id": 20, "name": "B-dup", "parentid": 1}
                      ]
                    }
                    """);
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("10, 20"), ex.getMessage());
            }
        }

        // 4. department/list parent cycle AND duplicate mapped target paths -> reports both in one error.
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-c1\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]}}");
            case "/cgi-bin/department/list" -> json(200, """
                    {
                      "errcode": 0,
                      "department": [
                        {"id": 10, "name": "研发部", "parentid": 1},
                        {"id": 20, "name": "环A", "parentid": 30},
                        {"id": 30, "name": "环B", "parentid": 20},
                        {"id": 40, "name": "运营部", "parentid": 11, "order": 1},
                        {"id": 50, "name": "运营部", "parentid": 12, "order": 2}
                      ]
                    }
                    """);
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertTrue(msg.contains("20, 30"), msg);
                assertTrue(msg.contains("[运营部] (depts 40, 50)"), msg);
            }
        }

        // 5. Multiple duplicate mapped target organization paths -> collects every colliding path and its department IDs.
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-dup2\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[20,30,35,40,50]}}");
            case "/cgi-bin/department/list" -> json(200, """
                    {
                      "errcode": 0,
                      "department": [
                        {"id": 20, "name": "技术部", "parentid": 10, "order": 1},
                        {"id": 30, "name": "技术部", "parentid": 11, "order": 2},
                        {"id": 35, "name": "技术部", "parentid": 12, "order": 3},
                        {"id": 40, "name": "运营部", "parentid": 13, "order": 4},
                        {"id": 50, "name": "运营部", "parentid": 14, "order": 5}
                      ]
                    }
                    """);
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertTrue(msg.contains("[技术部] (depts 20, 30, 35)"), msg);
                assertTrue(msg.contains("[运营部] (depts 40, 50)"), msg);
            }
        }

        // 6. Empty department/list still reports allow_partys and active allow_userinfos members.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-ed\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200,
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"soloA\"},{\"userid\":\"soloDisabled\"}]},\"allow_partys\":{\"partyid\":[10,20]}}");
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[]}");
                case "/cgi-bin/user/get" -> "soloA".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"soloA\",\"status\":1,\"department\":[]}")
                        : json(200, "{\"errcode\":0,\"userid\":\"soloDisabled\",\"status\":2,\"department\":[]}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertTrue(msg.contains("allow_partys references: 10, 20"), msg);
                assertTrue(msg.contains("soloA"), msg);
                assertFalse(msg.contains("soloDisabled"), msg);
                assertFalse(msg.contains("[]"), msg);
                assertTrue(msg.contains("no visible department returned by WeCom"), msg);
            }
        }

        // 7. Missing allow_partys department (99) still reports checkable allow_userinfos member (memberA) without flagging visible alice.
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-pm\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": [{"userid": "alice"}, {"userid": "memberA"}]},
                          "allow_partys": {"partyid": [10, 99]}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/get" -> "alice".equals(q.get("userid"))
                        ? json(200, "{\"errcode\":0,\"userid\":\"alice\",\"status\":1,\"department\":[10]}")
                        : json(200, "{\"errcode\":0,\"userid\":\"memberA\",\"status\":1,\"department\":[]}");
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertTrue(msg.contains("99"), msg);
                assertTrue(msg.contains("memberA"), msg);
                assertFalse(msg.contains("alice"), msg);
            }
        }

        // 7b. Mixed batch: tag 5 (40068) + memberA ([]) + memberB (60111) + memberC ([99]) -> all inspected and reported in one error.
        AtomicInteger mixedUserGetCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-mixerr\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200, """
                        {
                          "errcode": 0,
                          "agentid": 1000002,
                          "allow_userinfos": {"user": [{"userid": "memberA"}, {"userid": "memberB"}, {"userid": "memberC"}]},
                          "allow_partys": {"partyid": [10]},
                          "allow_tags": {"tagid": [5]}
                        }
                        """);
                case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
                case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
                case "/cgi-bin/tag/get" -> json(200, "{\"errcode\":40068}");
                case "/cgi-bin/user/get" -> {
                    mixedUserGetCalls.incrementAndGet();
                    yield switch (q.get("userid")) {
                        case "memberA" -> json(200, "{\"errcode\":0,\"userid\":\"memberA\",\"status\":1,\"department\":[]}");
                        case "memberB" -> json(200, "{\"errcode\":60111}");
                        case "memberC" -> json(200, "{\"errcode\":0,\"userid\":\"memberC\",\"status\":1,\"department\":[99]}");
                        default -> json(404, "{}");
                    };
                }
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                String msg = ex.getMessage();
                assertEquals(3, mixedUserGetCalls.get());
                assertTrue(msg.contains("tag 5 (errcode=40068)"), msg);
                assertTrue(msg.contains("memberA, memberC (dept 99)"), msg);
                assertTrue(msg.contains("memberB (errcode=60111)"), msg);
                assertFalse(msg.contains("[]"), msg);
            }
        }

        // 7c. Multiple visible departments failing user/list (60011 + 60003) are collected before aborting.
        AtomicInteger userGetAfterDeptFailure = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> {
            String path = exchange.getRequestURI().getPath();
            Map<String, String> q = parseQuery(exchange.getRequestURI().getRawQuery());
            return switch (path) {
                case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-ul2\",\"expires_in\":7200}");
                case "/cgi-bin/agent/get" -> json(200,
                        "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"extra\"}]},\"allow_partys\":{\"partyid\":[10,20]}}");
                case "/cgi-bin/department/list" -> json(200, """
                        {
                          "errcode": 0,
                          "department": [
                            {"id": 10, "name": "研发部", "parentid": 1, "order": 1},
                            {"id": 20, "name": "产品部", "parentid": 1, "order": 2}
                          ]
                        }
                        """);
                case "/cgi-bin/user/list" -> "10".equals(q.get("department_id"))
                        ? json(200, "{\"errcode\":60011}")
                        : json(200, "{\"errcode\":60003}");
                case "/cgi-bin/user/get" -> {
                    userGetAfterDeptFailure.incrementAndGet();
                    yield json(200, "{\"errcode\":0,\"userid\":\"extra\",\"status\":1,\"department\":[]}");
                }
                default -> json(404, "{}");
            };
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertEquals(0, userGetAfterDeptFailure.get());
                assertTrue(ex.getMessage().contains("dept 10 (errcode=60011), dept 20 (errcode=60003)"), ex.getMessage());
            }
        }

        // 8. Directory API errors (errcode, HTTP 502, timeout, transport drop, malformed JSON) include target IDs
        //    and never leak credentials, access tokens, raw errmsg, or raw exception causes.
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"SECRET-TOK\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
            case "/cgi-bin/tag/get" -> json(200, "{\"errcode\":40068,\"errmsg\":\"invalid tagid raw\"}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "TOP-SECRET", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                WeComClient.WeComApiException ex = assertThrows(WeComClient.WeComApiException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertEquals(40068, ex.errCode());
                assertTrue(ex.getMessage().contains("tagid=5"), ex.getMessage());
                assertFalse(ex.getMessage().contains("TOP-SECRET"), ex.getMessage());
                assertFalse(ex.getMessage().contains("SECRET-TOK"), ex.getMessage());
                assertFalse(ex.getMessage().contains("invalid tagid raw"), ex.getMessage());
            }
        }

        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-ul\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":60011}");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                WeComClient.WeComApiException ex = assertThrows(WeComClient.WeComApiException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertEquals(60011, ex.errCode());
                assertTrue(ex.getMessage().contains("department_id=10"), ex.getMessage());
            }
        }

        CountDownLatch slowTagRelease = new CountDownLatch(1);
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"SECRET-TOK-TO\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_partys\":{\"partyid\":[10]},\"allow_tags\":{\"tagid\":[5]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
            case "/cgi-bin/tag/get" -> {
                try {
                    slowTagRelease.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                yield json(200, "{\"errcode\":0,\"userlist\":[],\"partylist\":[]}");
            }
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "TOP-SECRET-TO",
                    "readTimeoutMs", 100, "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IOException ex = assertThrows(IOException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("tagid=5"), ex.getMessage());
                assertTrue(ex.getMessage().contains("timed out"), ex.getMessage());
                assertNull(ex.getCause());
                assertFalse(ex.getMessage().contains("TOP-SECRET-TO"), ex.getMessage());
                assertFalse(ex.getMessage().contains("SECRET-TOK-TO"), ex.getMessage());
            } finally {
                slowTagRelease.countDown();
            }
        }

        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"SECRET-TOK-IO\",\"expires_in\":7200}");
            case "/cgi-bin/agent/get" -> json(200, "{\"errcode\":0,\"agentid\":1000002,\"allow_userinfos\":{\"user\":[{\"userid\":\"ghost\"}]},\"allow_partys\":{\"partyid\":[10]}}");
            case "/cgi-bin/department/list" -> json(200, "{\"errcode\":0,\"department\":[{\"id\":10,\"name\":\"研发部\",\"parentid\":1}]}");
            case "/cgi-bin/user/list" -> json(200, "{\"errcode\":0,\"userlist\":[]}");
            case "/cgi-bin/user/get" -> {
                exchange.close();
                yield null;
            }
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "TOP-SECRET-IO", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IOException ex = assertThrows(IOException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("userid=ghost"), ex.getMessage());
                assertTrue(ex.getMessage().contains("request failed"), ex.getMessage());
                assertNull(ex.getCause());
                assertFalse(ex.getMessage().contains("TOP-SECRET-IO"), ex.getMessage());
                assertFalse(ex.getMessage().contains("SECRET-TOK-IO"), ex.getMessage());
            }
        }

        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{broken SECRET-RAW-TOKEN");
            default -> json(404, "{}");
        })) {
            var plugin = new WeComIdentityPlugin();
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "TOP-SECRET-JSON", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IOException ex = assertThrows(IOException.class,
                        () -> instance.directory().orElseThrow().readDirectory(Set.of("dom-a")));
                assertTrue(ex.getMessage().contains("malformed JSON"), ex.getMessage());
                assertNull(ex.getCause());
                assertFalse(ex.getMessage().contains("SECRET-RAW-TOKEN"), ex.getMessage());
                assertFalse(ex.getMessage().contains("TOP-SECRET-JSON"), ex.getMessage());
            }
        }
    }

    private void assertMalformedLoginResponse(String authInfoJson, String userGetJson, String expectedMessageFragment) throws Exception {
        AtomicInteger unexpectedCalls = new AtomicInteger();
        try (var server = MockWeComServer.start(exchange -> switch (exchange.getRequestURI().getPath()) {
            case "/cgi-bin/gettoken" -> json(200, "{\"errcode\":0,\"access_token\":\"tok-mal\",\"expires_in\":7200}");
            case "/cgi-bin/auth/getuserinfo" -> json(200, authInfoJson);
            case "/cgi-bin/user/get" -> json(200, userGetJson);
            default -> {
                unexpectedCalls.incrementAndGet();
                yield json(404, "{}");
            }
        })) {
            var plugin = new WeComIdentityPlugin();
            URI callback = URI.create("https://platform.example.com/api/data-query/sso/identity-plugins/wecom/callback");
            try (var instance = plugin.create(Map.of(
                    "corpId", "ww123", "agentId", 1000002, "secret", "s", "apiBaseUrl", server.baseUrl()), FIXED_CLOCK)) {
                IOException ex = assertThrows(IOException.class, () -> instance.redirect().orElseThrow()
                        .completeLogin(new CompleteRequest(callback, Map.of("code", List.of("c1")), Map.of())));
                assertEquals(0, unexpectedCalls.get());
                assertTrue(ex.getMessage().contains(expectedMessageFragment), ex.getMessage());
            }
        }
    }

    private record MockResponse(int status, String body) {}

    private static MockResponse json(int status, String body) {
        return new MockResponse(status, body);
    }

    @FunctionalInterface
    private interface Handler {
        MockResponse handle(HttpExchange exchange) throws IOException;
    }

    private static final class MockWeComServer implements AutoCloseable {
        private final HttpServer server;

        private MockWeComServer(HttpServer server) {
            this.server = server;
        }

        static MockWeComServer start(Handler handler) throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", exchange -> {
                try (exchange) {
                    MockResponse res = handler.handle(exchange);
                    if (res == null) {
                        return;
                    }
                    byte[] bytes = res.body().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                    exchange.sendResponseHeaders(res.status(), bytes.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
            });
            server.start();
            return new MockWeComServer(server);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> result = new HashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                result.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            } else {
                result.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return result;
    }
}
