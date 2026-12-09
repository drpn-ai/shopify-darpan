package shopify.facade.settings

import darpan.facade.common.TenantScopedFinder
import darpan.ops.ErrorChatSupport
import shopify.graphql.ShopifyApiVersions
import shopify.graphql.ShopifySourceCatalog

import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.regex.Matcher

/**
 * DAR-ADMIN-020. When Shopify stops serving each Admin API version, and which live connections, in every tenant, still
 * name it. Shopify's rule (shopify.dev/docs/api/usage/versioning, read 2026-12-05): version YYYY-MM stays accessible
 * until the 16th of the same month a year later, 15:00 UTC; after that Shopify silently answers with its oldest
 * accessible version. A date saved in darpan.shopify.ShopifyApiVersion wins over the rule (for when Shopify moves one).
 * Nothing is seeded: a deploy's darpan-seed load is an upsert, so a seeded row would overwrite a date saved in prod.
 */
class ShopifyApiVersionSupport {
    /** A version in use this close to retiring needs attention: one Shopify release cycle. */
    static final int WARN_DAYS = 90
    /** The days left on which the daily job tells the alerts room; a retired or undated version in use is told every day. */
    static final List<Long> ALERT_DAYS = [90L, 30L, 7L].asImmutable()

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm 'UTC'", Locale.ENGLISH).withZone(ZoneOffset.UTC)

    /** Shopify's retirement for a dated version (YYYY-MM); null for unstable or anything else. */
    static Instant ruleRetiresAt(String version) {
        Matcher m = (version ?: "") =~ /^(\d{4})-(0[1-9]|1[0-2])$/
        if (!m.matches()) return null
        return ZonedDateTime.of((m.group(1) as int) + 1, m.group(2) as int, 16, 15, 0, 0, 0, ZoneOffset.UTC).toInstant()
    }

    static String normalizeVersion(Object raw) {
        String v = raw?.toString()?.trim()?.toLowerCase()
        return v ?: null
    }

    /**
     * One row per version: every version a live connection names, every dated version Darpan accepts ({@code supported}, the
     * versions in effect: ShopifyApiVersions), every saved date and every saved support override.
     * connections: [shopifyAuthConfigId, apiVersion, tenantId, tenantName, shopApiUrl, description];
     * recorded: version -> [retiresDate, note]; overrides: version -> Y/N (DAR-BE-309).
     */
    static List<Map> board(List<Map> connections, Map<String, Map> recorded, Collection<String> supported, Instant now,
                           Map<String, String> overrides = [:]) {
        Map<String, List<Map>> byVersion = [:]
        (connections ?: []).each { Map c ->
            String v = normalizeVersion(c.apiVersion)
            if (v) byVersion.computeIfAbsent(v) { [] } << c
        }
        Set<String> versions = new TreeSet<String>()
        versions.addAll(byVersion.keySet())
        Set<String> accepted = (supported ?: []).collect { normalizeVersion(it) }.findAll { it } as Set<String>
        Map<String, String> override = (overrides ?: [:]).collectEntries { k, v -> [(normalizeVersion(k)): v] } as Map<String, String>
        versions.addAll(accepted.findAll { ruleRetiresAt(it) != null })
        versions.addAll((recorded ?: [:]).keySet().collect { normalizeVersion(it) }.findAll { it })
        versions.addAll(override.keySet().findAll { it })

        return versions.collect { String v ->
            Map saved = (recorded ?: [:]).get(v)
            Instant retiresAt = saved?.retiresDate ? ((Timestamp) saved.retiresDate).toInstant() : ruleRetiresAt(v)
            List<Map> using = (byVersion.get(v) ?: []).sort(false) { Map a, Map b ->
                (a.tenantName ?: a.tenantId ?: "") <=> (b.tenantName ?: b.tenantId ?: "") ?: (a.shopifyAuthConfigId ?: "") <=> (b.shopifyAuthConfigId ?: "")
            }
            Long daysLeft = retiresAt ? ChronoUnit.DAYS.between(now, retiresAt) : null
            String state = retiresAt == null ? "UNDATED" : !now.isBefore(retiresAt) ? "RETIRED" : daysLeft <= WARN_DAYS ? "DUE" : "OK"
            return [apiVersion       : v,
                    retiresDate      : retiresAt ? Timestamp.from(retiresAt) : null,
                    dateSource       : saved?.retiresDate ? "RECORDED" : retiresAt ? "SHOPIFY_RULE" : null,
                    note             : saved?.note,
                    daysLeft         : daysLeft,
                    state            : state,
                    supportedByDarpan: accepted.contains(v),
                    supportOverride  : override.get(v),
                    // A live connection on a version Darpan refuses has every read refused, whatever its date.
                    needsAttention   : !using.isEmpty() && (state != "OK" || !accepted.contains(v)),
                    connectionCount  : using.size(),
                    connections      : using] as Map
        }
    }

