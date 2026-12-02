package io.ontomato.plugins.identity.wecom;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import io.ontomato.dataengine.identity.spi.DirectorySnapshot;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.DomainDirectorySnapshot;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.ManagedScope;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.SnapshotMember;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.SnapshotOrganization;
import io.ontomato.dataengine.identity.spi.IdentityPlugin;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComAgentScope;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComDepartment;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComTagMembers;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComUser;

/**
 * WeCom (Enterprise WeChat) self-built app identity plugin supporting redirect SSO
 * (system browser Web Login + in-app WebView OAuth2 silent login) and full-snapshot
 * department and member directory synchronization.
 */
public final class WeComIdentityPlugin implements IdentityPlugin {

    private static final String FALLBACK_VERSION = "1.0.0";
    private static final Comparator<WeComDepartment> DEPT_ORDER = Comparator
            .comparingLong(WeComDepartment::order)
            .thenComparingLong(WeComDepartment::id);

    @Override
    public Description describe() {
        String version = WeComIdentityPlugin.class.getPackage().getImplementationVersion();
        return new Description(
                version != null && !version.isBlank() ? version : FALLBACK_VERSION,
                Map.of("zh-CN", "企业微信", "en", "WeCom"),
                new Icon("builtin", "building", null),
                Map.of("zh-CN", "使用企业微信登录", "en", "Sign in with WeCom"),
                Map.of(
                        "zh-CN", "同步企业微信自建应用可见部门树与成员归属",
                        "en", "Sync visible departments and member assignments from a WeCom self-built app"));
    }

    @Override
    public Instance create(Map<String, Object> settings) {
        return create(settings, Clock.systemUTC());
    }

    Instance create(Map<String, Object> settings, Clock clock) {
        WeComConfig config = WeComConfig.fromSettings(settings);
        return new WeComInstance(config, new WeComClient(config, clock), clock);
    }

    private static final class WeComInstance implements Instance, RedirectHandler, DirectoryHandler {
        private final WeComConfig config;
        private final WeComClient client;
        private final Clock clock;

        private WeComInstance(WeComConfig config, WeComClient client, Clock clock) {
            this.config = config;
            this.client = client;
            this.clock = clock;
        }

        @Override
        public Optional<RedirectHandler> redirect() {
            return Optional.of(this);
        }

        @Override
        public Optional<DirectoryHandler> directory() {
            return Optional.of(this);
        }

        @Override
        public BeginResult beginLogin(BeginRequest request) {
            String callback = WeComClient.encode(request.callbackUri().toString());
            String state = WeComClient.encode(request.flowId());
            String corpId = WeComClient.encode(config.corpId());
            String agentId = WeComClient.encode(config.agentId());
            boolean inWeComWebView = request.userAgent() != null
                    && request.userAgent().toLowerCase(Locale.ROOT).contains("wxwork");
            URI authorizeUri;
            if (inWeComWebView) {
                authorizeUri = URI.create(config.oauthBaseUrl()
                        + "/connect/oauth2/authorize?appid=" + corpId
                        + "&redirect_uri=" + callback
                        + "&response_type=code&scope=snsapi_base"
                        + "&state=" + state
                        + "&agentid=" + agentId
                        + "#wechat_redirect");
            } else {
                String lang = request.locale() != null
                        && request.locale().toLowerCase(Locale.ROOT).startsWith("en") ? "en" : "zh";
                authorizeUri = URI.create(config.webLoginBaseUrl()
                        + "/wwlogin/sso/login?login_type=CorpApp"
                        + "&appid=" + corpId
                        + "&agentid=" + agentId
                        + "&redirect_uri=" + callback
                        + "&state=" + state
                        + "&lang=" + lang);
            }
            return new BeginResult(authorizeUri, "state", Map.of());
        }

        @Override
        public Optional<RedirectIdentity> completeLogin(CompleteRequest request) throws Exception {
            List<String> codes = request.parameters().get("code");
            if (codes == null || codes.size() != 1 || codes.getFirst().isBlank()) {
                return Optional.empty();
            }
            Optional<String> rawUserId = client.getUserIdentityByCode(codes.getFirst().trim());
            if (rawUserId.isEmpty()) {
                return Optional.empty();
            }
            // Enforce the same self-built app visible-range and active-status boundary for both Web Login and WebView OAuth2.
            Optional<WeComUser> user = client.getUserForLogin(rawUserId.get());
            if (user.isEmpty() || user.get().isInactive()) {
                return Optional.empty();
            }
            String loginCode = config.normalizeLoginCode(user.get().userId());
            VerifiedExternalIdentity identity = new VerifiedExternalIdentity(
                    loginCode, user.get().name(), null, null, null, null);
            return Optional.of(new RedirectIdentity(identity, config.domainHint()));
        }

