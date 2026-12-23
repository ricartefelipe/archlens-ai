package dev.archlens.interfaces.rest.filter;

import java.io.IOException;

import dev.archlens.interfaces.rest.context.RequestScopedTenantProvider;
import io.quarkus.oidc.runtime.OidcJwtCallerPrincipal;
import io.quarkus.security.UnauthorizedException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

/**
 * Define o tenant da requisição a partir da credencial.
 *
 * O tenant vem do claim {@code tenant_id} do token ou do atributo
 * {@code tenant_id} da API key. O cabeçalho {@code X-Tenant-Id} nunca troca o
 * tenant de uma requisição autenticada: se divergir, é ignorado e registrado.
 * Credencial sem tenant recebe 403. Requisição sem credencial recebe 401, a
 * menos que {@code archlens.tenant.allow-anonymous-header} esteja ligado, o
 * que só acontece nos perfis de desenvolvimento e de teste, em que o OIDC fica
 * desligado; aí o tenant vem do cabeçalho, com {@code default} na falta dele.
 * As rotas de {@code /public} não usam tenant e passam direto.
 *
 * A identidade é lida do {@link SecurityIdentity}, e não do
 * {@code SecurityContext}: com autenticação preguiçosa, o principal do
 * {@code SecurityContext} só existe depois que alguém resolveu a identidade,
 * e o claim do token era perdido quando a regra de caminho não a resolvia
 * antes. O filtro roda depois do casamento da rota, na thread de trabalho dos
 * endpoints bloqueantes, onde ler a identidade preguiçosa é permitido.
 */
@Provider
@Priority(Priorities.AUTHENTICATION + 1)
public class TenantFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(TenantFilter.class);
    private static final String HEADER_NAME = "X-Tenant-Id";
    private static final String TENANT_ID_ATTRIBUTE = "tenant_id";
    private static final String DEFAULT_TENANT = "default";

    private final RequestScopedTenantProvider tenantProvider;
    private final SecurityIdentity securityIdentity;
    private final boolean allowAnonymousHeader;

    @Inject
    public TenantFilter(RequestScopedTenantProvider tenantProvider,
                        SecurityIdentity securityIdentity,
                        @ConfigProperty(name = "archlens.tenant.allow-anonymous-header", defaultValue = "false")
                        boolean allowAnonymousHeader) {
        this.tenantProvider = tenantProvider;
        this.securityIdentity = securityIdentity;
        this.allowAnonymousHeader = allowAnonymousHeader;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) throws IOException {
        String path = normalizePath(requestContext.getUriInfo().getPath());
        if (path.startsWith("public/")) {
            return;
        }

        String headerTenant = requestContext.getHeaderString(HEADER_NAME);
        String tenantId;

        if (securityIdentity.isAnonymous()) {
            if (!allowAnonymousHeader) {
                throw new UnauthorizedException();
            }
            tenantId = headerTenant;
            if (tenantId == null || tenantId.isBlank()) {
                LOG.warnf("No credential and no %s header, falling back to '%s'", HEADER_NAME, DEFAULT_TENANT);
                tenantId = DEFAULT_TENANT;
            }
        } else {
            tenantId = extractTenant(securityIdentity);
            if (tenantId == null || tenantId.isBlank()) {
                LOG.warnf("Credential %s has no %s, rejecting request",
                        securityIdentity.getPrincipal().getName(), TENANT_ID_ATTRIBUTE);
                throw new ForbiddenException("Credential has no tenant");
            }
            if (headerTenant != null && !headerTenant.isBlank() && !headerTenant.equals(tenantId)) {
                LOG.warnf("Ignoring spoofed %s header (JWT/API key tenant=%s, header=%s)",
                        HEADER_NAME, tenantId, headerTenant);
            }
        }

        tenantProvider.setTenantId(tenantId);
        MDC.put("tenantId", tenantId);
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        return path.startsWith("/") ? path.substring(1) : path;
    }

    private static String extractTenant(SecurityIdentity identity) {
        if (identity.getPrincipal() instanceof OidcJwtCallerPrincipal jwtPrincipal) {
            try {
                return jwtPrincipal.getClaims().getClaimValueAsString(TENANT_ID_ATTRIBUTE);
            } catch (Exception e) {
                LOG.debugf("Could not extract tenant_id from JWT: %s", e.getMessage());
                return null;
            }
        }
        Object tenantId = identity.getAttribute(TENANT_ID_ATTRIBUTE);
        return tenantId != null ? tenantId.toString() : null;
    }
}
