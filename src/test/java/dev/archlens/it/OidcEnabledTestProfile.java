package dev.archlens.it;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/**
 * Liga o OIDC nos testes, como em produção, sem depender de servidor: o token
 * é verificado com uma chave pública local, e o par de chaves é gerado a cada
 * execução. Sem {@code auth-server-url}, o Quarkus subiria um Keycloak de Dev
 * Services; por isso ele fica desligado. A regra de caminho de {@code /v1} continua {@code permit}, como no
 * perfil de teste, para que a requisição chegue aos filtros do JAX-RS sem a
 * barreira da política HTTP; assim o teste cobre o que o filtro de tenant faz
 * sozinho. A permissão de tenant por cabeçalho fica com o valor de produção.
 */
public class OidcEnabledTestProfile implements QuarkusTestProfile {

    private static final Map<String, String> CONFIG = buildConfig();

    @Override
    public Map<String, String> getConfigOverrides() {
        return CONFIG;
    }

    private static Map<String, String> buildConfig() {
        KeyPair keyPair;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keyPair = generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Base64.Encoder encoder = Base64.getEncoder();
        return Map.of(
                "quarkus.oidc.enabled", "true",
                "quarkus.keycloak.devservices.enabled", "false",
                "quarkus.oidc.auth-server-url", "",
                "quarkus.oidc.public-key", encoder.encodeToString(keyPair.getPublic().getEncoded()),
                "smallrye.jwt.sign.key", encoder.encodeToString(keyPair.getPrivate().getEncoded()),
                "archlens.tenant.allow-anonymous-header", "false");
    }
}
