package dev.archlens.it;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.is;

import java.security.PrivateKey;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.smallrye.jwt.build.Jwt;
import io.smallrye.jwt.build.JwtClaimsBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Audiência do token: {@code /v1} só aceita token emitido para a API, com
 * {@code aud} contendo {@code archlens-api}. A assinatura do realm sozinha não
 * basta; token sem {@code aud} ou destinado a outro cliente recebe 401, mesmo
 * com {@code tenant_id} e papéis.
 */
@QuarkusTest
@TestProfile(OidcTokenTestProfile.class)
@QuarkusTestResource(ArchLensTestResource.class)
class TokenAudienceResourceTest {

    private static final String API_AUDIENCE = "archlens-api";

    PrivateKey signingKey;

    @Test
    @DisplayName("token sem aud recebe 401 em /v1")
    void tokenWithoutAudienceIsUnauthorized() {
        given()
                .auth().oauth2(sign(claims(newTenant())))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(401);
    }

    @Test
    @DisplayName("token com aud de outro cliente recebe 401 em /v1")
    void tokenForAnotherClientIsUnauthorized() {
        given()
                .auth().oauth2(sign(claims(newTenant()).audience("outro-cliente")))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(401);
    }

    @Test
    @DisplayName("token com aud archlens-api passa: GET /v1/projects retorna 200")
    void tokenForApiIsAccepted() {
        given()
                .auth().oauth2(sign(claims(newTenant()).audience(API_AUDIENCE)))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200)
                .body("size()", is(0));
    }

    @Test
    @DisplayName("aud com mais de um cliente passa quando inclui archlens-api")
    void audienceListIncludingApiIsAccepted() {
        given()
                .auth().oauth2(sign(claims(newTenant()).audience(Set.of("outro-cliente", API_AUDIENCE))))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200);
    }

    private static JwtClaimsBuilder claims(String tenantId) {
        return Jwt.issuer("https://keycloak.archlens.test/realms/archlens")
                .subject("architect@archlens.dev")
                .preferredUserName("architect@archlens.dev")
                .claim("email", "architect@archlens.dev")
                .claim("tenant_id", tenantId)
                .claim("realm_roles", List.of("architect"));
    }

    private String sign(JwtClaimsBuilder claims) {
        return claims.sign(signingKey);
    }

    private static String newTenant() {
        return "tenant-audiencia-" + UUID.randomUUID();
    }
}
