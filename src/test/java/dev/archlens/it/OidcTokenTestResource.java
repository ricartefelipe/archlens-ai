package dev.archlens.it;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.Map;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

/**
 * Gera um par de chaves RSA por execução: a pública vai para
 * {@code quarkus.oidc.public-key}, que verifica os tokens localmente no lugar
 * do Keycloak, e a privada é injetada no campo {@link PrivateKey} da classe de
 * teste, que assina os tokens de cada caso.
 */
public class OidcTokenTestResource implements QuarkusTestResourceLifecycleManager {

    private KeyPair keyPair;

    @Override
    public Map<String, String> start() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keyPair = generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return Map.of("quarkus.oidc.public-key",
                Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
    }

    @Override
    public void inject(TestInjector testInjector) {
        testInjector.injectIntoFields(keyPair.getPrivate(), new TestInjector.MatchesType(PrivateKey.class));
    }

    @Override
    public void stop() {
        keyPair = null;
    }
}
