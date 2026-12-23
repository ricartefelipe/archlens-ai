package dev.archlens.it;

import java.util.List;
import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/**
 * Perfil com a autenticação de produção: OIDC ligado e {@code /v1} exigindo
 * identidade. O perfil {@code test} padrão desliga o OIDC e libera {@code /v1},
 * e assim nenhuma requisição chega aos filtros com usuário e papéis.
 */
public class OidcTokenTestProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of(
                "quarkus.oidc.enabled", "true",
                // Sem servidor: com a URL vazia o OIDC verifica pela chave pública do OidcTokenTestResource.
                "quarkus.oidc.auth-server-url", "",
                "quarkus.keycloak.devservices.enabled", "false",
                "quarkus.http.auth.permission.api.policy", "authenticated");
    }

    @Override
    public List<TestResourceEntry> testResources() {
        return List.of(new TestResourceEntry(OidcTokenTestResource.class));
    }
}