        @Override
        public DirectorySnapshot readDirectory(Set<String> targetDomainIds) throws Exception {
            WeComAgentScope agentScope = client.getAgentVisibleScope(config.agentId());
            List<WeComDepartment> departments = client.listDepartments();
            if (departments.isEmpty()) {
                throw new IllegalStateException(
                        "WeCom department/list returned no visible departments; configure visible departments for the self-built app");
            }

            DepartmentTree tree = buildDepartmentTree(departments);
            for (Long partyId : agentScope.allowPartyIds()) {
                if (!tree.pathsByDeptId().containsKey(partyId)) {
                    throw new IllegalStateException(
                            "WeCom agent/get allow_partys references department " + partyId + " missing from department/list");
                }
            }

            Map<String, MemberAccumulator> membersByLogin = new LinkedHashMap<>();
            for (WeComDepartment dept : tree.orderedDepartments()) {
                List<String> deptPath = tree.pathsByDeptId().get(dept.id());
                for (WeComUser user : client.listDepartmentUsers(dept.id())) {
                    if (user.isInactive()) {
                        continue;
                    }
                    String loginCode = config.normalizeLoginCode(user.userId());
                    MemberAccumulator acc = membersByLogin.computeIfAbsent(loginCode, ignored -> new MemberAccumulator());
                    if (acc.userName == null && user.name() != null) {
                        acc.userName = user.name();
                    }
                    acc.orgPaths.add(deptPath);
                }
            }

            // Verify every individually-granted or tag-granted active member is represented under a visible department;
            // fail fast on any user/get error (including 60011/60111) or active member with no visible department so
            // full-snapshot sync never silently treats an unverifiable or outside-department member as absent.
            Set<String> extraAuthorizedUserIds = new LinkedHashSet<>(agentScope.allowUserIds());
            for (Long tagId : agentScope.allowTagIds()) {
                WeComTagMembers tagMembers = client.getTagMembers(tagId);
                for (Long partyId : tagMembers.partyIds()) {
                    if (!tree.pathsByDeptId().containsKey(partyId)) {
                        throw new IllegalStateException(
                                "WeCom visible tag references a department missing from department/list");
                    }
                }
                extraAuthorizedUserIds.addAll(tagMembers.userIds());
            }
            for (String extraUserId : extraAuthorizedUserIds) {
                if (membersByLogin.containsKey(config.normalizeLoginCode(extraUserId))) {
                    continue;
                }
                WeComUser user = client.requireUser(extraUserId);
                if (user.isInactive()) {
                    continue;
                }
                List<List<String>> visiblePaths = user.departmentIds().stream()
                        .map(tree.pathsByDeptId()::get)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                if (visiblePaths.isEmpty()) {
                    throw new IllegalStateException(
                            "WeCom self-built app visible range includes an active member with no visible department; "
                                    + "grant the member's department to the app visible range");
                }
                String loginCode = config.normalizeLoginCode(user.userId());
                MemberAccumulator acc = membersByLogin.computeIfAbsent(loginCode, ignored -> new MemberAccumulator());
                if (acc.userName == null && user.name() != null) {
                    acc.userName = user.name();
                }
                acc.orgPaths.addAll(visiblePaths);
            }

            List<SnapshotMember> members = new ArrayList<>(membersByLogin.size());
            for (Map.Entry<String, MemberAccumulator> entry : membersByLogin.entrySet()) {
                String loginCode = entry.getKey();
                MemberAccumulator acc = entry.getValue();
                VerifiedExternalIdentity profile = new VerifiedExternalIdentity(
                        loginCode, acc.userName, null, null, null, null);
                members.add(new SnapshotMember(loginCode, profile, List.copyOf(acc.orgPaths), Map.of()));
            }

            ManagedScope scope = new ManagedScope(List.of(config.rootOrgPath()), List.of(), config.absencePolicy());
            List<DomainDirectorySnapshot> domains = targetDomainIds.stream()
                    .map(domainId -> new DomainDirectorySnapshot(
                            domainId, scope, tree.organizations(), members, List.of()))
                    .toList();
            String generatedAt = clock.instant().toString();
            return new DirectorySnapshot("wecom-" + generatedAt, generatedAt, domains, List.of(), List.of());
        }

