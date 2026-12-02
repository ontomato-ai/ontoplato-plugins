package io.ontomato.plugins.identity.ldap;

import java.util.Hashtable;
import java.util.Optional;

import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.NoPermissionException;
import javax.naming.OperationNotSupportedException;
import javax.naming.SizeLimitExceededException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.InitialLdapContext;
import javax.naming.ldap.LdapContext;
import javax.naming.ldap.LdapName;

import io.ontomato.dataengine.identity.spi.IdentityPlugin.VerifiedExternalIdentity;

/** JDK JNDI LDAP/LDAPS password authenticator supporting DN-template and search-then-bind modes. */
final class LdapClient {

    private LdapClient() {}

    static Optional<VerifiedExternalIdentity> authenticate(LdapConfig config, String loginCode, String password)
            throws Exception {
        String cleanUser = loginCode == null ? "" : loginCode.trim();
        if (cleanUser.isEmpty() || password == null || password.isEmpty()) {
            return Optional.empty();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("LDAP authentication interrupted");
        }

        if (config.isSearchMode()) {
            return searchThenBind(config, cleanUser, password);
        }
        String userDn = config.userDn().replace(LdapConfig.USERNAME_PLACEHOLDER, escapeDnValue(cleanUser));
        if (!bindUser(config, userDn, password)) {
            return Optional.empty();
        }
        return Optional.of(new VerifiedExternalIdentity(cleanUser, cleanUser, null, null, null, null));
    }

    /** Escapes an attribute value for placement inside an RFC 4514 Distinguished Name. */
    static String escapeDnValue(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\0') {
                out.append("\\00");
            } else if (ch == '\\' || ch == ',' || ch == '+' || ch == '"' || ch == '<' || ch == '>' || ch == ';'
                    || ch == '=' || (i == 0 && (ch == ' ' || ch == '#')) || (i == value.length() - 1 && ch == ' ')) {
                out.append('\\').append(ch);
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /** Escapes an assertion value for placement inside an RFC 4515 LDAP search filter. */
    static String escapeFilterValue(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\5c");
                case '*' -> out.append("\\2a");
                case '(' -> out.append("\\28");
                case ')' -> out.append("\\29");
                case '\0' -> out.append("\\00");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    private static Optional<VerifiedExternalIdentity> searchThenBind(LdapConfig config, String cleanUser,
            String password) throws NamingException {
        SearchMatch match = searchUniqueEntry(config, cleanUser);
        if (match == null) {
            return Optional.empty();
        }
        if (!bindUser(config, match.dn(), password)) {
            return Optional.empty();
        }
        String userName = match.displayName() != null ? match.displayName() : cleanUser;
        return Optional.of(new VerifiedExternalIdentity(cleanUser, userName, match.email(), null, null, null));
    }

    private static SearchMatch searchUniqueEntry(LdapConfig config, String cleanUser) throws NamingException {
        String filter = config.searchFilter().replace(LdapConfig.USERNAME_PLACEHOLDER, escapeFilterValue(cleanUser));
        SearchControls controls = new SearchControls();
        controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
        controls.setCountLimit(2);
        controls.setTimeLimit(config.readTimeoutMs());
        controls.setReturningAttributes(new String[] { config.displayNameAttr(), config.emailAttr() });

        LdapContext ctx = openContext(config, config.bindDn(), config.bindPassword());
        try {
            NamingEnumeration<SearchResult> results = ctx.search(new LdapName(config.searchBase()), filter, controls);
            try {
                if (!results.hasMore()) {
                    return null;
                }
                SearchResult first = results.next();
                try {
                    if (results.hasMore()) {
                        return null;
                    }
                } catch (SizeLimitExceededException ignored) {
                    return null;
                }
                Attributes attrs = first.getAttributes();
                return new SearchMatch(
                        first.getNameInNamespace(),
                        firstStringAttribute(attrs, config.displayNameAttr()),
                        firstStringAttribute(attrs, config.emailAttr()));
            } finally {
                results.close();
            }
        } finally {
            ctx.close();
        }
    }

    private static boolean bindUser(LdapConfig config, String userDn, String password) throws NamingException {
        try {
            LdapContext ctx = openContext(config, userDn, password);
            ctx.close();
            return true;
        } catch (AuthenticationException | NoPermissionException | OperationNotSupportedException rejected) {
            return false;
        }
    }

    private static LdapContext openContext(LdapConfig config, String principal, String password) throws NamingException {
        Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, config.url());
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, principal);
        env.put(Context.SECURITY_CREDENTIALS, password);
        env.put(Context.REFERRAL, "ignore");
        env.put("com.sun.jndi.ldap.connect.timeout", Integer.toString(config.connectTimeoutMs()));
        env.put("com.sun.jndi.ldap.read.timeout", Integer.toString(config.readTimeoutMs()));
        if (config.isLdaps() && !config.tlsRejectUnauthorized()) {
            env.put("java.naming.ldap.factory.socket", TrustAllSslSocketFactory.class.getName());
        }
        return new InitialLdapContext(env, null);
    }

    private static String firstStringAttribute(Attributes attrs, String attrName) throws NamingException {
        if (attrs == null) {
            return null;
        }
        Attribute attr = attrs.get(attrName);
        if (attr == null || attr.size() == 0) {
            return null;
        }
        Object value = attr.get();
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private record SearchMatch(String dn, String displayName, String email) {}
}
