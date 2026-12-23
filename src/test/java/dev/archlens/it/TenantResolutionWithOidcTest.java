package dev.archlens.it;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

import java.util.List;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import io.smallrye.jwt.build.Jwt;
import io.smallrye.jwt.build.JwtClaimsBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Resolução do tenant com o OIDC ligado.
 *
 * O tenant vem da credencial (claim {@code tenant_id} do token ou atributo da
 * API key). Sem credencial, o cabeçalho {@code X-Tenant-Id} não escolhe tenant
 * fora de desenvolvimento: a requisição recebe 401 antes do recurso. Toda
 * chamada tem tempo limite, porque o defeito original era a requisição sem
 * credencial nunca responder, com a thread de trabalho presa no filtro.
 */
@QuarkusTest
@TestProfile(OidcEnabledTestProfile.class)
@QuarkusTestResource(ArchLensTestResource.class)
class TenantResolutionWithOidcTest {

    private static final String TENANT_HEADER = "X-Tenant-Id";
    private static final int TIMEOUT_MILLIS = 20_000;
    private static final RestAssuredConfig WITH_TIMEOUT = RestAssuredConfig.config()
            .httpClient(HttpClientConfig.httpClientConfig()
                    .setParam("http.connection.timeout", TIMEOUT_MILLIS)
                    .setParam("http.socket.timeout", TIMEOUT_MILLIS));

    @Test
    @DisplayName("GET /public/capabilities sem credencial responde, também em sequência")
    void capabilitiesWithoutCredentialsResponds() {
        for (int i = 0; i < 5; i++) {
            request()
                    .when()
                    .get("/public/capabilities")
                    .then()
                    .statusCode(200)
                    .body("product", equalTo("ArchLens AI"));
        }
    }

    @Test
    @DisplayName("Sem credencial, rota de /v1 recebe 401 e o tenant do cabeçalho não é usado")
    void anonymousRequestDoesNotGetTenantFromHeader() {
        String tenant = "tenant-anonimo-" + System.nanoTime();

        request()
                .header(TENANT_HEADER, tenant)
                .contentType(ContentType.JSON)
                .body("{\"name\":\"anonimo\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(401);

        request()
                .header(TENANT_HEADER, tenant)
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(401);

        // O POST anônimo não chegou ao recurso: o tenant continua sem projetos.
        request()
                .auth().oauth2(token(tenant, "architect"))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200)
                .body("size()", is(0));
    }

    @Test
    @DisplayName("Com token, o tenant vem do token e o cabeçalho divergente é ignorado")
    void tokenTenantWinsOverHeader() {
        String tokenTenant = "tenant-token-" + System.nanoTime();
        String headerTenant = "tenant-cabecalho-" + System.nanoTime();

        request()
                .auth().oauth2(token(tokenTenant, "architect"))
                .header(TENANT_HEADER, headerTenant)
                .contentType(ContentType.JSON)
                .body("{\"name\":\"do-token\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(201)
                .body("tenantId", equalTo(tokenTenant));

        request()
                .auth().oauth2(token(headerTenant, "viewer"))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200)
                .body("size()", is(0));
    }

    @Test
    @DisplayName("Token sem tenant_id recebe 403 em vez de usar o tenant do cabeçalho")
    void tokenWithoutTenantIsRejected() {
        String headerTenant = "tenant-sem-claim-" + System.nanoTime();

        request()
                .auth().oauth2(signed(Jwt.claims()
                        .subject("sem-tenant")
                        .claim("realm_roles", List.of("architect"))))
                .header(TENANT_HEADER, headerTenant)
                .contentType(ContentType.JSON)
                .body("{\"name\":\"sem-claim\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(403);

        request()
                .auth().oauth2(token(headerTenant, "viewer"))
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200)
                .body("size()", is(0));
    }

    private static RequestSpecification request() {
        return given().config(WITH_TIMEOUT);
    }

    private static String token(String tenant, String role) {
        return signed(Jwt.claims()
                .subject("usuario-" + tenant)
                .claim("tenant_id", tenant)
                .claim("realm_roles", List.of(role)));
    }

    private static String signed(JwtClaimsBuilder claims) {
        return claims.issuer("https://archlens.test").audience("archlens-api").expiresIn(300).sign();
    }
}
