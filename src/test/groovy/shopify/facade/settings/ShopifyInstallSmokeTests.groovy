package shopify.facade.settings

import darpan.facade.common.TenantAccessSupport
import darpan.reconciliation.notification.TenantNotificationSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext

import java.nio.file.Path
import java.sql.Timestamp

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-275 — the install round trip: begin#ShopifyInstall, then the public callback. What matters is
 * what the callback refuses (forged signature, another store, replay, missing scopes) and that an
 * install never touches a connection made by pasting a token.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyInstallSmokeTests {
    private static final String TEST_USER_ID = "TEST_CUSTOMER_USER"
    private static final String OWNER = "KREWE"
    private static final String VIEWER = "GORJANA"
    private static final String SHOP = "acme-test.myshopify.com"
    private static final String APP_ID = "SHOPIFY_APP_TEST"
    private static final String SECRET = "test-client-secret"
    private static final String SCOPES = "read_orders,read_returns,read_all_orders"
    private static final String APP_BASE = "https://app.example.com"
    private static final Timestamp TEST_FROM_DATE = Timestamp.valueOf("2026-05-01 00:00:00")

    private ExecutionContext ec

    @BeforeAll
    void setup() {
        Path backendRoot = ReconciliationSmokeTestSupport.resolveBackendRoot()
        ec = ReconciliationSmokeTestSupport.initMoqui(backendRoot, "shopify-install-smoke")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        ec.artifactExecution.disableAuthz()
        // the endpoint catalog (SourceSystemConnector rows naming darpan.shopify.ShopifyAuthConfig)
        ec.entity.makeDataLoader().location("component://darpan/data/DarpanSystemSourceSeedData.xml").dummyFks(true).load()
        ec.entity.makeDataLoader().location("component://darpan/data/SourceSystemConnectorSeedData.xml").dummyFks(true).load()
        // SourceConfigEndpointAccess.configTypeEnumId has a DB FK to Enumeration (SecuritySeedData in prod)
        ec.entity.makeValue("moqui.basic.EnumerationType").setAll([enumTypeId: "DarpanSharedConfigType", description: "shared config types"]).createOrUpdate()
        ec.entity.makeValue("moqui.basic.Enumeration").setAll([enumId: "SCFG_SHOPIFY_AUTH", description: "Shopify auth config",
                enumTypeId: "DarpanSharedConfigType"]).createOrUpdate()
        [TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID].each {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: it, description: it,
                    groupTypeEnumId: TenantAccessSupport.DARPAN_PERMISSION_GROUP_TYPE_ENUM_ID]).createOrUpdate()
        }
        grant(OWNER, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        seedTenant(VIEWER, "Viewer tenant")
        grant(VIEWER, TenantAccessSupport.DARPAN_COMPANY_VIEW_ONLY_GROUP_ID)
        ec.entity.makeValue("darpan.shopify.ShopifyApp").setAll([
                shopifyAppId: APP_ID, distribution: "CUSTOM", shopDomain: SHOP, tenantUserGroupId: OWNER, clientId: "test-client-id",
                clientSecret: SECRET, scopes: SCOPES, isActive: "Y"]).createOrUpdate()
        ec.entity.makeValue("darpan.shopify.ShopifyAuthConfig").setAll([
                shopifyAuthConfigId: "PASTED_TOKEN_CONFIG", companyUserGroupId: OWNER, shopApiUrl: "https://${SHOP}".toString(),
                apiVersion: "2026-01", accessToken: "shpat_pasted", isActive: "Y"]).createOrUpdate()
        System.setProperty(TenantNotificationSupport.APP_BASE_URL_PROPERTY, APP_BASE)
        System.setProperty(ShopifyInstallSupport.REDIRECT_URI_PROPERTY, "https://api.example.com/apps/shopify/installCallback")
    }

    @AfterAll
    void cleanup() {
        System.clearProperty(TenantNotificationSupport.APP_BASE_URL_PROPERTY)
        System.clearProperty(ShopifyInstallSupport.REDIRECT_URI_PROPERTY)
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void asOwner() {
        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, OWNER)
        ShopifyOAuthClient.setPostHook { String url, Map form ->
            [status: 200, body: [access_token: "shpat_new_${form.code}".toString(), scope: SCOPES, expires_in: 3600,
                                 refresh_token: "shprt_new", refresh_token_expires_in: 7776000]]
        }
    }

    @AfterEach
    void resetHook() { ShopifyOAuthClient.resetPostHook() }

    @Test
    void installStoresItsOwnConnectionAndLeavesThePastedOneAlone() {
        String state = beginState("acme-test")
        String redirect = ShopifyInstallSupport.handleCallback(ec, signed([code: "c1", shop: SHOP, state: state]))
        assertEquals("${APP_BASE}/settings?shopify=connected".toString(), redirect)

        def installed = installedRow()
        assertNotNull(installed)
        assertEquals(OWNER, installed.companyUserGroupId)
        assertEquals(TEST_USER_ID, installed.createdByUserId)
        assertEquals("shpat_new_c1", installed.accessToken)
        assertEquals("shprt_new", installed.refreshToken)
        assertNotNull(installed.accessTokenExpiresDate)
        // D20 (Aditi 2026-11-28, on by default) through endpoint rows, never the legacy canReadOrders flag (DAR-BE-275's
        // LegacyCanReadOrdersRatchetTest): the install writes an enabled row for every catalog endpoint of the connection.
        List<String> endpoints = darpan.reconciliation.automation.SourceEndpointAccessSupport.listEndpointsForConfig(ec, "SCFG_SHOPIFY_AUTH",
                installed.shopifyAuthConfigId as String)*.systemEnumId
        assertTrue(endpoints.contains("SHOPIFY"), "the Shopify catalog is loaded: ${endpoints}")
        List endpointRows = ec.entity.find("darpan.reconciliation.SourceConfigEndpointAccess").condition("configId", installed.shopifyAuthConfigId)
                .useCache(false).list()
        assertEquals(endpoints.sort(), endpointRows*.systemEnumId.sort(), "one row per catalog endpoint")
        assertTrue(endpointRows.every { it.isEnabled == "Y" && it.companyUserGroupId == OWNER }, "every endpoint enabled, owned by the install's tenant")
        assertEquals("N", installed.canReadOrders, "the legacy flag is not written")

        def pasted = ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAuthConfigId", "PASTED_TOKEN_CONFIG").useCache(false).one()
        assertEquals("shpat_pasted", pasted.accessToken)
        assertNull(pasted.shopifyAppId)

        // A re-install updates the same row instead of adding a second connection.
        String again = beginState(SHOP)
        ShopifyInstallSupport.handleCallback(ec, signed([code: "c2", shop: SHOP, state: again]))
        List rows = ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAppId", APP_ID).useCache(false).list()
        assertEquals(1, rows.size())
        assertEquals("shpat_new_c2", rows.first().accessToken)
    }

    /** DAR-BE-420 P1: re-installing a binned store restores that same row (never a second connection), with fresh tokens. */
    @Test
    void reinstallingABinnedStoreRestoresItsConnection() {
        ShopifyInstallSupport.handleCallback(ec, signed([code: "c5", shop: SHOP, state: beginState(SHOP)]))
        String id = installedRow().shopifyAuthConfigId as String
        assertTrue(darpan.facade.common.ConnectionBin.binRow(ec, "darpan.shopify.ShopifyAuthConfig", "shopifyAuthConfigId", id, OWNER))
        assertEquals("Y", installedRow().isArchived)

        assertTrue(ShopifyInstallSupport.handleCallback(ec, signed([code: "c6", shop: SHOP, state: beginState(SHOP)])).endsWith("shopify=connected"))

        List rows = ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAppId", APP_ID).useCache(false).list()
        assertEquals([id], rows*.shopifyAuthConfigId, "the same connection, never a second one")
        assertEquals("N", rows.first().isArchived)
        assertNull(rows.first().archivedDate, "retention can never take it")
        assertEquals("shpat_new_c6", rows.first().accessToken)
    }

    /** S2b (Session 022 review): a token read on a thread with no context makes one and destroys it; nothing is left behind. */
    @Test
    void aTokenReadOnAThreadWithNoContextLeavesNoContextBehind() {
        def ecfi = (org.moqui.impl.context.ExecutionContextFactoryImpl) org.moqui.Moqui.getExecutionContextFactory()
        String token = null
        long threadId = -1L
        Throwable failure = null
        Thread reader = new Thread({
            threadId = Thread.currentThread().id
            try { token = ShopifyTokenSupport.currentAccessToken(null, "PASTED_TOKEN_CONFIG") } catch (Throwable t) { failure = t }
        })
        reader.start()
        reader.join(30_000L)
        assertNull(failure, "${failure}")
        assertEquals("shpat_pasted", token)
        assertFalse(ecfi.activeContextMap.containsKey(threadId), "the context made for the read is destroyed")

        // A thread that already has its context keeps it: the read does not destroy what it did not make.
        def own = ec
        assertEquals("shpat_pasted", ShopifyTokenSupport.currentAccessToken(null, "PASTED_TOKEN_CONFIG"))
        assertTrue(ecfi.activeContext.get().is(own), "the caller's own context is untouched")
    }

    @Test
    void theCallbackStoresTheInstallWithNoSessionAndAuthzOn() {
        // Live test 2026-11-13 found this: the real callback has no user and authz on, and the create was refused
        // (ArtifactAuthorizationException -> store_failed). Every other test here runs with authz disabled.
        String state = beginState(SHOP)
        String username = ec.user.username
        ec.user.logoutUser()
        ec.artifactExecution.enableAuthz()
        try {
            assertNull(ec.user.userId)
            assertTrue(ShopifyInstallSupport.handleCallback(ec, signed([code: "c9", shop: SHOP, state: state])).endsWith("shopify=connected"))
        } finally {
            ec.artifactExecution.disableAuthz()
            ec.user.internalLoginUser(username)
        }
        assertEquals("shpat_new_c9", installedRow().accessToken)
    }

    @Test
    void aForgedSignatureIsRefusedAndDoesNotBurnTheState() {
        String state = beginState(SHOP)
        Map forged = signed([code: "c3", shop: SHOP, state: state])
        forged.hmac = "0" * 64
        assertTrue(ShopifyInstallSupport.handleCallback(ec, forged).endsWith("reason=bad_signature"))
        // The real callback still works: someone without the secret cannot cancel a pending install.
        assertTrue(ShopifyInstallSupport.handleCallback(ec, signed([code: "c3", shop: SHOP, state: state])).endsWith("shopify=connected"))
    }

    @Test
    void aReplayedCallbackIsRefused() {
        String state = beginState(SHOP)
        Map params = signed([code: "c4", shop: SHOP, state: state])
        assertTrue(ShopifyInstallSupport.handleCallback(ec, params).endsWith("shopify=connected"))
        assertTrue(ShopifyInstallSupport.handleCallback(ec, params).endsWith("reason=already_used"))
    }

    @Test
    void aCodeForAnotherStoreIsRefused() {
        String state = beginState(SHOP)
        String redirect = ShopifyInstallSupport.handleCallback(ec, signed([code: "c5", shop: "other-store.myshopify.com", state: state]))
        assertTrue(redirect.endsWith("reason=shop_mismatch"))
    }

    @Test
    void missingScopesAreRefusedAndNothingIsStored() {
        ShopifyOAuthClient.setPostHook { String url, Map form ->
            [status: 200, body: [access_token: "shpat_short", scope: "read_orders", expires_in: 3600,
                                 refresh_token: "shprt_short", refresh_token_expires_in: 7776000]]
        }
        String state = beginState(SHOP)
        assertTrue(ShopifyInstallSupport.handleCallback(ec, signed([code: "c6", shop: SHOP, state: state])).endsWith("reason=missing_scopes"))
        assertFalse(ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("accessToken", "shpat_short").useCache(false).list() as boolean)
    }

    @Test
    void unknownStoreAndViewOnlyTenantCannotStartAnInstall() {
        Map<String, Object> unknown = beginInstall("not-set-up.myshopify.com")
        assertFalse(unknown.ok as boolean)
        assertTrue((unknown.errors as List).join(" ").contains("No Darpan Shopify app"))

        ec.message.clearErrors()
        ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, VIEWER)
        Map<String, Object> viewOnly = beginInstall(SHOP)
        assertFalse(viewOnly.ok as boolean)
        assertNull(viewOnly.authorizeUrl)
    }

    @Test
    void anotherTenantCannotStartAnInstallOnThisClientsStore() {
        // Review finding 1: without the app's tenant, any tenant could send a store's staff a link and keep its token.
        grant(VIEWER, TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID)
        try {
            ec.user.setPreference(TenantAccessSupport.ACTIVE_TENANT_PREFERENCE_KEY, VIEWER)
            Map<String, Object> result = beginInstall(SHOP)
            assertFalse(result.ok as boolean)
            assertNull(result.authorizeUrl)
        } finally {
            ec.entity.find(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).condition("tenantUserGroupId", VIEWER)
                    .condition("permissionUserGroupId", TenantAccessSupport.DARPAN_COMPANY_EDITOR_GROUP_ID).deleteAll()
        }
    }

    @Test
    void anAppReassignedWhileTheInstallWasPendingIsRefusedAtTheCallback() {
        String state = beginState(SHOP)
        def app = ec.entity.find("darpan.shopify.ShopifyApp").condition("shopifyAppId", APP_ID).useCache(false).one()
        app.set("tenantUserGroupId", VIEWER); app.update()
        try {
            assertTrue(ShopifyInstallSupport.handleCallback(ec, signed([code: "c7", shop: SHOP, state: state])).endsWith("reason=not_configured"))
        } finally {
            app.set("tenantUserGroupId", OWNER); app.update()
        }
    }

    @Test
    void theAuthorizeUrlNeverCarriesTheSecret() {
        Map<String, Object> result = beginInstall(SHOP)
        assertTrue(result.ok as boolean, "${result.errors}")
        assertTrue((result.authorizeUrl as String).startsWith("https://${SHOP}/admin/oauth/authorize?"))
        assertFalse(result.toString().contains(SECRET))
    }

    // ---- helpers -------------------------------------------------------------------------------

    private Map<String, Object> beginInstall(String shopDomain) {
        return (Map<String, Object>) ec.service.sync().name("facade.ShopifyFacadeServices.begin#ShopifyInstall")
                .parameters([shopDomain: shopDomain]).disableAuthz().call()
    }

    private String beginState(String shopDomain) {
        ec.message.clearErrors()
        Map<String, Object> result = beginInstall(shopDomain)
        assertTrue(result.ok as boolean, "${result.errors}")
        String url = result.authorizeUrl as String
        return URLDecoder.decode((url =~ /state=([^&]+)/)[0][1] as String, "UTF-8")
    }

    private static Map<String, Object> signed(Map<String, Object> params) {
        Map<String, Object> withTime = params + [timestamp: "1763030000"]
        String message = withTime.keySet().sort().collect { "${it}=${withTime[it]}" }.join("&")
        return withTime + [hmac: ShopifyInstallSupport.hmacHex(SECRET, message)]
    }

    private def installedRow() {
        return ec.entity.find("darpan.shopify.ShopifyAuthConfig").condition("shopifyAppId", APP_ID).useCache(false).one()
    }

    private void seedTenant(String tenantId, String label) {
        ec.entity.makeValue("moqui.security.UserGroup").setAll([
                userGroupId: tenantId, description: label, groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID,
        ]).createOrUpdate()
        ec.entity.makeValue("moqui.security.UserGroupMember").setAll([
                userGroupId: tenantId, userId: TEST_USER_ID, fromDate: TEST_FROM_DATE,
        ]).createOrUpdate()
    }

    private void grant(String tenantId, String permissionGroupId) {
        ec.entity.makeValue(TenantAccessSupport.TENANT_USER_PERMISSION_GROUP_MEMBER_ENTITY_NAME).setAll([
                tenantUserGroupId: tenantId, userId: TEST_USER_ID, permissionUserGroupId: permissionGroupId, fromDate: TEST_FROM_DATE,
        ]).createOrUpdate()
    }
}
