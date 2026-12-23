package dev.archlens.it;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

import java.security.PrivateKey;
import java.util.List;
import java.util.UUID;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import io.smallrye.jwt.build.Jwt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Papéis com identidade real: tokens assinados, verificados pelo quarkus-oidc,
 * com {@code aud}, {@code realm_roles}, {@code email} e {@code tenant_id} como
 * os do realm do Keycloak, e {@code /v1} exigindo autenticação como em produção.
 */
@QuarkusTest
@TestProfile(OidcTokenTestProfile.class)
@QuarkusTestResource(ArchLensTestResource.class)
class RoleAuthorizationResourceTest {

    private static final String VIEWER = "viewer@archlens.dev";
    private static final String ARCHITECT = "architect@archlens.dev";

    PrivateKey signingKey;

    @Test
    @DisplayName("viewer não cria projeto: POST /v1/projects retorna 403 e nada é gravado")
    void viewerCannotCreateProject() {
        String tenant = newTenant();

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body("{\"name\":\"sem-permissao\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(403);

        asUser(VIEWER, tenant, "viewer")
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(200)
                .body("size()", is(0));
    }

    @Test
    @DisplayName("architect cria projeto e o viewer do mesmo tenant o lê: 201 e 200")
    void architectWritesAndViewerReads() {
        String tenant = newTenant();

        String id = asUser(ARCHITECT, tenant, "architect")
                .contentType(ContentType.JSON)
                .body("{\"name\":\"checkout\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(201)
                .extract().path("id");

        asUser(VIEWER, tenant, "viewer")
                .when()
                .get("/v1/projects/" + id)
                .then()
                .statusCode(200)
                .body("id", equalTo(id));
    }

    @Test
    @DisplayName("viewer não exclui projeto nem cria chave de API: 403")
    void viewerCannotDeleteOrCreateApiKey() {
        String tenant = newTenant();
        String id = asUser(ARCHITECT, tenant, "architect")
                .contentType(ContentType.JSON)
                .body("{\"name\":\"mantido\",\"description\":null}")
                .when()
                .post("/v1/projects")
                .then()
                .statusCode(201)
                .extract().path("id");

        asUser(VIEWER, tenant, "viewer")
                .when()
                .delete("/v1/projects/" + id)
                .then()
                .statusCode(403);

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body("{\"name\":\"ci\",\"scopes\":\"read,write\"}")
                .when()
                .post("/v1/account/api-keys")
                .then()
                .statusCode(403);

        asUser(VIEWER, tenant, "viewer")
                .when()
                .get("/v1/projects/" + id)
                .then()
                .statusCode(200);
    }

    @Test
    @DisplayName("viewer sem ORG_ADMIN não convida nem adiciona membro: 403")
    void viewerWithoutOrgAdminCannotWriteOrg() {
        String tenant = newTenant();

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body(orgRequest("novo@archlens.dev", "ORG_MEMBER"))
                .when()
                .post("/v1/org/invites")
                .then()
                .statusCode(403);

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body(orgRequest(VIEWER, "ORG_ADMIN"))
                .when()
                .post("/v1/org/members")
                .then()
                .statusCode(403);
    }

    @Test
    @DisplayName("viewer com ORG_ADMIN no tenant convida; em outro tenant, não: 201 e 403")
    void orgAdminMembershipAllowsOrgWritesInItsTenant() {
        String tenant = newTenant();
        asUser(ARCHITECT, tenant, "architect")
                .contentType(ContentType.JSON)
                .body(orgRequest(VIEWER, "ORG_ADMIN"))
                .when()
                .post("/v1/org/members")
                .then()
                .statusCode(201);

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body(orgRequest("novo@archlens.dev", "ORG_MEMBER"))
                .when()
                .post("/v1/org/invites")
                .then()
                .statusCode(201);

        asUser(VIEWER, newTenant(), "viewer")
                .contentType(ContentType.JSON)
                .body(orgRequest("novo@archlens.dev", "ORG_MEMBER"))
                .when()
                .post("/v1/org/invites")
                .then()
                .statusCode(403);
    }

    @Test
    @DisplayName("viewer aceita o próprio convite sem ser ORG_ADMIN: 200")
    void viewerAcceptsInvite() {
        String tenant = newTenant();
        String inviteToken = asUser(ARCHITECT, tenant, "architect")
                .contentType(ContentType.JSON)
                .body(orgRequest(VIEWER, "ORG_MEMBER"))
                .when()
                .post("/v1/org/invites")
                .then()
                .statusCode(201)
                .extract().path("token");

        asUser(VIEWER, tenant, "viewer")
                .contentType(ContentType.JSON)
                .body("{\"token\":\"" + inviteToken + "\",\"email\":\"" + VIEWER + "\"}")
                .when()
                .post("/v1/org/invites/accept")
                .then()
                .statusCode(200)
                .body("email", equalTo(VIEWER));
    }

    @Test
    @DisplayName("/v1/admin recusa quem não tem o papel admin: 403")
    void adminRoutesRequireAdminRole() {
        asUser(ARCHITECT, newTenant(), "architect")
                .when()
                .get("/v1/admin/tenants")
                .then()
                .statusCode(403);

        asUser(VIEWER, newTenant(), "viewer")
                .when()
                .get("/v1/admin/tenants")
                .then()
                .statusCode(403);
    }

    @Test
    @DisplayName("sem token, /v1 responde 401")
    void anonymousIsUnauthorized() {
        given()
                .when()
                .get("/v1/projects")
                .then()
                .statusCode(401);
    }

    private RequestSpecification asUser(String email, String tenantId, String... roles) {
        String token = Jwt.issuer("https://keycloak.archlens.test/realms/archlens")
                .audience("archlens-api")
                .subject(email)
                .preferredUserName(email)
                .claim("email", email)
                .claim("tenant_id", tenantId)
                .claim("realm_roles", List.of(roles))
                .sign(signingKey);
        return given().auth().oauth2(token);
    }

    private static String orgRequest(String email, String role) {
        return "{\"email\":\"" + email + "\",\"role\":\"" + role + "\"}";
    }

    private static String newTenant() {
        return "tenant-papeis-" + UUID.randomUUID();
    }
}
