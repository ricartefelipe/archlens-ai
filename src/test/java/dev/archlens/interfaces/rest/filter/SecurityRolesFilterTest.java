package dev.archlens.interfaces.rest.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.security.Principal;
import java.util.Set;

import dev.archlens.application.service.OrgService;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regras de papel do filtro. O Quarkus REST entrega o caminho com a barra
 * inicial ({@code /v1/projects}); comparado com {@code "v1/"} sem normalizar,
 * nenhuma regra era aplicada. Cada caso roda com e sem a barra.
 */
class SecurityRolesFilterTest {

    private static final String TENANT = "tenant-a";
    private static final String ORG_ADMIN_EMAIL = "org-admin@example.com";

    private final SecurityRolesFilter filter = new SecurityRolesFilter(new OrgAdminOnly(TENANT, ORG_ADMIN_EMAIL),
            () -> TENANT);

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("viewer não escreve em /v1")
    void viewerCannotWrite(String slash) {
        assertForbidden(run("POST", slash + "v1/projects", "viewer@example.com", "viewer"));
        assertForbidden(run("DELETE", slash + "v1/projects/123", "viewer@example.com", "viewer"));
        assertForbidden(run("POST", slash + "v1/account/api-keys", "viewer@example.com", "viewer"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("viewer lê em /v1")
    void viewerCanRead(String slash) {
        assertAllowed(run("GET", slash + "v1/projects", "viewer@example.com", "viewer"));
        assertAllowed(run("GET", slash + "v1/org/members", "viewer@example.com", "viewer"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("architect e admin escrevem em /v1")
    void writeRolesCanWrite(String slash) {
        assertAllowed(run("POST", slash + "v1/projects", "architect@example.com", "architect"));
        assertAllowed(run("POST", slash + "v1/projects", "admin@example.com", "admin"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("escrita em /v1/org exige ORG_ADMIN, architect ou admin")
    void orgWriteRequiresOrgAdmin(String slash) {
        assertForbidden(run("POST", slash + "v1/org/invites", "viewer@example.com", "viewer"));
        assertForbidden(run("DELETE", slash + "v1/org/members/123", "viewer@example.com", "viewer"));

        assertAllowed(run("POST", slash + "v1/org/invites", ORG_ADMIN_EMAIL, "viewer"));
        assertAllowed(run("POST", slash + "v1/org/invites", "architect@example.com", "architect"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("aceitar convite não exige ORG_ADMIN")
    void acceptInviteIsOpenToMembers(String slash) {
        assertAllowed(run("POST", slash + "v1/org/invites/accept", "viewer@example.com", "viewer"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("/v1/admin exige o papel admin, inclusive na leitura")
    void adminRoutesRequireAdmin(String slash) {
        assertForbidden(run("GET", slash + "v1/admin/tenants", "architect@example.com", "architect"));
        assertForbidden(run("GET", slash + "v1/admin/tenants", ORG_ADMIN_EMAIL, "viewer"));

        assertAllowed(run("GET", slash + "v1/admin/tenants", "admin@example.com", "admin"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", ""})
    @DisplayName("rotas fora de /v1 e requisições sem identidade ficam com a política HTTP")
    void ignoresRoutesOutsideV1AndAnonymous(String slash) {
        assertAllowed(run("POST", slash + "public/auth/login", "viewer@example.com", "viewer"));
        assertAllowed(run("POST", slash + "v1/projects", null));
    }

    private static void assertForbidden(Response aborted) {
        assertNotNull(aborted, "requisição deveria ter sido recusada");
        assertEquals(Response.Status.FORBIDDEN.getStatusCode(), aborted.getStatus());
    }

    private static void assertAllowed(Response aborted) {
        assertNull(aborted, () -> "requisição recusada com " + aborted.getStatus());
    }

    /** Executa o filtro e devolve a resposta de recusa, ou {@code null} se a requisição seguiu. */
    private Response run(String method, String path, String user, String... roles) {
        Response[] aborted = new Response[1];
        UriInfo uriInfo = proxy(UriInfo.class, (name, args) -> "getPath".equals(name) ? path : unsupported(name));
        SecurityContext securityContext = new FixedSecurityContext(user, Set.of(roles));
        ContainerRequestContext request = proxy(ContainerRequestContext.class, (name, args) -> switch (name) {
            case "getMethod" -> method;
            case "getUriInfo" -> uriInfo;
            case "getSecurityContext" -> securityContext;
            case "abortWith" -> {
                aborted[0] = (Response) args[0];
                yield null;
            }
            default -> unsupported(name);
        });

        try {
            filter.filter(request);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return aborted[0];
    }

    private interface Answers {
        Object answer(String method, Object[] args);
    }

    private static <T> T proxy(Class<T> type, Answers answers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (instance, method, args) -> answers.answer(method.getName(), args)));
    }

    private static Object unsupported(String method) {
        throw new UnsupportedOperationException(method);
    }

    private record FixedSecurityContext(String user, Set<String> roles) implements SecurityContext {

        @Override
        public Principal getUserPrincipal() {
            return user == null ? null : () -> user;
        }

        @Override
        public boolean isUserInRole(String role) {
            return roles.contains(role);
        }

        @Override
        public boolean isSecure() {
            return true;
        }

        @Override
        public String getAuthenticationScheme() {
            return "Bearer";
        }
    }

    /** Reconhece como ORG_ADMIN apenas um e-mail num tenant. */
    private static final class OrgAdminOnly extends OrgService {

        private final String tenantId;
        private final String email;

        OrgAdminOnly(String tenantId, String email) {
            super(null, null, null);
            this.tenantId = tenantId;
            this.email = email;
        }

        @Override
        public boolean isOrgAdmin(String tenantId, String email) {
            return this.tenantId.equals(tenantId) && this.email.equals(email);
        }
    }
}
