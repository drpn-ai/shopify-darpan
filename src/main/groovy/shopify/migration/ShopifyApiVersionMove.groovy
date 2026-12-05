package shopify.migration

import darpan.facade.common.TenantScopedFinder

/**
 * DAR-BE-456, migration SHOPIFY_API_2026_10 (data/ShopifyMigrationSeedData.xml). Shopify retires Admin API 2026-01 on
 * 2027-01-16 15:00 UTC and then silently answers with its oldest accessible version, so every Shopify connection on a dated
 * version older than {@link #TARGET} moves to it: live, switched-off and binned rows alike, so that a restore or a switch
 * back on is not on a retired version. "unstable" and newer versions are left alone; a stored value that is not a dated
 * version is named in the messages and left. Idempotent: a second run finds nothing older than the target.
 * TARGET must be in ShopifySourceCatalog.SUPPORTED_API_VERSIONS in the same build (a test holds it), or every read on a
 * moved connection is refused.
 */
class ShopifyApiVersionMove {
    static final String TARGET = "2026-10"
    static final String CONFIG = "darpan.shopify.ShopifyAuthConfig"

    /** connections: [shopifyAuthConfigId, companyUserGroupId, tenantName, apiVersion, description, isActive, isArchived]. */
    static Map<String, List<Map>> plan(List<Map> connections) {
        List<Map> moves = []
        List<Map> left = []
        List<Map> sorted = (connections ?: []).sort(false) { Map a, Map b ->
            (a.tenantName ?: a.companyUserGroupId ?: "") <=> (b.tenantName ?: b.companyUserGroupId ?: "") ?:
                    (a.shopifyAuthConfigId ?: "") <=> (b.shopifyAuthConfigId ?: "")
        }
        sorted.each { Map c ->
            String v = c.apiVersion?.toString()?.trim()?.toLowerCase() ?: ""
            if (v ==~ /\d{4}-(0[1-9]|1[0-2])/) {
                if (v < TARGET) moves << [shopifyAuthConfigId: c.shopifyAuthConfigId, from: v, to: TARGET, line: line(c, "${v} -> ${TARGET}")]
            } else if (v != "unstable") {
                left << [shopifyAuthConfigId: c.shopifyAuthConfigId, line: line(c, "\"${c.apiVersion ?: ''}\" is not a dated version, left as it is")]
            }
        }
        return [moves: moves, left: left]
    }

    private static String line(Map c, String what) {
        List<String> state = []
        if (c.isActive == "N") state << "switched off"
        if (c.isArchived == "Y") state << "in the bin"
        String name = c.description ? " ${c.description}" : ""
        String flags = state ? " (${state.join(', ')})" : ""
        return "${c.tenantName ?: c.companyUserGroupId} (${c.companyUserGroupId}): connection ${c.shopifyAuthConfigId}${name}${flags}, ${what}".toString()
    }

    // ---- Moqui ---------------------------------------------------------------------------------------------------------

    /** Run by run#PendingMigrations with authz disabled; every tenant's connections, read and written unscoped by design. */
    static Map<String, Object> run(def ec, boolean dryRun) {
        List rows = TenantScopedFinder.findGlobalUnscoped(ec, CONFIG,
                "DAR-BE-456 migration SHOPIFY_API_2026_10: every tenant's Shopify connections move off a retiring API version")
                .selectFields(["shopifyAuthConfigId", "companyUserGroupId", "apiVersion", "description", "isActive", "isArchived"])
                .useCache(false).list()
        List<String> tenantIds = rows.collect { it.companyUserGroupId as String }.unique()
        Map<String, String> names = tenantIds ? TenantScopedFinder.findGlobalUnscoped(ec, "moqui.security.UserGroup",
                "DAR-BE-456 migration SHOPIFY_API_2026_10: tenant names for the dry run's lines")
                .condition("userGroupId", "in", tenantIds).useCache(false).list()
                .collectEntries { [(it.userGroupId): it.description] } : [:]
        List<Map> connections = rows.collect { def r ->
            [shopifyAuthConfigId: r.shopifyAuthConfigId, companyUserGroupId: r.companyUserGroupId, tenantName: names.get(r.companyUserGroupId),
             apiVersion: r.apiVersion, description: r.description, isActive: r.isActive, isArchived: r.isArchived] as Map
        }
        Map<String, List<Map>> p = plan(connections)
        if (!dryRun) {
            p.moves.each { Map m ->
                def v = TenantScopedFinder.findGlobalUnscoped(ec, CONFIG, "DAR-BE-456 migration SHOPIFY_API_2026_10: the connection being moved")
                        .condition("shopifyAuthConfigId", m.shopifyAuthConfigId).useCache(false).forUpdate(true).one()
                if (v != null) { v.set("apiVersion", TARGET); v.update() }
            }
        }
        List<String> messages = ["${dryRun ? 'Would move' : 'Moved'} ${p.moves.size()} Shopify connection(s) to API ${TARGET}.".toString()]
        messages.addAll(p.moves*.line as List<String>)
        messages.addAll(p.left*.line as List<String>)
        return [rowsChangedCount: p.moves.size(), messages: messages]
    }
}