        private DepartmentTree buildDepartmentTree(List<WeComDepartment> departments) {
            Map<Long, WeComDepartment> byId = new LinkedHashMap<>();
            for (WeComDepartment dept : departments) {
                if (byId.put(dept.id(), dept) != null) {
                    throw new IllegalStateException("WeCom department/list returned duplicate department id: " + dept.id());
                }
            }
            Map<Long, List<WeComDepartment>> childrenByParent = new HashMap<>();
            List<WeComDepartment> visibleRoots = new ArrayList<>();
            for (WeComDepartment dept : departments) {
                if (dept.parentId() == 0 || !byId.containsKey(dept.parentId())) {
                    visibleRoots.add(dept);
                } else {
                    childrenByParent.computeIfAbsent(dept.parentId(), ignored -> new ArrayList<>()).add(dept);
                }
            }
            visibleRoots.sort(DEPT_ORDER);
            childrenByParent.values().forEach(list -> list.sort(DEPT_ORDER));

            List<WeComDepartment> ordered = new ArrayList<>(departments.size());
            Map<Long, List<String>> pathsByDeptId = new LinkedHashMap<>();
            Map<List<String>, Long> seenTargetPaths = new HashMap<>();
            Set<Long> visited = new HashSet<>();
            LinkedHashSet<List<String>> orgPaths = new LinkedHashSet<>();
            if (!config.rootOrgPath().isEmpty()) {
                orgPaths.add(config.rootOrgPath());
            }

            for (WeComDepartment root : visibleRoots) {
                List<String> rootPath = (root.parentId() == 0 && !config.includeRootDepartment())
                        ? config.rootOrgPath()
                        : appendSegment(config.rootOrgPath(), root.name());
                traverseDepartment(root, rootPath, childrenByParent, visited, ordered,
                        pathsByDeptId, seenTargetPaths, orgPaths);
            }
            if (visited.size() != byId.size()) {
                throw new IllegalStateException("WeCom department/list contains a parent cycle or unreachable department");
            }

            List<SnapshotOrganization> organizations = orgPaths.stream().map(SnapshotOrganization::new).toList();
            return new DepartmentTree(List.copyOf(ordered), Map.copyOf(pathsByDeptId), organizations);
        }

        private void traverseDepartment(
                WeComDepartment dept,
                List<String> mappedPath,
                Map<Long, List<WeComDepartment>> childrenByParent,
                Set<Long> visited,
                List<WeComDepartment> ordered,
                Map<Long, List<String>> pathsByDeptId,
                Map<List<String>, Long> seenTargetPaths,
                LinkedHashSet<List<String>> orgPaths) {
            if (!visited.add(dept.id())) {
                throw new IllegalStateException("WeCom department cycle detected at department id: " + dept.id());
            }
            if (!mappedPath.isEmpty()) {
                Long existing = seenTargetPaths.putIfAbsent(mappedPath, dept.id());
                if (existing != null) {
                    throw new IllegalStateException("Duplicate target organization path " + mappedPath
                            + " mapped from WeCom departments " + existing + " and " + dept.id());
                }
                orgPaths.add(mappedPath);
            }
            ordered.add(dept);
            pathsByDeptId.put(dept.id(), mappedPath);
            for (WeComDepartment child : childrenByParent.getOrDefault(dept.id(), List.of())) {
                traverseDepartment(child, appendSegment(mappedPath, child.name()), childrenByParent,
                        visited, ordered, pathsByDeptId, seenTargetPaths, orgPaths);
            }
        }

        private static List<String> appendSegment(List<String> base, String segment) {
            List<String> path = new ArrayList<>(base.size() + 1);
            path.addAll(base);
            path.add(segment);
            return List.copyOf(path);
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private record DepartmentTree(
            List<WeComDepartment> orderedDepartments,
            Map<Long, List<String>> pathsByDeptId,
            List<SnapshotOrganization> organizations) {}

    private static final class MemberAccumulator {
        String userName;
        final LinkedHashSet<List<String>> orgPaths = new LinkedHashSet<>();
    }
}