    /** The alerts room's message for today, or null when nothing in use reaches a warning day, has retired or has no date. */
    static String alertText(List<Map> board) {
        List<String> lines = []
        (board ?: []).findAll { (it.connectionCount as int) > 0 }.each { Map v ->
            String who = ((List<Map>) v.connections).collect { Map c -> "${c.tenantName ?: c.tenantId} (${c.shopifyAuthConfigId})" }.join(", ")
            String when = v.retiresDate ? DAY.format(((Timestamp) v.retiresDate).toInstant()) : null
            if (v.state == "RETIRED") {
                lines << "• ${v.apiVersion} retired ${when}; Shopify now answers these with a newer version: ${who}".toString()
            } else if (v.state == "UNDATED") {
                lines << "• ${v.apiVersion} has no retirement date (not a dated Shopify version): ${who}".toString()
            } else if (v.state == "DUE" && ALERT_DAYS.contains(v.daysLeft as Long)) {
                lines << "• ${v.apiVersion} retires ${when} (${v.daysLeft} days left): ${who}".toString()
            }
        }
        if (!lines) return null
        return (["Shopify API versions to move (connection settings, API version):"] + lines).join("\n")
    }

    // ---- Moqui ---------------------------------------------------------------------------------------------------------

    /** The board from the database: every live (active, not binned) connection in every tenant. Callers gate who may see it. */
    static List<Map> loadBoard(def ec, Instant now = Instant.now()) {
        List configs = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.shopify.ShopifyAuthConfig",
                "DAR-ADMIN-020: which live Shopify connections, in every tenant, name each API version")
                .selectFields(["shopifyAuthConfigId", "companyUserGroupId", "apiVersion", "shopApiUrl", "description", "isActive", "isArchived"])
                .useCache(false).list()
                .findAll { it.isActive != "N" && it.isArchived != "Y" }
        List<String> tenantIds = configs.collect { it.companyUserGroupId as String }.unique()
        Map<String, String> tenantNames = tenantIds ? TenantScopedFinder.findGlobalUnscoped(ec, "moqui.security.UserGroup",
                "DAR-ADMIN-020: the names of the tenants that own Shopify connections")
                .condition("userGroupId", "in", tenantIds).useCache(false).list()
                .collectEntries { [(it.userGroupId): it.description] } : [:]
        List<Map> connections = configs.collect { def c ->
            [shopifyAuthConfigId: c.shopifyAuthConfigId, apiVersion: c.apiVersion, tenantId: c.companyUserGroupId,
             tenantName: tenantNames.get(c.companyUserGroupId) ?: c.companyUserGroupId, shopApiUrl: c.shopApiUrl, description: c.description] as Map
        }
        Map<String, Map> recorded = TenantScopedFinder.findGlobalUnscoped(ec, "darpan.shopify.ShopifyApiVersion",
                "DAR-ADMIN-020: platform-owned retirement dates, no tenant column")
                .useCache(false).list()
                .collectEntries { [(normalizeVersion(it.apiVersion)): [retiresDate: it.retiresDate, note: it.note]] }
        Map<String, String> overrides = ShopifyApiVersions.overrides()
        return board(connections, recorded, ShopifyApiVersions.effective(ShopifySourceCatalog.SUPPORTED_API_VERSIONS, overrides), now, overrides)
    }

    /** The daily job: one message to Darpan's alerts room (never a client room) when {@link #alertText} has one. */
    static Map sendAlerts(def ec) {
        List<Map> versions = loadBoard(ec)
        String text = alertText(versions)
        boolean posted = text ? ErrorChatSupport.postAlertText(ec, text) : false
        return [posted: posted, versionsNeedingAttention: versions.count { it.needsAttention } as int]
    }
}
