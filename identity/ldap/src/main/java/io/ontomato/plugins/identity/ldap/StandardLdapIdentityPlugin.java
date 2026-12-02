package io.ontomato.plugins.identity.ldap;

import java.util.Map;
import java.util.Optional;

import io.ontomato.dataengine.identity.spi.IdentityPlugin;

/** Standard LDAP/LDAPS password identity plugin for OntoPlato. */
public final class StandardLdapIdentityPlugin implements IdentityPlugin {

    private static final String FALLBACK_VERSION = "1.0.0";

    @Override
    public Description describe() {
        String version = StandardLdapIdentityPlugin.class.getPackage().getImplementationVersion();
        return new Description(
                version != null && !version.isBlank() ? version : FALLBACK_VERSION,
                Map.of("zh-CN", "企业 LDAP 认证", "en", "Enterprise LDAP"),
                new Icon("builtin", "key", null),
                Map.of(),
                Map.of());
    }

    @Override
    public Instance create(Map<String, Object> settings) {
        LdapConfig config = LdapConfig.fromSettings(settings);
        return new LdapInstance(config);
    }

    private static final class LdapInstance implements Instance {
        private final LdapConfig config;

        private LdapInstance(LdapConfig config) {
            this.config = config;
        }

        @Override
        public Optional<PasswordHandler> password() {
            return Optional.of((loginCode, password) -> LdapClient.authenticate(config, loginCode, password));
        }

        @Override
        public void close() {}
    }
}
