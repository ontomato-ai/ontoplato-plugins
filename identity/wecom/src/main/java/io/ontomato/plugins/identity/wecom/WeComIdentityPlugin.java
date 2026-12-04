package io.ontomato.plugins.identity.wecom;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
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
    /**
     * Code-point cap for plugin validation error messages so that even after OntoPlato prepends
     * "Identity plugin [<id>] readDirectory failed (IllegalStateException): ", the combined
     * operator message stays safely within the platform's 500-code-point limit.
     */
    static final int MAX_ERROR_MESSAGE_CODE_POINTS = 420;
    static final int MAX_LISTED_ITEMS = 5;
    private static final int MAX_INLINE_USER_ID_CODE_POINTS = 64;
    private static final int MAX_INLINE_DEPT_IDS = 3;
    private static final int MAX_INLINE_DUPLICATE_PATH_DEPT_IDS = 4;
    private static final int MAX_INLINE_PATH_CODE_POINTS = 80;
    private static final String ELLIPSIS = "...";
    private static final String ITEM_SEPARATOR = ", ";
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
                ScopeIssues emptyDeptScopeIssues = inspectExtraAuthorizedScope(agentScope, Map.of(), null);
                throw new IllegalStateException(formatEmptyDepartmentsMessage(
                        agentScope.allowPartyIds(), emptyDeptScopeIssues));
            }

            DepartmentTree tree = buildDepartmentTree(departments);
            Set<Long> missingAllowPartyIds = new LinkedHashSet<>();
            for (Long partyId : agentScope.allowPartyIds()) {
                if (!tree.pathsByDeptId().containsKey(partyId)) {
                    missingAllowPartyIds.add(partyId);
                }
            }
            if (!missingAllowPartyIds.isEmpty()) {
                ScopeIssues extraScopeIssues = inspectExtraAuthorizedScope(
                        agentScope, tree.pathsByDeptId(), null);
                throw new IllegalStateException(formatMissingAllowPartyMessage(
                        missingAllowPartyIds, extraScopeIssues));
            }

            Map<String, MemberAccumulator> membersByLogin = new LinkedHashMap<>();
            List<ErrorItem> unreadableDepartments = new ArrayList<>();
            Set<Long> seenUnreadableDepts = new HashSet<>();
            WeComApiException singleUnreadableDeptError = null;
            for (WeComDepartment dept : tree.orderedDepartments()) {
                List<WeComUser> deptUsers;
                try {
                    deptUsers = client.listDepartmentUsers(dept.id());
                } catch (WeComApiException e) {
                    if (!e.isDepartmentScopeError()) {
                        throw e;
                    }
                    if (seenUnreadableDepts.add(dept.id())) {
                        if (unreadableDepartments.isEmpty()) {
                            singleUnreadableDeptError = e;
                        }
                        unreadableDepartments.add(ErrorItem.atomic("dept " + dept.id() + " (errcode=" + e.errCode() + ")"));
                    }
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
            if (!unreadableDepartments.isEmpty()) {
                if (unreadableDepartments.size() == 1) {
                    throw singleUnreadableDeptError;
                }
                throw new IllegalStateException(formatBoundedItems(
                        "WeCom user/list failed for visible departments: ",
                        List.copyOf(unreadableDepartments),
                        "; verify the self-built app visible departments in WeCom"));
            }

            // Verify every individually-granted or tag-granted active member is represented under a visible department;
            // fail fast on systemic API/network errors and collect all per-tag / per-member scope issues before throwing
            // so operators can fix every misconfigured tag or member in one pass without writing an incomplete snapshot.
            ScopeIssues scopeIssues = inspectExtraAuthorizedScope(agentScope, tree.pathsByDeptId(), membersByLogin);
            if (!scopeIssues.isEmpty()) {
                if (scopeIssues.memberIssues().isEmpty()) {
                    if (scopeIssues.unreadableTagCount() == 1 && scopeIssues.missingTagDeptCount() == 0) {
                        throw scopeIssues.singleUnreadableTagError();
                    }
                    throw new IllegalStateException(formatTagScopeErrorMessage(
                            scopeIssues.tagIssues(),
                            scopeIssues.missingTagDeptCount(),
                            scopeIssues.distinctTagsWithMissingDepts(),
                            scopeIssues.unreadableTagCount()));
                }
                if (scopeIssues.tagIssues().isEmpty()) {
                    if (scopeIssues.unreadableMemberCount() == 1 && scopeIssues.noVisibleDeptCount() == 0) {
                        throw scopeIssues.singleUnreadableMemberError();
                    }
                    throw new IllegalStateException(formatMemberScopeErrorMessage(
                            scopeIssues.memberIssues(),
                            scopeIssues.noVisibleDeptCount(),
                            scopeIssues.unreadableMemberCount(),
                            scopeIssues.anyEmptyDepartmentList(),
                            scopeIssues.missingFromAllowUsers(),
                            scopeIssues.missingFromAllowTags()));
                }
                throw new IllegalStateException(formatCombinedTagAndMemberScopeErrorMessage(scopeIssues));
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

        private ScopeIssues inspectExtraAuthorizedScope(
                WeComAgentScope agentScope,
                Map<Long, List<String>> pathsByDeptId,
                Map<String, MemberAccumulator> membersByLogin) throws Exception {
            Set<String> extraAuthorizedUserIds = new LinkedHashSet<>();
            Set<String> allowUserLogins = new HashSet<>();
            for (String userId : agentScope.allowUserIds()) {
                extraAuthorizedUserIds.add(userId);
                allowUserLogins.add(config.normalizeLoginCode(userId));
            }
            Set<String> tagUserLogins = new HashSet<>();
            Map<String, ErrorItem> tagIssues = new LinkedHashMap<>();
            Set<Long> tagsWithMissingDepts = new LinkedHashSet<>();
            int missingTagDeptCount = 0;
            int unreadableTagCount = 0;
            WeComApiException singleUnreadableTagError = null;
            for (Long tagId : new LinkedHashSet<>(agentScope.allowTagIds())) {
                WeComTagMembers tagMembers;
                try {
                    tagMembers = client.getTagMembers(tagId);
                } catch (WeComApiException e) {
                    if (!e.isTagScopeError()) {
                        throw e;
                    }
                    String text = "tag " + tagId + " (errcode=" + e.errCode() + ")";
                    if (tagIssues.putIfAbsent(text, ErrorItem.atomic(text)) == null) {
                        if (unreadableTagCount == 0) {
                            singleUnreadableTagError = e;
                        }
                        unreadableTagCount++;
                    }
                    continue;
                }
                for (Long partyId : tagMembers.partyIds()) {
                    if (!pathsByDeptId.containsKey(partyId)) {
                        String text = "tag " + tagId + " -> dept " + partyId;
                        if (tagIssues.putIfAbsent(text, ErrorItem.atomic(text)) == null) {
                            missingTagDeptCount++;
                            tagsWithMissingDepts.add(tagId);
                        }
                    }
                }
                for (String userId : tagMembers.userIds()) {
                    extraAuthorizedUserIds.add(userId);
                    tagUserLogins.add(config.normalizeLoginCode(userId));
                }
            }

            Set<String> checkedExtraLogins = new HashSet<>();
            Map<String, ErrorItem> memberIssuesByLogin = new LinkedHashMap<>();
            int noVisibleDeptCount = 0;
            int unreadableMemberCount = 0;
            WeComApiException singleUnreadableMemberError = null;
            boolean anyEmptyDepartmentList = false;
            boolean missingFromAllowUsers = false;
            boolean missingFromAllowTags = false;
            for (String extraUserId : extraAuthorizedUserIds) {
                String normalizedExtraLogin = config.normalizeLoginCode(extraUserId);
                if ((membersByLogin != null && membersByLogin.containsKey(normalizedExtraLogin))
                        || !checkedExtraLogins.add(normalizedExtraLogin)) {
                    continue;
                }
                WeComUser user;
                try {
                    user = client.requireUser(extraUserId);
                } catch (WeComApiException e) {
                    if (!e.isMemberScopeError()) {
                        throw e;
                    }
                    if (memberIssuesByLogin.putIfAbsent(
                            normalizedExtraLogin, buildUnreadableMemberItem(extraUserId, e.errCode())) == null) {
                        if (unreadableMemberCount == 0) {
                            singleUnreadableMemberError = e;
                        }
                        unreadableMemberCount++;
                    }
                    if (allowUserLogins.contains(normalizedExtraLogin)) {
                        missingFromAllowUsers = true;
                    }
                    if (tagUserLogins.contains(normalizedExtraLogin)) {
                        missingFromAllowTags = true;
                    }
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
                    if (memberIssuesByLogin.putIfAbsent(
                            loginCode, buildMemberWithoutVisibleDepartmentItem(user)) == null) {
                        noVisibleDeptCount++;
                        if (user.departmentIds().isEmpty()) {
                            anyEmptyDepartmentList = true;
                        }
                    }
                    if (allowUserLogins.contains(normalizedExtraLogin) || allowUserLogins.contains(loginCode)) {
                        missingFromAllowUsers = true;
                    }
                    if (tagUserLogins.contains(normalizedExtraLogin) || tagUserLogins.contains(loginCode)) {
                        missingFromAllowTags = true;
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
            return new ScopeIssues(
                    List.copyOf(tagIssues.values()),
                    missingTagDeptCount,
                    tagsWithMissingDepts.size(),
                    unreadableTagCount,
                    singleUnreadableTagError,
                    List.copyOf(memberIssuesByLogin.values()),
                    noVisibleDeptCount,
                    unreadableMemberCount,
                    singleUnreadableMemberError,
                    anyEmptyDepartmentList,
                    missingFromAllowUsers,
                    missingFromAllowTags);
        }

        private DepartmentTree buildDepartmentTree(List<WeComDepartment> departments) {
            Map<Long, WeComDepartment> byId = new LinkedHashMap<>();
            Set<Long> duplicateDeptIds = new LinkedHashSet<>();
            for (WeComDepartment dept : departments) {
                if (byId.putIfAbsent(dept.id(), dept) != null) {
                    duplicateDeptIds.add(dept.id());
                }
            }
            if (!duplicateDeptIds.isEmpty()) {
                List<String> items = duplicateDeptIds.stream().map(Object::toString).toList();
                String prefix = items.size() == 1
                        ? "WeCom department/list returned duplicate department id: "
                        : "WeCom department/list returned duplicate department ids: ";
                throw new IllegalStateException(formatBoundedMessage(prefix, items, ""));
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
            if (visited.size() != byId.size()) {
                List<String> unreachableIds = byId.keySet().stream()
                        .filter(id -> !visited.contains(id))
                        .map(Object::toString)
                        .toList();
                String prefix = unreachableIds.size() == 1
                        ? "WeCom department/list contains a parent cycle or unreachable department: "
                        : "WeCom department/list contains a parent cycle or unreachable departments: ";
                throw new IllegalStateException(formatBoundedMessage(prefix, unreachableIds, ""));
            }

            List<ErrorItem> duplicatePathEntries = new ArrayList<>();
            for (Map.Entry<List<String>, List<Long>> entry : deptIdsByTargetPath.entrySet()) {
                if (entry.getValue().size() > 1) {
                    duplicatePathEntries.add(buildDuplicatePathItem(entry.getKey(), entry.getValue()));
                }
            }
            if (!duplicatePathEntries.isEmpty()) {
                String prefix = duplicatePathEntries.size() == 1
                        ? "Duplicate target organization path mapped from WeCom departments: "
                        : "Duplicate target organization paths mapped from WeCom departments: ";
                throw new IllegalStateException(formatBoundedItems(
                        prefix,
                        duplicatePathEntries,
                        "; rename duplicate departments or adjust rootOrgPath/visible range"));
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

    private static String formatMissingAllowPartyMessage(Set<Long> missingAllowPartyIds, ScopeIssues extraScopeIssues) {
        if (extraScopeIssues.isEmpty()) {
            List<ErrorItem> items = missingAllowPartyIds.stream()
                    .map(id -> ErrorItem.atomic(Long.toString(id)))
                    .toList();
            String prefix = items.size() == 1
                    ? "WeCom agent/get allow_partys references department missing from department/list: "
                    : "WeCom agent/get allow_partys references departments missing from department/list: ";
            return formatBoundedItems(
                    prefix,
                    items,
                    "; verify the self-built app visible departments in WeCom");
        }
        List<ErrorItem> allowPartyItems = missingAllowPartyIds.stream()
                .map(id -> ErrorItem.atomic("allow_partys dept " + id))
                .toList();
        List<List<ErrorItem>> groups = List.of(
                allowPartyItems, extraScopeIssues.tagIssues(), extraScopeIssues.memberIssues());
        String prefix;
        String suffix;
        if (extraScopeIssues.memberIssues().isEmpty()) {
            prefix = "WeCom visible range references missing departments and tag errors: ";
            suffix = "; verify the self-built app visible departments and tags in WeCom";
        } else if (extraScopeIssues.noVisibleDeptCount() == 0) {
            prefix = "WeCom visible range references missing departments and members unreadable via user/get: ";
            suffix = "; verify the app visible departments and remove or fix unreadable accounts";
        } else {
            prefix = extraScopeIssues.anyEmptyDepartmentList()
                    ? "WeCom visible range has missing departments and members with no visible department returned by WeCom (outside visible range): "
                    : "WeCom visible range has missing departments and members with no visible department (outside visible range): ";
            suffix = "; add their departments to the app visible range or remove them from "
                    + memberSourcePhrase(extraScopeIssues.missingFromAllowUsers(), extraScopeIssues.missingFromAllowTags());
        }
        return formatCategorizedBoundedItems(prefix, groups, suffix);
    }

    private static String formatEmptyDepartmentsMessage(List<Long> rawAllowPartyIds, ScopeIssues scopeIssues) {
        Set<Long> allowPartyIds = new LinkedHashSet<>(rawAllowPartyIds);
        if (allowPartyIds.isEmpty() && scopeIssues.isEmpty()) {
            return "WeCom department/list returned no visible departments; configure visible departments for the self-built app";
        }
        if (scopeIssues.isEmpty()) {
            List<ErrorItem> items = allowPartyIds.stream()
                    .map(id -> ErrorItem.atomic(Long.toString(id)))
                    .toList();
            return formatBoundedItems(
                    "WeCom department/list returned no visible departments (allow_partys references: ",
                    items,
                    "); configure visible departments for the self-built app");
        }
        String sourcePhrase = memberSourcePhrase(scopeIssues.missingFromAllowUsers(), scopeIssues.missingFromAllowTags());
        if (allowPartyIds.isEmpty() && scopeIssues.tagIssues().isEmpty()) {
            boolean singular = scopeIssues.memberIssues().size() == 1;
            String prefix;
            if (scopeIssues.noVisibleDeptCount() == 0) {
                prefix = "WeCom department/list returned no visible departments; members unreadable via user/get: ";
            } else if (scopeIssues.unreadableMemberCount() > 0) {
                prefix = scopeIssues.anyEmptyDepartmentList()
                        ? "WeCom department/list returned no visible departments; members with no visible department returned by WeCom (outside visible range) or unreadable via user/get: "
                        : "WeCom department/list returned no visible departments; members with no visible department (outside visible range) or unreadable via user/get: ";
            } else if (singular) {
                prefix = scopeIssues.anyEmptyDepartmentList()
                        ? "WeCom department/list returned no visible departments; active member with no visible department returned by WeCom (department outside app visible range): "
                        : "WeCom department/list returned no visible departments; active member with no visible department (department outside app visible range): ";
            } else {
                prefix = scopeIssues.anyEmptyDepartmentList()
                        ? "WeCom department/list returned no visible departments; active members with no visible department returned by WeCom (departments outside app visible range): "
                        : "WeCom department/list returned no visible departments; active members with no visible department (departments outside app visible range): ";
            }
            String suffix;
            if (scopeIssues.noVisibleDeptCount() == 0) {
                suffix = "; verify these accounts or remove them from " + sourcePhrase;
            } else {
                suffix = singular
                        ? "; add the member's department to the app visible range or remove the member from " + sourcePhrase
                        : "; add their departments to the app visible range or remove them from " + sourcePhrase;
            }
            return formatBoundedItems(prefix, scopeIssues.memberIssues(), suffix);
        }
        List<ErrorItem> allowPartyItems = allowPartyIds.stream()
                .map(id -> ErrorItem.atomic("allow_partys dept " + id))
                .toList();
        List<List<ErrorItem>> groups = List.of(
                allowPartyItems, scopeIssues.tagIssues(), scopeIssues.memberIssues());
        String prefix;
        String suffix;
        if (scopeIssues.memberIssues().isEmpty()) {
            prefix = "WeCom department/list returned no visible departments; visible-range references: ";
            suffix = "; configure visible departments for the self-built app";
        } else if (scopeIssues.noVisibleDeptCount() == 0) {
            prefix = "WeCom department/list returned no visible departments; visible-range issues and unreadable members: ";
            suffix = "; configure visible departments and verify accounts in " + sourcePhrase;
        } else {
            prefix = scopeIssues.anyEmptyDepartmentList()
                    ? "WeCom department/list is empty; visible-range issues and members with no visible department returned by WeCom (outside visible range): "
                    : "WeCom department/list is empty; visible-range issues and members with no visible department (outside visible range): ";
            suffix = "; add their departments to the app visible range or remove them from " + sourcePhrase;
        }
        return formatCategorizedBoundedItems(prefix, groups, suffix);
    }

    private static String formatCombinedTagAndMemberScopeErrorMessage(ScopeIssues scopeIssues) {
        String prefix;
        if (scopeIssues.noVisibleDeptCount() == 0) {
            prefix = "WeCom visible range has tag errors and members unreadable via user/get: ";
        } else if (scopeIssues.anyEmptyDepartmentList()) {
            prefix = "WeCom visible range has tag errors and active members with no visible department returned by WeCom (departments outside app visible range): ";
        } else {
            prefix = "WeCom visible range has tag errors and active members with no visible department (departments outside app visible range): ";
        }
        return formatCategorizedBoundedItems(
                prefix,
                List.of(scopeIssues.tagIssues(), scopeIssues.memberIssues()),
                "; add their departments to the app visible range or remove those members/tags from visible range");
    }

    private static List<ErrorItem> interleaveLists(List<List<ErrorItem>> lists) {
        int maxLen = 0;
        int total = 0;
        for (List<ErrorItem> list : lists) {
            maxLen = Math.max(maxLen, list.size());
            total += list.size();
        }
        List<ErrorItem> merged = new ArrayList<>(total);
        for (int i = 0; i < maxLen; i++) {
            for (List<ErrorItem> list : lists) {
                if (i < list.size()) {
                    merged.add(list.get(i));
                }
            }
        }
        return merged;
    }

    static String formatCategorizedBoundedItems(String prefix, List<List<ErrorItem>> rawGroups, String suffix) {
        List<List<ErrorItem>> groups = rawGroups.stream()
                .filter(g -> g != null && !g.isEmpty())
                .toList();
        if (groups.isEmpty()) {
            return truncateByCodePoints(prefix + suffix, MAX_ERROR_MESSAGE_CODE_POINTS);
        }
        if (groups.size() == 1) {
            return formatBoundedItems(prefix, groups.getFirst(), suffix);
        }
        List<ErrorItem> interleaved = interleaveLists(groups);
        int total = interleaved.size();
        int available = MAX_ERROR_MESSAGE_CODE_POINTS - codePointLength(prefix) - codePointLength(suffix);
        if (available <= 0) {
            return truncateByCodePoints(prefix + suffix, MAX_ERROR_MESSAGE_CODE_POINTS);
        }

        if (total <= MAX_LISTED_ITEMS) {
            String joinedAll = joinFullItems(interleaved);
            if (codePointLength(joinedAll) <= available) {
                return prefix + joinedAll + suffix;
            }
        }
        int maxShown = Math.min(total - 1, MAX_LISTED_ITEMS);
        StringBuilder standard = new StringBuilder();
        int shown = 0;
        int usedCp = 0;
        for (int i = 0; i < maxShown; i++) {
            String item = interleaved.get(i).fullText();
            int sepCp = shown == 0 ? 0 : ITEM_SEPARATOR.length();
            int itemCp = codePointLength(item);
            String overflow = formatOverflowSuffix(total - (shown + 1), total, true);
            if (usedCp + sepCp + itemCp + codePointLength(overflow) > available) {
                break;
            }
            if (shown > 0) {
                standard.append(ITEM_SEPARATOR);
                usedCp += sepCp;
            }
            standard.append(item);
            usedCp += itemCp;
            shown++;
        }
        if (shown >= groups.size()) {
            return prefix + standard + formatOverflowSuffix(total - shown, total, true) + suffix;
        }

        int groupCount = groups.size();
        String overflow = total > groupCount ? formatOverflowSuffix(total - groupCount, total, true) : "";
        int repsBudget = available - codePointLength(overflow) - ITEM_SEPARATOR.length() * (groupCount - 1);
        if (repsBudget < groupCount) {
            return formatBoundedItems(prefix, interleaved, suffix);
        }

        ErrorItem[] reps = new ErrorItem[groupCount];
        int[] minLengths = new int[groupCount];
        int minTotal = 0;
        for (int i = 0; i < groupCount; i++) {
            reps[i] = groups.get(i).getFirst();
            minLengths[i] = Math.min(codePointLength(reps[i].fullText()), reps[i].minAtomicCodePoints());
            minTotal += minLengths[i];
        }
        String[] rendered = new String[groupCount];
        if (minTotal <= repsBudget) {
            int[] budgets = new int[groupCount];
            int surplus = repsBudget - minTotal;
            Integer[] order = new Integer[groupCount];
            for (int i = 0; i < groupCount; i++) {
                budgets[i] = minLengths[i];
                order[i] = i;
            }
            Arrays.sort(order, Comparator.comparingInt(i -> codePointLength(reps[i].fullText()) - budgets[i]));
            for (int pos = 0; pos < groupCount; pos++) {
                int idx = order[pos];
                int want = codePointLength(reps[idx].fullText()) - budgets[idx];
                if (want <= 0 || surplus <= 0) {
                    continue;
                }
                int remainingNeedy = 0;
                for (int j = pos; j < groupCount; j++) {
                    int k = order[j];
                    if (codePointLength(reps[k].fullText()) > budgets[k]) {
                        remainingNeedy++;
                    }
                }
                int grant = Math.min(want, surplus / remainingNeedy);
                budgets[idx] += grant;
                surplus -= grant;
            }
            for (int i = 0; i < groupCount && surplus > 0; i++) {
                int want = codePointLength(reps[i].fullText()) - budgets[i];
                if (want > 0) {
                    int extra = Math.min(want, surplus);
                    budgets[i] += extra;
                    surplus -= extra;
                }
            }
            for (int i = 0; i < groupCount; i++) {
                rendered[i] = reps[i].fitWithin(budgets[i]);
            }
        } else {
            Integer[] order = new Integer[groupCount];
            for (int i = 0; i < groupCount; i++) {
                order[i] = i;
            }
            Arrays.sort(order, Comparator.comparingInt(i -> codePointLength(reps[i].fullText())));
            int remainingBudget = repsBudget;
            for (int pos = 0; pos < groupCount; pos++) {
                int idx = order[pos];
                int remainingGroups = groupCount - pos;
                int fairShare = remainingBudget / remainingGroups;
                String fitted = reps[idx].fitWithin(fairShare);
                rendered[idx] = fitted;
                remainingBudget -= codePointLength(fitted);
            }
        }
        return prefix + String.join(ITEM_SEPARATOR, rendered) + overflow + suffix;
    }

    private static String joinFullItems(List<ErrorItem> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(ITEM_SEPARATOR);
            }
            sb.append(items.get(i).fullText());
        }
        return sb.toString();
    }

    private static String memberSourcePhrase(boolean missingFromAllowUsers, boolean missingFromAllowTags) {
        if (missingFromAllowUsers && missingFromAllowTags) {
            return "individually allowed members or visible tags";
        }
        if (missingFromAllowTags) {
            return "visible tags";
        }
        return "individually allowed members";
    }

    private static String formatTagScopeErrorMessage(
            List<ErrorItem> items,
            int missingTagDeptCount,
            int distinctTagsWithMissingDepts,
            int unreadableTagCount) {
        if (unreadableTagCount == 0) {
            String prefix;
            if (distinctTagsWithMissingDepts == 1) {
                prefix = items.size() == 1
                        ? "WeCom visible tag references a department missing from department/list: "
                        : "WeCom visible tag references departments missing from department/list: ";
            } else {
                prefix = "WeCom visible tags reference departments missing from department/list: ";
            }
            String suffix = items.size() == 1
                    ? "; add the department to the app visible range or remove it from the visible tag"
                    : "; add those departments to the app visible range or remove them from visible tags";
            return formatBoundedItems(prefix, items, suffix);
        }
        if (missingTagDeptCount == 0) {
            return formatBoundedItems(
                    "WeCom visible tags failed tag/get: ",
                    items,
                    "; verify or remove those tags from the app visible range");
        }
        return formatBoundedItems(
                "WeCom visible tags have unreadable tags or departments missing from department/list: ",
                items,
                "; verify visible tags and add their departments to the app visible range");
    }

    private static String formatMemberScopeErrorMessage(
            List<ErrorItem> items,
            int noVisibleDeptCount,
            int unreadableMemberCount,
            boolean anyEmptyDepartmentList,
            boolean missingFromAllowUsers,
            boolean missingFromAllowTags) {
        boolean singular = items.size() == 1;
        String sourcePhrase = memberSourcePhrase(missingFromAllowUsers, missingFromAllowTags);

        if (noVisibleDeptCount == 0) {
            return formatBoundedItems(
                    "WeCom visible range includes members unreadable via user/get: ",
                    items,
                    "; verify these accounts or remove them from " + sourcePhrase);
        }

        String prefix;
        if (unreadableMemberCount > 0) {
            prefix = anyEmptyDepartmentList
                    ? "WeCom visible range includes active members with no visible department returned by WeCom (departments outside app visible range) or unreadable via user/get: "
                    : "WeCom visible range includes active members with no visible department (departments outside app visible range) or unreadable via user/get: ";
        } else if (singular) {
            prefix = anyEmptyDepartmentList
                    ? "WeCom visible range includes an active member with no visible department returned by WeCom (department outside app visible range): "
                    : "WeCom visible range includes an active member with no visible department (department outside app visible range): ";
        } else {
            prefix = anyEmptyDepartmentList
                    ? "WeCom visible range includes active members with no visible department returned by WeCom (departments outside app visible range): "
                    : "WeCom visible range includes active members with no visible department (departments outside app visible range): ";
        }

        String suffix = singular
                ? "; add the member's department to the app visible range or remove the member from " + sourcePhrase
                : "; add their departments to the app visible range or remove them from " + sourcePhrase;
        return formatBoundedItems(prefix, items, suffix);
    }

    private static ErrorItem buildMemberWithoutVisibleDepartmentItem(WeComUser user) {
        String userId = truncateByCodePoints(sanitizeInlineToken(user.userId()), MAX_INLINE_USER_ID_CODE_POINTS);
        List<Long> distinctDepts = user.departmentIds().stream().distinct().toList();
        if (distinctDepts.isEmpty()) {
            return ErrorItem.plain(userId);
        }
        String fullTail = " (dept " + formatCompactIdList(distinctDepts, MAX_INLINE_DEPT_IDS) + ")";
        String compactTail = distinctDepts.size() == 1
                ? fullTail
                : " (dept " + distinctDepts.getFirst() + ", +" + (distinctDepts.size() - 1) + ")";
        return ErrorItem.withDetail(userId, fullTail, compactTail);
    }

    private static ErrorItem buildUnreadableMemberItem(String rawUserId, int errCode) {
        String userId = truncateByCodePoints(sanitizeInlineToken(rawUserId), MAX_INLINE_USER_ID_CODE_POINTS);
        String tail = " (user/get errcode=" + errCode + ")";
        return ErrorItem.withDetail(userId, tail, tail);
    }

    private static ErrorItem buildDuplicatePathItem(List<String> mappedPath, List<Long> deptIds) {
        String pathText = truncateByCodePoints(sanitizeInlineToken(mappedPath.toString()), MAX_INLINE_PATH_CODE_POINTS);
        String fullTail = " (depts " + formatCompactIdList(deptIds, MAX_INLINE_DUPLICATE_PATH_DEPT_IDS) + ")";
        String compactTail = deptIds.size() <= 1
                ? fullTail
                : " (depts " + deptIds.getFirst() + ", +" + (deptIds.size() - 1) + ")";
        return ErrorItem.withDetail(pathText, fullTail, compactTail);
    }

    private static String formatCompactIdList(List<Long> ids, int maxShown) {
        if (ids.size() <= maxShown) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) {
                    sb.append(ITEM_SEPARATOR);
                }
                sb.append(ids.get(i));
            }
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxShown; i++) {
            if (i > 0) {
                sb.append(ITEM_SEPARATOR);
            }
            sb.append(ids.get(i));
        }
        sb.append(", +").append(ids.size() - maxShown);
        return sb.toString();
    }

    static String formatBoundedMessage(String prefix, List<String> items, String suffix) {
        return formatBoundedItems(prefix, items.stream().map(ErrorItem::plain).toList(), suffix);
    }

    static String formatBoundedItems(String prefix, List<ErrorItem> items, String suffix) {
        if (items.isEmpty()) {
            return truncateByCodePoints(prefix + suffix, MAX_ERROR_MESSAGE_CODE_POINTS);
        }
        int available = MAX_ERROR_MESSAGE_CODE_POINTS - codePointLength(prefix) - codePointLength(suffix);
        if (available <= 0) {
            return truncateByCodePoints(prefix + suffix, MAX_ERROR_MESSAGE_CODE_POINTS);
        }

        int total = items.size();
        if (total <= MAX_LISTED_ITEMS) {
            String joinedAll = joinFullItems(items);
            if (codePointLength(joinedAll) <= available) {
                return prefix + joinedAll + suffix;
            }
        }
        if (total == 1) {
            return prefix + items.getFirst().fitWithin(available) + suffix;
        }

        int maxShown = Math.min(total - 1, MAX_LISTED_ITEMS);
        StringBuilder list = new StringBuilder();
        int shown = 0;
        int listCp = 0;
        for (int i = 0; i < maxShown; i++) {
            String item = items.get(i).fullText();
            int sepCp = shown == 0 ? 0 : ITEM_SEPARATOR.length();
            int itemCp = codePointLength(item);
            String overflow = formatOverflowSuffix(total - (shown + 1), total, true);
            if (listCp + sepCp + itemCp + codePointLength(overflow) > available) {
                break;
            }
            if (shown > 0) {
                list.append(ITEM_SEPARATOR);
                listCp += sepCp;
            }
            list.append(item);
            listCp += itemCp;
            shown++;
        }
        if (shown > 0) {
            return prefix + list + formatOverflowSuffix(total - shown, total, true) + suffix;
        }

        ErrorItem firstItem = items.getFirst();
        String overflow = formatOverflowSuffix(total - 1, total, firstItem.hasDetail());
        int firstBudget = available - codePointLength(overflow);
        if (firstBudget > ELLIPSIS.length()) {
            return prefix + firstItem.fitWithin(firstBudget) + overflow + suffix;
        }
        return truncateByCodePoints(prefix + firstItem.fullText() + overflow + suffix, MAX_ERROR_MESSAGE_CODE_POINTS);
    }

    private static String formatOverflowSuffix(int omitted, int total, boolean afterCompleteItem) {
        String lead = afterCompleteItem ? ", " + ELLIPSIS + " " : " ";
        return lead + "(+" + omitted + " more, total " + total + ")";
    }

    static String sanitizeInlineToken(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean pendingSpace = false;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isISOControl(cp)) {
                if (!out.isEmpty()) {
                    pendingSpace = true;
                }
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static String truncateByCodePoints(String value, int maxCodePoints) {
        if (value == null || maxCodePoints <= 0) {
            return "";
        }
        if (codePointLength(value) <= maxCodePoints) {
            return value;
        }
        if (maxCodePoints <= ELLIPSIS.length()) {
            return value.substring(0, value.offsetByCodePoints(0, maxCodePoints));
        }
        int keep = maxCodePoints - ELLIPSIS.length();
        return value.substring(0, value.offsetByCodePoints(0, keep)) + ELLIPSIS;
    }

    static int codePointLength(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    record ErrorItem(String head, String fullTail, String compactTail, boolean atomic) {
        static ErrorItem atomic(String text) {
            return new ErrorItem(text, "", "", true);
        }

        static ErrorItem plain(String text) {
            return new ErrorItem(text, "", "", false);
        }

        static ErrorItem withDetail(String head, String fullTail, String compactTail) {
            return new ErrorItem(head, fullTail, compactTail, false);
        }

        String fullText() {
            return head + fullTail;
        }

        boolean hasDetail() {
            return !fullTail.isEmpty();
        }

        int minAtomicCodePoints() {
            if (atomic) {
                return codePointLength(head);
            }
            return Math.min(codePointLength(head), 12) + codePointLength(compactTail);
        }

        String fitWithin(int maxCp) {
            String full = fullText();
            if (codePointLength(full) <= maxCp) {
                return full;
            }
            if (!atomic && !fullTail.isEmpty()) {
                String tail = fullTail;
                int minHeadCp = Math.min(codePointLength(head), 12);
                if (codePointLength(tail) + minHeadCp > maxCp) {
                    tail = compactTail;
                }
                int headBudget = maxCp - codePointLength(tail);
                if (headBudget > ELLIPSIS.length()) {
                    return truncateByCodePoints(head, headBudget) + tail;
                }
            }
            return truncateByCodePoints(full, maxCp);
        }
    }

    private record ScopeIssues(
            List<ErrorItem> tagIssues,
            int missingTagDeptCount,
            int distinctTagsWithMissingDepts,
            int unreadableTagCount,
            WeComApiException singleUnreadableTagError,
            List<ErrorItem> memberIssues,
            int noVisibleDeptCount,
            int unreadableMemberCount,
            WeComApiException singleUnreadableMemberError,
            boolean anyEmptyDepartmentList,
            boolean missingFromAllowUsers,
            boolean missingFromAllowTags) {
        boolean isEmpty() {
            return tagIssues.isEmpty() && memberIssues.isEmpty();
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
