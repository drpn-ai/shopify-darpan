package shopify.facade.settings

import darpan.config.DarpanSettings
import darpan.facade.common.TenantAccessSupport
import darpan.ops.ErrorChatSupport
import darpan.reconciliation.support.ReconciliationSmokeTestSupport
import darpan.reconciliation.support.SharedMoqui
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.moqui.context.ExecutionContext
import shopify.graphql.ShopifySourceCatalog

import java.sql.Timestamp
import java.time.Instant

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/** DAR-ADMIN-020: the admin board of Shopify API versions across tenants, saved dates, and the daily alerts-room job. */
@SharedMoqui
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShopifyApiVersionAdminServicesSmokeTests {
    private ExecutionContext ec
    private final List<String> alerts = []

    @BeforeAll
    void setup() {
        ec = ReconciliationSmokeTestSupport.initMoqui(ReconciliationSmokeTestSupport.resolveBackendRoot(), "shopify-api-version-admin-smoke")
        ReconciliationSmokeTestSupport.seedCompanyScope(ec)
        asSystem {
            ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: "VERSION_T2", description: "Second Tenant",
                    groupTypeEnumId: TenantAccessSupport.DARPAN_COMPANY_GROUP_TYPE_ENUM_ID]).createOrUpdate()
            connection("APIV_1", "KREWE", "2025-07")                        // retired: alerts every day
            connection("APIV_2", "VERSION_T2", "2025-07")                   // the same version in another tenant
            connection("APIV_3", "KREWE", "2026-10")
            connection("APIV_4", "KREWE", "2024-01", [isArchived: "Y"])     // in the bin: not live
            connection("APIV_5", "VERSION_T2", "2024-04", [isActive: "N"])  // switched off: not live
        }
        DarpanSettings.rowLoader = { -> [(ErrorChatSupport.WEBHOOK_SETTING): [settingValue: "https://chat.googleapis.com/v1/spaces/ALERTS/messages"]] as Map<String, Map> }
        ErrorChatSupport.postHook = { String url, Map payload -> alerts << (payload.text as String); return [ok: true, statusCode: 200] }
    }

    @AfterAll
    void cleanup() {
        asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersionOverride").deleteAll() }
        ErrorChatSupport.resetForTests()
        DarpanSettings.resetForTests()
        ReconciliationSmokeTestSupport.cleanupMoqui(ec)
    }

    @BeforeEach
    void clear() {
        ec.message.clearErrors()
        alerts.clear()
    }

    @Test
    void aTenantUserCannotListOrSave() {
        setSuperAdmin(false)
        assertNull(call("list#ShopifyApiVersions", [:]).shopifyApiVersions)
        ec.message.clearErrors()
        call("save#ShopifyApiVersion", [apiVersion: "2026-01", retiresDate: Timestamp.from(Instant.parse("2027-02-01T15:00:00Z"))])
        assertTrue(ec.message.hasError())
        assertEquals(0L, asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersion").count() })
        ec.message.clearErrors()
        call("save#ShopifyApiVersion", [apiVersion: "2027-01", supported: "Y"])
        assertTrue(ec.message.hasError())
        assertEquals(0L, asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersionOverride").count() })
    }

    @Test
    void theBoardListsEveryTenantsLiveConnectionsUnderTheirVersion() {
        setSuperAdmin(true)
        Map out = call("list#ShopifyApiVersions", [:])
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertEquals(90, out.warnDays)
        List<Map> board = (List<Map>) out.shopifyApiVersions
        Map retired = board.find { it.apiVersion == "2025-07" }
        assertEquals("RETIRED", retired.state)
        assertEquals(["Krewe", "Second Tenant"], ((List<Map>) retired.connections)*.tenantName)
        assertTrue(retired.needsAttention as boolean)
        assertEquals(1, board.find { it.apiVersion == "2026-10" }.connectionCount)
        assertNull(board.find { it.apiVersion in ["2024-01", "2024-04"] }, "binned and switched-off connections are not live")
        assertTrue(board.find { it.apiVersion == "2026-01" }.supportedByDarpan as boolean, "a supported version is listed with no connection on it")
    }

    @Test
    void aSavedDateWinsAndAnEmptyOneGoesBackToShopifysRule() {
        setSuperAdmin(true)
        Timestamp moved = Timestamp.from(Instant.parse("2027-02-01T15:00:00Z"))
        Map saved = (Map) call("save#ShopifyApiVersion", [apiVersion: " 2026-01 ", retiresDate: moved, note: " Shopify extended it "]).shopifyApiVersion
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertEquals("RECORDED", saved.dateSource)
        assertEquals(moved, saved.retiresDate)
        assertEquals("Shopify extended it", saved.note)

        Map cleared = (Map) call("save#ShopifyApiVersion", [apiVersion: "2026-01"]).shopifyApiVersion
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertEquals("SHOPIFY_RULE", cleared.dateSource)
        assertEquals(Timestamp.from(Instant.parse("2027-01-16T15:00:00Z")), cleared.retiresDate)
        assertEquals(0L, asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersion").count() })
    }

    @Test
    void onlyADatedVersionCanBeSaved() {
        setSuperAdmin(true)
        call("save#ShopifyApiVersion", [apiVersion: "unstable", retiresDate: Timestamp.from(Instant.parse("2027-02-01T15:00:00Z"))])
        assertTrue(ec.message.errors.join(" ").contains("year and month"))
    }

    @Test
    void aSuperAdminAddsAVersionWithoutADeployAndTakesItBack() {
        // DAR-BE-309: supported Y adds a version to what Darpan accepts; DEFAULT removes the override.
        setSuperAdmin(true)
        Map added = (Map) call("save#ShopifyApiVersion", [apiVersion: "2027-01", supported: "y"]).shopifyApiVersion
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertTrue(added.supportedByDarpan as boolean)
        assertEquals("Y", added.supportOverride)
        assertNotNull(ShopifySourceCatalog.requireSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2027-01"))
        assertEquals(0L, asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersion").count() }, "no retirement date was saved")

        call("save#ShopifyApiVersion", [apiVersion: "2027-01", supported: "DEFAULT"])
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2027-01"))
        assertEquals(0L, asSystem { ec.entity.find("darpan.shopify.ShopifyApiVersionOverride").count() })
    }

    @Test
    void withdrawingAVersionKeepsItsSavedDateAndRefusesReadsOnIt() {
        setSuperAdmin(true)
        Timestamp moved = Timestamp.from(Instant.parse("2027-02-01T15:00:00Z"))
        call("save#ShopifyApiVersion", [apiVersion: "2026-01", retiresDate: moved])
        Map withdrawn = (Map) call("save#ShopifyApiVersion", [apiVersion: "2026-01", supported: "N"]).shopifyApiVersion
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertFalse(withdrawn.supportedByDarpan as boolean)
        assertEquals("RECORDED", withdrawn.dateSource, "a support-only save leaves the saved date alone")
        assertNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2026-01"))

        call("save#ShopifyApiVersion", [apiVersion: "2026-01", supported: "DEFAULT"])
        call("save#ShopifyApiVersion", [apiVersion: "2026-01"])
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertNotNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "2026-01"))
    }

    @Test
    void supportIsYNOrDefaultAndUnstableCanBeWithdrawn() {
        setSuperAdmin(true)
        call("save#ShopifyApiVersion", [apiVersion: "2027-01", supported: "maybe"])
        assertTrue(ec.message.errors.join(" ").contains("Y, N or DEFAULT"), "${ec.message.errors}")
        ec.message.clearErrors()
        call("save#ShopifyApiVersion", [apiVersion: "unstable", supported: "N"])
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertNull(ShopifySourceCatalog.getSource(ShopifySourceCatalog.SHOPIFY_ORDERS, "unstable"))
        call("save#ShopifyApiVersion", [apiVersion: "unstable", supported: "DEFAULT"])
    }

    @Test
    void theDailyJobTellsTheAlertsRoomAboutTheRetiredVersionInUse() {
        Map out = (Map) ec.service.sync().name("ops.ShopifyApiVersionAlertServices.send#ShopifyApiVersionAlerts").disableAuthz().call()
        assertFalse(ec.message.hasError(), "${ec.message.errors}")
        assertTrue(out.posted as boolean)
        assertEquals(1, alerts.size())
        assertTrue(alerts[0].contains("2025-07") && alerts[0].contains("Krewe (APIV_1)") && alerts[0].contains("Second Tenant (APIV_2)"), alerts[0])
        assertFalse(alerts[0].contains("2026-10"), alerts[0])
    }

    private Map call(String verbNoun, Map params) {
        return (Map) ec.service.sync().name("admin.ShopifyApiVersionAdminServices.${verbNoun}").parameters(params).disableAuthz().call()
    }

    private void connection(String id, String tenant, String version, Map extra = [:]) {
        ec.entity.makeValue("darpan.shopify.ShopifyAuthConfig").setAll([shopifyAuthConfigId: id, companyUserGroupId: tenant,
                shopApiUrl: "https://${id.toLowerCase()}.myshopify.com".toString(), apiVersion: version, accessToken: "shpat_test"] + extra).createOrUpdate()
    }

    private <T> T asSystem(Closure<T> body) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try { return body.call() } finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
    }

    private void setSuperAdmin(boolean on) {
        String userId = ec.user.userId
        asSystem {
            ec.entity.find("moqui.security.UserGroupMember").condition("userGroupId", "DARPAN_SUPER_ADMIN").condition("userId", userId).deleteAll()
            if (on) {
                ec.entity.makeValue("moqui.security.UserGroup").setAll([userGroupId: "DARPAN_SUPER_ADMIN", description: "Darpan super admin"]).createOrUpdate()
                ec.entity.makeValue("moqui.security.UserGroupMember").setAll([userGroupId: "DARPAN_SUPER_ADMIN", userId: userId,
                        fromDate: Timestamp.valueOf("2026-01-01 00:00:00")]).createOrUpdate()
            }
        }
    }
}
