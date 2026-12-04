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
import java.util.stream.Collectors;

import io.ontomato.dataengine.identity.spi.DirectorySnapshot;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.DomainDirectorySnapshot;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.ManagedScope;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.SnapshotMember;
import io.ontomato.dataengine.identity.spi.DirectorySnapshot.SnapshotOrganization;
import io.ontomato.dataengine.identity.spi.IdentityPlugin;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComAgentScope;
import io.ontomato.plugins.identity.wecom.WeComClient.WeComApiException;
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
    private static final int MAX_LISTED_ITEMS = 10;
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
                List<String> problems = new ArrayList<>();
                List<String> allowPartyIds = agentScope.allowPartyIds().stream()
                        .distinct().map(Object::toString).toList();
                problems.add(allowPartyIds.isEmpty()
                        ? "WeCom department/list returned no visible departments; configure visible departments for the self-built app"
                        : "WeCom department/list returned no visible departments (allow_partys references: "
                                + formatList(allowPartyIds) + "); configure visible departments for the self-built app");
                verifyExtraAuthorizedScope(agentScope, Map.of(), null, problems);
                throw new IllegalStateException(String.join(". ", problems));
            }

            DepartmentTree tree = buildDepartmentTree(departments);
            List<String> missingAllowPartyIds = agentScope.allowPartyIds().stream()
                    .filter(partyId -> !tree.pathsByDeptId().containsKey(partyId))
                    .distinct().map(Object::toString).toList();
            if (!missingAllowPartyIds.isEmpty()) {
                List<String> problems = new ArrayList<>();
                problems.add("WeCom agent/get allow_partys references departments missing from department/list: "
                        + formatList(missingAllowPartyIds) + "; verify the self-built app visible departments in WeCom");
                verifyExtraAuthorizedScope(agentScope, tree.pathsByDeptId(), null, problems);
                throw new IllegalStateException(String.join(". ", problems));
            }

            Map<String, MemberAccumulator> membersByLogin = new LinkedHashMap<>();
            List<String> unreadableDepts = new ArrayList<>();
            WeComApiException firstDeptError = null;
            for (WeComDepartment dept : tree.orderedDepartments()) {
                List<WeComUser> deptUsers;
                try {
                    deptUsers = client.listDepartmentUsers(dept.id());
                } catch (WeComApiException e) {
                    if (!e.isDepartmentScopeError()) {
                        throw e;
                    }
                    if (firstDeptError == null) {
                        firstDeptError = e;
                    }
                    unreadableDepts.add("dept " + dept.id() + " (errcode=" + e.errCode() + ")");
                    continue;
                }
                List<String> deptPath = tree.pathsByDeptId().get(dept.id());
                for (WeComUser user : deptUsers) {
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
            if (!unreadableDepts.isEmpty()) {
                if (unreadableDepts.size() == 1) {
                    throw firstDeptError;
                }
                throw new IllegalStateException("WeCom user/list failed for visible departments: "
                        + formatList(unreadableDepts) + "; verify the self-built app visible departments in WeCom");
            }

            // Verify every individually-granted or tag-granted active member is represented under a visible department;
            // collect per-object scope errors (such as user/get 60011/60111) with visible-range issues, and fail fast on other errors.
            List<String> problems = new ArrayList<>();
            verifyExtraAuthorizedScope(agentScope, tree.pathsByDeptId(), membersByLogin, problems);
            if (!problems.isEmpty()) {
                throw new IllegalStateException(String.join(". ", problems));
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

        private void verifyExtraAuthorizedScope(
                WeComAgentScope agentScope,
                Map<Long, List<String>> pathsByDeptId,
                Map<String, MemberAccumulator> membersByLogin,
                List<String> problems) throws Exception {
            Set<String> extraUserIds = new LinkedHashSet<>(agentScope.allowUserIds());
            List<String> missingTagDepts = new ArrayList<>();
            Set<String> seenTagDepts = new HashSet<>();
            List<String> unreadableTags = new ArrayList<>();
            WeComApiException firstTagError = null;
            for (Long tagId : new LinkedHashSet<>(agentScope.allowTagIds())) {
                WeComTagMembers tagMembers;
                try {
                    tagMembers = client.getTagMembers(tagId);
                } catch (WeComApiException e) {
                    if (!e.isTagScopeError()) {
                        throw e;
                    }
                    if (firstTagError == null) {
                        firstTagError = e;
                    }
                    unreadableTags.add("tag " + tagId + " (errcode=" + e.errCode() + ")");
                    continue;
                }
                for (Long partyId : tagMembers.partyIds()) {
                    if (!pathsByDeptId.containsKey(partyId)) {
                        String entry = "tag " + tagId + " -> dept " + partyId;
                        if (seenTagDepts.add(entry)) {
                            missingTagDepts.add(entry);
                        }
                    }
                }
                extraUserIds.addAll(tagMembers.userIds());
            }

            Set<String> checkedLogins = new HashSet<>();
            Map<String, String> noVisibleDeptMembers = new LinkedHashMap<>();
            List<String> unreadableMembers = new ArrayList<>();
            WeComApiException firstMemberError = null;
            boolean anyEmptyDepartment = false;
            for (String extraUserId : extraUserIds) {
                String normalizedExtra = config.normalizeLoginCode(extraUserId);
                if ((membersByLogin != null && membersByLogin.containsKey(normalizedExtra))
                        || !checkedLogins.add(normalizedExtra)) {
                    continue;
                }
                WeComUser user;
                try {
                    user = client.requireUser(extraUserId);
                } catch (WeComApiException e) {
                    if (!e.isMemberScopeError()) {
                        throw e;
                    }
                    if (firstMemberError == null) {
                        firstMemberError = e;
                    }
                    unreadableMembers.add(extraUserId + " (errcode=" + e.errCode() + ")");
                    continue;
                }
                if (user.isInactive()) {
                    continue;
                }
                String loginCode = config.normalizeLoginCode(user.userId());
                if (membersByLogin != null && membersByLogin.containsKey(loginCode)) {
                    continue;
                }
                List<List<String>> visiblePaths = user.departmentIds().stream()
                        .map(pathsByDeptId::get)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                if (visiblePaths.isEmpty()) {
                    if (noVisibleDeptMembers.putIfAbsent(loginCode, formatMember(user)) == null
                            && user.departmentIds().isEmpty()) {
                        anyEmptyDepartment = true;
                    }
                    continue;
                }
                if (membersByLogin != null) {
                    MemberAccumulator acc = membersByLogin.computeIfAbsent(loginCode, ignored -> new MemberAccumulator());
                    if (acc.userName == null && user.name() != null) {
                        acc.userName = user.name();
                    }
                    acc.orgPaths.addAll(visiblePaths);
                }
            }

            if (problems.isEmpty() && missingTagDepts.isEmpty() && noVisibleDeptMembers.isEmpty()) {
                if (unreadableTags.size() == 1 && unreadableMembers.isEmpty()) {
                    throw firstTagError;
                }
                if (unreadableMembers.size() == 1 && unreadableTags.isEmpty()) {
                    throw firstMemberError;
                }
            }
            if (!missingTagDepts.isEmpty()) {
                problems.add("WeCom visible tags reference departments missing from department/list: "
                        + formatList(missingTagDepts)
                        + "; add those departments to the app visible range or remove them from visible tags");
            }
            if (!unreadableTags.isEmpty()) {
                problems.add("WeCom visible tags failed tag/get: " + formatList(unreadableTags)
                        + "; verify or remove those tags from the app visible range");
            }
            String source = agentScope.allowTagIds().isEmpty()
                    ? "individually allowed members"
                    : (agentScope.allowUserIds().isEmpty()
                            ? "visible tags"
                            : "individually allowed members or visible tags");
            if (!noVisibleDeptMembers.isEmpty()) {
                String header = anyEmptyDepartment
                        ? "WeCom visible range includes active members with no visible department returned by WeCom (their departments are outside the app visible range): "
                        : "WeCom visible range includes active members with no visible department (their departments are outside the app visible range): ";
                problems.add(header + formatList(List.copyOf(noVisibleDeptMembers.values()))
                        + "; add their departments to the app visible range or remove them from " + source);
            }
            if (!unreadableMembers.isEmpty()) {
                problems.add("WeCom visible range includes members unreadable via user/get: "
                        + formatList(unreadableMembers) + "; verify these accounts or remove them from " + source);
            }
        }

        private DepartmentTree buildDepartmentTree(List<WeComDepartment> departments) {
            Map<Long, WeComDepartment> byId = new LinkedHashMap<>();
            List<String> duplicateDeptIds = new ArrayList<>();
            Set<Long> seenDuplicateIds = new HashSet<>();
            for (WeComDepartment dept : departments) {
                if (byId.putIfAbsent(dept.id(), dept) != null && seenDuplicateIds.add(dept.id())) {
                    duplicateDeptIds.add(Long.toString(dept.id()));
                }
            }
            if (!duplicateDeptIds.isEmpty()) {
                throw new IllegalStateException(
                        "WeCom department/list returned duplicate department ids: " + formatList(duplicateDeptIds));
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
            Map<List<String>, List<Long>> deptIdsByTargetPath = new LinkedHashMap<>();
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
                        pathsByDeptId, deptIdsByTargetPath, orgPaths);
            }
            List<String> treeProblems = new ArrayList<>();
            if (visited.size() != byId.size()) {
                List<String> unreachableIds = byId.keySet().stream()
                        .filter(id -> !visited.contains(id))
                        .map(Object::toString)
                        .toList();
                treeProblems.add("WeCom department/list contains a parent cycle or unreachable departments: "
                        + formatList(unreachableIds));
            }
            List<String> duplicatePaths = deptIdsByTargetPath.entrySet().stream()
                    .filter(entry -> entry.getValue().size() > 1)
                    .map(entry -> entry.getKey() + " (depts "
                            + entry.getValue().stream().map(Object::toString).collect(Collectors.joining(", ")) + ")")
                    .toList();
            if (!duplicatePaths.isEmpty()) {
                treeProblems.add("Duplicate target organization paths mapped from WeCom departments: "
                        + formatList(duplicatePaths)
                        + "; rename duplicate departments or adjust rootOrgPath/visible range");
            }
            if (!treeProblems.isEmpty()) {
                throw new IllegalStateException(String.join(". ", treeProblems));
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
                Map<List<String>, List<Long>> deptIdsByTargetPath,
                LinkedHashSet<List<String>> orgPaths) {
            if (!visited.add(dept.id())) {
                throw new IllegalStateException("WeCom department cycle detected at department id: " + dept.id());
            }
            if (!mappedPath.isEmpty()) {
                deptIdsByTargetPath.computeIfAbsent(mappedPath, ignored -> new ArrayList<>()).add(dept.id());
                orgPaths.add(mappedPath);
            }
            ordered.add(dept);
            pathsByDeptId.put(dept.id(), mappedPath);
            for (WeComDepartment child : childrenByParent.getOrDefault(dept.id(), List.of())) {
                traverseDepartment(child, appendSegment(mappedPath, child.name()), childrenByParent,
                        visited, ordered, pathsByDeptId, deptIdsByTargetPath, orgPaths);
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

    private static String formatMember(WeComUser user) {
        List<Long> depts = user.departmentIds().stream().distinct().toList();
        if (depts.isEmpty()) {
            return user.userId();
        }
        return user.userId() + " (dept "
                + depts.stream().map(Object::toString).collect(Collectors.joining(", ")) + ")";
    }

    private static String formatList(List<String> items) {
        if (items.size() <= MAX_LISTED_ITEMS) {
            return String.join(", ", items);
        }
        return String.join(", ", items.subList(0, MAX_LISTED_ITEMS))
                + ", and " + (items.size() - MAX_LISTED_ITEMS) + " more";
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
