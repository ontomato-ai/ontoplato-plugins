package io.ontomato.plugins.identity.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;

import javax.naming.AuthenticationException;
import javax.naming.CommunicationException;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.util.ssl.KeyStoreKeyManager;
import com.unboundid.util.ssl.SSLUtil;

import io.ontomato.dataengine.identity.spi.IdentityPlugin;
import io.ontomato.dataengine.identity.spi.IdentityPlugin.VerifiedExternalIdentity;

class StandardLdapIdentityPluginTest {

    @TempDir
    static Path tempDir;

    private static InMemoryDirectoryServer directoryServer;
    private static int ldapPort;
    private static int ldapsPort;

    @BeforeAll
    static void startDirectoryServer() throws Exception {
        Path keystorePath = tempDir.resolve("test-ldaps.p12");
        Process keytool = new ProcessBuilder(
                "keytool", "-genkeypair",
                "-alias", "ldap-test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toString(),
                "-storepass", "testpass",
                "-dname", "CN=ldap.example.com",
                "-validity", "1")
                .redirectErrorStream(true)
                .start();
        String keytoolOutput = new String(keytool.getInputStream().readAllBytes());
        assertEquals(0, keytool.waitFor(), () -> "keytool failed: " + keytoolOutput);

        SSLUtil serverSsl = new SSLUtil(new KeyStoreKeyManager(keystorePath.toFile(), "testpass".toCharArray(), "PKCS12", "ldap-test"), null);

        InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig("dc=example,dc=com");
        config.setSchema(null);
        config.setListenerConfigs(
                InMemoryListenerConfig.createLDAPConfig("ldap", 0),
                InMemoryListenerConfig.createLDAPSConfig("ldaps", 0, serverSsl.createSSLServerSocketFactory()));
        directoryServer = new InMemoryDirectoryServer(config);
        directoryServer.add(
                "dn: dc=example,dc=com",
                "objectClass: top",
                "objectClass: domain",
                "dc: example");
        directoryServer.add(
                "dn: ou=service,dc=example,dc=com",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: service");
        directoryServer.add(
                "dn: ou=users,dc=example,dc=com",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: users");
        directoryServer.add(
                "dn: ou=contractors,dc=example,dc=com",
                "objectClass: top",
                "objectClass: organizationalUnit",
                "ou: contractors");
        directoryServer.add(
                "dn: uid=reader,ou=service,dc=example,dc=com",
                "objectClass: top",
                "objectClass: person",
                "objectClass: inetOrgPerson",
                "uid: reader",
                "cn: Reader Service",
                "sn: Service",
                "userPassword: svc-password");
        directoryServer.add(
                "dn: uid=alice,ou=users,dc=example,dc=com",
                "objectClass: top",
                "objectClass: person",
                "objectClass: inetOrgPerson",
                "uid: alice",
                "cn: Alice Chen",
                "sn: Chen",
                "mail: alice@example.com",
                "displayName: Alice C.",
                "userPassword: alice-password");
        directoryServer.add(
                "dn: uid=dup,ou=users,dc=example,dc=com",
                "objectClass: top",
                "objectClass: person",
                "objectClass: inetOrgPerson",
                "uid: dup",
                "cn: Dup One",
                "sn: One",
                "userPassword: dup-password");
        directoryServer.add(
                "dn: uid=dup,ou=contractors,dc=example,dc=com",
                "objectClass: top",
                "objectClass: person",
                "objectClass: inetOrgPerson",
                "uid: dup",
                "cn: Dup Two",
                "sn: Two",
                "userPassword: dup-password");
        for (int i = 1; i <= 3; i++) {
            directoryServer.add(
                    "dn: cn=tri" + i + ",ou=users,dc=example,dc=com",
                    "objectClass: top",
                    "objectClass: person",
                    "objectClass: inetOrgPerson",
                    "uid: triple",
                    "cn: tri" + i,
                    "sn: Triple",
                    "userPassword: triple-password");
        }
        directoryServer.startListening();
        ldapPort = directoryServer.getListenPort("ldap");
        ldapsPort = directoryServer.getListenPort("ldaps");
    }

    @AfterAll
    static void stopDirectoryServer() {
        if (directoryServer != null) {
            directoryServer.shutDown(true);
        }
    }

    @Test
    void spiRegistrationAndDescriptionAreValid() {
        List<IdentityPlugin> plugins = ServiceLoader.load(IdentityPlugin.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertEquals(1, plugins.size());
        assertTrue(plugins.getFirst() instanceof StandardLdapIdentityPlugin);

        IdentityPlugin.Description desc = plugins.getFirst().describe();
        assertEquals("1.0.0", desc.pluginVersion());
        assertEquals("Enterprise LDAP", desc.displayName().get("en"));
        assertEquals("builtin", desc.icon().type());
        assertEquals("key", desc.icon().name());
    }

    @Test
    void escapesDnAndFilterSpecialCharacters() {
        assertEquals("a\\,b\\=c\\+d", LdapClient.escapeDnValue("a,b=c+d"));
        assertEquals("\\ #lead\\ ", LdapClient.escapeDnValue(" #lead "));
        assertEquals("\\#hash\\00\\\"", LdapClient.escapeDnValue("#hash\0\""));
        assertEquals("a\\2a\\28b\\29\\5cc\\00", LdapClient.escapeFilterValue("a*(b)\\c\0"));
    }

    @Test
    void authenticatesWithDnTemplateAndRejectsWrongOrInjectedCredentials() throws Exception {
        StandardLdapIdentityPlugin plugin = new StandardLdapIdentityPlugin();
        try (IdentityPlugin.Instance instance = plugin.create(Map.of(
                "url", "ldap://127.0.0.1:" + ldapPort,
                "userDn", "uid=${username},ou=users,dc=example,dc=com",
                "connectTimeoutMs", 3000,
                "readTimeoutMs", 3000))) {
            assertTrue(instance.password().isPresent());
            assertTrue(instance.redirect().isEmpty());
            assertTrue(instance.directory().isEmpty());

            var handler = instance.password().get();
            Optional<VerifiedExternalIdentity> ok = handler.verifyPassword("alice", "alice-password");
            assertTrue(ok.isPresent());
            assertEquals("alice", ok.get().loginCode());
            assertEquals("alice", ok.get().userName());
            assertNull(ok.get().email());

            assertTrue(handler.verifyPassword("alice", "wrong-password").isEmpty());
            assertTrue(handler.verifyPassword("alice", "").isEmpty());
            assertTrue(handler.verifyPassword("missing", "alice-password").isEmpty());
            // DN injection attempt is escaped and rejected rather than binding as another DN.
            assertTrue(handler.verifyPassword("alice,ou=users", "alice-password").isEmpty());
        }
    }

    @Test
    void authenticatesWithSearchThenBindAndEnforcesUniqueMatch() throws Exception {
        StandardLdapIdentityPlugin plugin = new StandardLdapIdentityPlugin();
        try (IdentityPlugin.Instance instance = plugin.create(Map.of(
                "url", "ldap://127.0.0.1:" + ldapPort,
                "searchBase", "dc=example,dc=com",
                "searchFilter", "(uid=${username})",
                "bindDn", "uid=reader,ou=service,dc=example,dc=com",
                "bindPassword", "svc-password",
                "displayNameAttr", "displayName",
                "emailAttr", "mail",
                "timeoutMs", 3000))) {
            var handler = instance.password().get();

            Optional<VerifiedExternalIdentity> ok = handler.verifyPassword("alice", "alice-password");
            assertTrue(ok.isPresent());
            assertEquals("alice", ok.get().loginCode());
            assertEquals("Alice C.", ok.get().userName());
            assertEquals("alice@example.com", ok.get().email());

            // Wrong password rejected.
            assertTrue(handler.verifyPassword("alice", "wrong").isEmpty());
            // Non-existent user rejected.
            assertTrue(handler.verifyPassword("nobody", "alice-password").isEmpty());
            // Duplicate search hits (2 hits and >2 hits exceeding countLimit) rejected.
            assertTrue(handler.verifyPassword("dup", "dup-password").isEmpty());
            assertTrue(handler.verifyPassword("triple", "triple-password").isEmpty());
            // Filter injection attempt is escaped and matches nothing.
            assertTrue(handler.verifyPassword("*)(|(uid=*", "alice-password").isEmpty());
        }
    }

    @Test
    void throwsOnServiceBindFailureAndUnreachableServer() throws Exception {
        StandardLdapIdentityPlugin plugin = new StandardLdapIdentityPlugin();
        try (IdentityPlugin.Instance badSvc = plugin.create(Map.of(
                "url", "ldap://127.0.0.1:" + ldapPort,
                "searchBase", "dc=example,dc=com",
                "searchFilter", "(uid=${username})",
                "bindDn", "uid=reader,ou=service,dc=example,dc=com",
                "bindPassword", "wrong-svc-password"))) {
            assertThrows(AuthenticationException.class,
                    () -> badSvc.password().get().verifyPassword("alice", "alice-password"));
        }

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (IdentityPlugin.Instance unreachable = plugin.create(Map.of(
                "url", "ldap://127.0.0.1:" + closedPort,
                "userDn", "uid=${username},ou=users,dc=example,dc=com",
                "connectTimeoutMs", 1000,
                "readTimeoutMs", 1000))) {
            assertThrows(CommunicationException.class,
                    () -> unreachable.password().get().verifyPassword("alice", "alice-password"));
        }
    }

    @Test
    void respectsTlsRejectUnauthorizedOverLdaps() throws Exception {
        StandardLdapIdentityPlugin plugin = new StandardLdapIdentityPlugin();
        try (IdentityPlugin.Instance strict = plugin.create(Map.of(
                "url", "ldaps://127.0.0.1:" + ldapsPort,
                "userDn", "uid=${username},ou=users,dc=example,dc=com",
                "tlsRejectUnauthorized", true))) {
            assertThrows(CommunicationException.class,
                    () -> strict.password().get().verifyPassword("alice", "alice-password"));
        }

        try (IdentityPlugin.Instance relaxed = plugin.create(Map.of(
                "url", "ldaps://127.0.0.1:" + ldapsPort,
                "userDn", "uid=${username},ou=users,dc=example,dc=com",
                "tlsRejectUnauthorized", false))) {
            Optional<VerifiedExternalIdentity> ok = relaxed.password().get().verifyPassword("alice", "alice-password");
            assertTrue(ok.isPresent());
            assertEquals("alice", ok.get().loginCode());
        }
    }

    @Test
    void worksInsideRestrictedPluginClassLoaderWithLdapsTrustAll() throws Exception {
        ClassLoader appLoader = StandardLdapIdentityPlugin.class.getClassLoader();
        ClassLoader spiOnlyParent = new ClassLoader(ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.startsWith("io.ontomato.dataengine.identity.spi.")) {
                    return appLoader.loadClass(name);
                }
                throw new ClassNotFoundException(name);
            }
        };
        URL classesUrl = StandardLdapIdentityPlugin.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader pluginLoader = new URLClassLoader(new URL[] { classesUrl }, spiOnlyParent)) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(pluginLoader);
            try {
                Class<?> loaded = Class.forName(StandardLdapIdentityPlugin.class.getName(), true, pluginLoader);
                assertEquals(pluginLoader, loaded.getClassLoader());
                IdentityPlugin isolated = (IdentityPlugin) loaded.getDeclaredConstructor().newInstance();
                try (IdentityPlugin.Instance instance = isolated.create(Map.of(
                        "url", "ldaps://127.0.0.1:" + ldapsPort,
                        "userDn", "uid=${username},ou=users,dc=example,dc=com",
                        "tlsRejectUnauthorized", false))) {
                    Optional<VerifiedExternalIdentity> ok = instance.password().get().verifyPassword("alice", "alice-password");
                    assertTrue(ok.isPresent());
                    assertEquals("alice", ok.get().loginCode());
                }
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void rejectsInvalidConfiguration() {
        StandardLdapIdentityPlugin plugin = new StandardLdapIdentityPlugin();
        assertThrows(IllegalArgumentException.class, () -> plugin.create(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> plugin.create(Map.of(
                "url", "http://ldap.example.com",
                "userDn", "uid=${username},dc=example,dc=com")));
        assertThrows(IllegalArgumentException.class, () -> plugin.create(Map.of(
                "url", "ldap://ldap.example.com:389")));
        assertThrows(IllegalArgumentException.class, () -> plugin.create(Map.of(
                "url", "ldap://ldap.example.com:389",
                "searchBase", "dc=example,dc=com",
                "searchFilter", "(uid=${username})")));
        assertFalse(LdapConfig.fromSettings(Map.of(
                "url", "ldap://ldap.example.com:389",
                "userDn", "uid=${username},dc=example,dc=com")).isSearchMode());
    }
}
