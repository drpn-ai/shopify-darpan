package shopify.reconciliation.automation

import shopify.graphql.ShopifyNestedPages
import shopify.graphql.ShopifyGraphqlQueryBuilder
import shopify.graphql.ShopifyGraphqlTransport
import shopify.graphql.ShopifySourceCatalog


import java.time.Instant
import java.util.regex.Matcher
import java.util.regex.Pattern

import static darpan.common.ValueSupport.normalize
import static darpan.common.ValueSupport.normalizeInt

/**
 * Per-EVENT Shopify records for returns reconciliation (DAR-BE-018, design §7). An event is a
 * refund OR a return; every in-window refund and every in-window return each emit their own row,
 * tagged with a refundOrReturnType. This is this class's SECOND reshape: it originally emitted one
 * record per ORDER carrying refundIds[]/returnIds[] id-set lists, then (2026-08-17 plan, Task 1) one
 * record per REFUND with a nullable returnId, and now (REVISION 2026-08-18, same plan) one record
 * per EVENT with no refund/return distinction beyond the refundOrReturnType tag — see the doc above
 * toRecords for the full shape history and why each reshape happened.
 *
 * CURSOR PATH, NOT BULK. refunds and returns are connections; ShopifyGraphqlQueryBuilder
 * .buildBulkQuery rejects connection-bearing fields because bulk JSONL emits their children as
 * separate __parentId lines and nothing here re-nests them. Cursor pagination returns naturally
 * nested objects — each order together with its own refunds and returns — which toRecords then
 * flattens into one output record per EVENT (refund or return) on that order.
 *
 * Ids are emitted BARE (GID tail). The OMS side stores a bare numeric Shopify reference, and the
 * SHOPIFY_GID_TAIL normalizer's type segment is a wildcard, so both sides land in the same space
 * regardless of whether the id names a Refund or a Return (design §2).
 *
 * WINDOW SEMANTICS (product-owner-verified 2026-08-13, replacing this class's original defect):
 * returns reconciliation checks the CREATION of the return/refund EVENT, not any order-level date.
 * Orders carrying a refund or return can be arbitrarily old, so this cannot window on order-level
 * created_at the way ShopifyOrdersSupport's order extract does — that put the two reconciliation
 * sides on near-disjoint populations (returns lag their order by days to weeks).
 *
 * Precedent: ShopifyExchangeSweepSupport windows its net on order updated_at with NO upper bound —
 * any return/refund activity bumps updated_at, but later, unrelated activity on the SAME order must
 * not hide an earlier in-window event, so there is deliberately no upper bound to bump past. The
 * actual date is filtered client-side from the event's own createdAt. This class follows the same
 * shape: the Shopify search below is a wide, lower-bound-only NET, and an authoritative
 * [floor, windowEnd) filter is applied here, in Groovy, against each refund's and each return's own
 * createdAt (see collectEvents/inWindow) — floor is windowStart WIDENED BACK by a lookback; see the
 * LOOKBACK section below for why the plain windowStart is not itself the floor.
 *
 * The net's trim is intentionally NOT `-return_status:no_return` alone: live probing (gorjana-
 * sandbox.myshopify.com, Admin API 2026-01, 2026-08-13, HTTP 200) showed that filter alone returns
 * only orders whose return_status has left NO_RETURN, and a refund issued with no Return object
 * attached (a refund-only order) never moves return_status — the filter silently drops the entire
 * refund-only population, gutting the refund match spine. The OR-widened trim below adds
 * financial_status refunded/partially_refunded so refund-only orders survive.
 *
 * LOOKBACK (Important #3, fix-wave-C re-review): the design's own measured fact (RQ-23, cited in
 * ReturnPresenceVerificationSupport's class doc) is that OMS lags Shopify by ~38 minutes. An OMS
 * return whose entryDate sits just inside windowStart can therefore point at a Shopify refund
 * created just BEFORE windowStart — with a plain [windowStart, windowEnd) client-side filter that
 * refund would never be fetched at all, the forward match would fail, and the reverse grace would
 * not rescue it either (it compares entryDate against now - graceHours, which is false for any run
 * made more than graceHours after windowStart — i.e. every normal daily run and every backfill).
 * That manufactures a recurring false missing-in-Shopify cohort, roughly one sync-lag wide, at the
 * start of every window. Fix: both the Shopify search NET and the client-side inWindow() filter use
 * a floor of [windowStart - lookback, windowEnd) instead of [windowStart, windowEnd) — lookbackHours
 * defaults to DEFAULT_LOOKBACK_HOURS (3h, matching ReturnPresenceVerificationSupport's own grace
 * default) and is threaded from the extract service as an option, not a bare literal. windowEnd is
 * unaffected — there was never an upper bound on the net to begin with (see above).
 *
 * The REPORTING window itself ([windowStart, windowEnd), unwidened) is not this class's concern: the
 * consumer (ReturnPresenceVerificationSupport) gates its reverse (missing-in-OMS) pass on the plain
 * windowStart its own caller already has, so a pre-window event fetched only because of this
 * lookback is available for forward matching but never independently reported missing-in-OMS.
 */
class ShopifyReturnRefsSupport {

    static final int DEFAULT_CONNECTION_PAGE_SIZE = 50
    static final int MAX_PAGE_COUNT = 20000
    // Important #3: matches ReturnPresenceVerificationSupport.DEFAULT_GRACE_HOURS in the other repo.
    // Keep the two in sync if either default ever moves — they encode the same RQ-23 sync-lag
    // assumption from opposite ends of the pipeline.
    static final int DEFAULT_LOOKBACK_HOURS = 3
    // The refundOrReturnType tag on the per-event record shape (REVISION 2026-08-18). See the doc
    // above toRecords for why this replaced the earlier refundId/returnId column split, and why the
    // emitted column is named refundOrReturnId rather than the internal "event" vocabulary this
    // class uses for the refund-or-return abstraction.
    static final String ID_TYPE_REFUND = "REFUND"
    static final String ID_TYPE_RETURN = "RETURN"
    /** Shopify ReturnStatus value for a finished return. See toRecords' CLOSED-UNREFUNDED section. */
    static final String RETURN_STATUS_CLOSED = "CLOSED"
    /** requestMetadata.filters key reporting how many rows the CLOSED-unrefunded rule dropped. */
    static final String CLOSED_UNREFUNDED_SUPPRESSED_KEY = "closedUnrefundedReturnsSuppressed"
    /**
     * DAR-OPS-029 S42a (conservation): requestMetadata.filters key counting the in-window returns represented by their
     * refund's row (the REFUNDED-RETURN NARROWING), so RETURN rows + this + CLOSED-unrefunded = the returns read.
     */
    static final String REFUNDED_RETURNS_KEY = "refundedReturnsRepresentedByRefund"

    private static final Pattern GID_TAIL = Pattern.compile('gid://shopify/[^/]+/(\\d+)(?:\\?.*)?$')
    private static final Pattern TRAILING_DIGITS = Pattern.compile('(\\d+)$')

    /**
     * DAR-BE-037 discovery verbs, taken from the STORE's own vocabulary rather than the docs. An
     * unfiltered events(subject_type:Order) sample on gorjana prod returned return_created /
     * refund_created / return_closed / return_tracking_info_created; the REST docs'
     * refund_success|_pending|_failure are payment-gateway verbs and none is the Refund object's.
     * Every verb guessed from the docs (return_requested, return_approved, exchange_created,
     * returns_request) returned zero rows.
     *
     * Coverage of the OMS return population over the captured 2026-08-16..17 window: the retired
     * orders(updated_at) net 33.4%, refund_success 29.3%, refund_created 13.1%, return_created 96.7%,
     * return_created OR refund_created 97.1%. Adding return_closed doubled event volume for +0.1% and
     * is deliberately excluded.
     */
    static final String DISCOVERY_ACTIONS = "action:return_created OR action:refund_created"
    /** events() is a plain connection; 250 is the Admin API's per-connection ceiling. */
    static final int EVENTS_PAGE_SIZE = 250
    /** nodes(ids:) caps at 250 ids per call. */
    static final int MAX_IDS_PER_NODES_CALL = 250
    /** Shopify retains event data for one year — documented, and the hard limit on this path. */
    static final int EVENT_RETENTION_DAYS = 365
    private static final long EVENT_RETENTION_MILLIS = EVENT_RETENTION_DAYS * 86_400_000L

    // The event's own id is kept for orders Shopify will not return by id (PAST THE READ LIMIT below).
    private static final String EVENTS_DOCUMENT = '''query DarpanShopifyReturnEventDiscovery($first: Int!, $after: String, $query: String) {
  events(first: $first, after: $after, query: $query, sortKey: CREATED_AT) {
    pageInfo { hasNextPage endCursor }
    nodes { id ... on BasicEvent { subjectId } }
  }
}'''

    /**
     * PAST THE READ LIMIT (DAR-BE-447 (8), Aditi 2026-12-09). Without read_all_orders, Shopify answers nodes(ids:) with
     * null for an order created more than 60 days ago, while its return and refund events stay discoverable. The order
     * is read through one of those events instead: nodes(ids: [event]) { ... on BasicEvent { subject { <the same Order
     * selection> } } }, and judged exactly like any order (its lists read whole, then toRecords). Live on gorjana
     * 2026-12-09: order 6872256348291 (created 2026-06-14) came back whole that way while nodes(ids:) gave null, and
     * for a readable order the two answers were byte-identical. This replaced DAR-BE-085's rebuild of a RETURN row
     * from return_created (keyed by the event, paired by order + line) and DAR-BE-179's status from lifecycle
     * events, and it checks the refunds those left unchecked. An order its event does not answer fails the read.
     */
    static final String UNREADABLE_ORDER_COUNT_KEY = "unreadableOrderCount"
    /** Comma-joined Shopify order line ids a refund touched, for order + line pairing (DAR-BE-086). */
    static final String LINE_IDS_FIELD = "lineIds"

    /** Mirrors CompareDatasetSupport.applyIdNormalizer's SHOPIFY_GID_TAIL so both sides agree. */
    static String bareId(Object rawId) {
        String value = normalize(rawId)
        if (!value) return null
        Matcher gidMatcher = GID_TAIL.matcher(value)
        if (gidMatcher.find()) return gidMatcher.group(1)
        Matcher digitsMatcher = TRAILING_DIGITS.matcher(value)
        if (digitsMatcher.find()) return digitsMatcher.group(1)
        return value
    }

    static Map<String, Object> extractReturnRefs(Map authConfig, Object windowStart, Object windowEnd,
                                                 Map options = [:], Closure executor = null) {
        List<String> errors = []
        List<String> warnings = []
        List<Map<String, Object>> records = []

        Closure exec = executor ?: { Map cfg, String queryDocument, Map variables, Map opts ->
            ShopifyGraphqlTransport.execute(cfg, queryDocument, variables, opts)
        }

        // DAR-BE-318: no source filters are read or applied here. Every event is written and Spark Keep (darpan core) sets aside
        // what a run's rules reject; this service declares no sourceFilters, so the Keep gate places the side in Spark. The two
        // built-in drops below (CLOSED-unrefunded suppression, the lookback-widened window floor) stay in the extractor.
        // Mutable accumulator threaded into toRecords the same way `warnings` already is, so the
        // per-order projection can report what it dropped without changing its return type.
        Map<String, Integer> suppressionCounters = [:]

        // Counts orders actually processed (one increment per edge, regardless of how many event
        // records — zero, one, or several — that order goes on to produce). records.size() can no
        // longer stand in for this since this class's per-order shape was reshaped (2026-08-17
        // grain-alignment plan): a record is now per-EVENT (one refund OR one return), so an order
        // with two refunds and one return contributes three records to a single ordersProcessed++.
        int ordersProcessed = 0

        // ONE page-size map, used by BOTH the validation build and the by-id fetch. buildQuery does
        // not echo connectionPageSizes back, so reading them off its result would silently fall back
        // to catalog defaults and drop a caller's connectionPageSize — which is exactly what the
        // saturation heuristic in toRecords is graded against.
        int connectionPageSize = normalizeInt(options?.connectionPageSize, DEFAULT_CONNECTION_PAGE_SIZE)
        Map<String, Object> requestedConnectionPageSizes = [
                refundsFirst             : connectionPageSize,
                returnsFirst             : connectionPageSize,
                refundLineItemsFirst     : connectionPageSize,
                fulfillmentsFirst        : connectionPageSize,
                fulfillmentLineItemsFirst: connectionPageSize,
        ] as Map<String, Object>

        Map<String, Object> built
        try {
            built = ShopifyGraphqlQueryBuilder.buildQuery([
                    sourceDefinitionId  : ShopifySourceCatalog.SHOPIFY_ORDER_RETURN_REFS,
                    operationName       : "DarpanShopifyReturnRefsByDateWindow",
                    // Only a LOWER bound is ever sent to Shopify — see the class doc. updatedAtFrom
                    // both validates windowStart (buildQuery throws a clear error for garbage input)
                    // and drives resolveSortKey to UPDATED_AT via that filter's own definition.
                    filters             : [updatedAtFrom: normalize(windowStart)],
                    pageSize            : options?.pageSize,
                    // All five nested connections take the SAME operator knob. The two added for
                    // cancelled-item detection must be tunable alongside the others: leaving them on
                    // the catalog default would make a caller that lowered connectionPageSize think it
                    // had bounded the request when the fulfillment legs were still asking for 50.
                    connectionPageSizes : requestedConnectionPageSizes,
            ])
        } catch (Exception e) {
            return [records: [], recordCount: 0, dataAvailable: false, requestMetadata: [:],
                    warnings: warnings, errors: [normalize(e.message) ?: "Shopify return-refs query could not be built."]]
        }

        // built.filters.updatedAtFrom is the CANONICAL Instant.toString() form buildQuery's own
        // multi-format datetime normalizer produced — reuse it (rather than re-deriving from the
        // raw windowStart) so the search text sent to Shopify and the client-side window floor
        // below agree on the exact same instant.
        String windowStartIso = normalize(((Map) built.filters)?.get("updatedAtFrom"))
        Long windowStartMillis = parseIsoMillis(windowStartIso)
        Long windowEndMillis = parseIsoMillis(windowEnd)
        if (windowStartMillis == null || windowEndMillis == null) {
            return [records: [], recordCount: 0, dataAvailable: false, requestMetadata: [:],
                    warnings: warnings,
                    errors: ["Shopify return-refs windowEnd must be an ISO-8601 date-time."]]
        }

        // Important #3: widen the fetch/emit floor by lookbackHours (default DEFAULT_LOOKBACK_HOURS)
        // BEFORE windowStart — see the class doc's LOOKBACK section. This floor drives both the
        // Shopify search net below and the client-side inWindow() filter in toRecords(); windowStart
        // itself (unwidened) plays no further role in this class — the reporting-window gate lives
        // downstream, in the OMS-side consumer, keyed off its own caller's plain windowStart.
        int lookbackHours = normalizeInt(options?.lookbackHours, DEFAULT_LOOKBACK_HOURS)
        long netFloorMillis = windowStartMillis - (lookbackHours * 3600_000L)
        String netFloorIso = Instant.ofEpochMilli(netFloorMillis).toString()

        // ORDER DISCOVERY (DAR-BE-037). What stood here was a Shopify-side NET —
        // orders(query: "updated_at:>='<floor>' AND ((-return_status:no_return) OR
        // (financial_status:refunded) OR (financial_status:partially_refunded))") — live-probed
        // against gorjana prod at 33.4% coverage of the OMS return population. It is retired.
        //
        // The cause is a schema limit, not a mistuned predicate: orders(query:) offers NO filter keyed
        // on when a return or refund was CREATED (only order-level created_at/updated_at plus outcome
        // filters), so an order net cannot express "returns created in my window", and creating a
        // Return does not reliably bump its order's updated_at. Measured on the captured 2026-08-18
        // run: 449 of the 601 false "missing in Shopify" rows carried ids INSIDE the RETURN id range
        // the extract itself fetched, while it emitted only 98 RETURN rows.
        //
        // The top-level events connection IS dated by the event, so discovery resolves order ids from
        // return-dated events (96.7% coverage on the same window) and those orders are fetched by id.
        if (netFloorMillis < System.currentTimeMillis() - EVENT_RETENTION_MILLIS) {
            warnings.add(("Window starts beyond Shopify's " + EVENT_RETENTION_DAYS + "-day event retention; " +
                    "orders whose return events have aged out cannot be discovered and may be missing.").toString())
        }

        // Same Order selection as the retired net, rendered from the SAME catalog, so the record shape
        // downstream is identical whichever way an order arrived.
        Map<String, Object> byId
        try {
            byId = ShopifyGraphqlQueryBuilder.buildNodesQuery([
                    sourceDefinitionId : ShopifySourceCatalog.SHOPIFY_ORDER_RETURN_REFS,
                    connectionPageSizes: requestedConnectionPageSizes,
            ])
        } catch (Exception e) {
            return [records: [], recordCount: 0, dataAvailable: false, requestMetadata: [:],
                    warnings: warnings,
                    errors  : [normalize(e.message) ?: "Shopify return-refs by-id query could not be built."]]
        }
        String byIdDocument = byId.queryDocument as String
        Map<String, Object> byIdVariables = (Map<String, Object>) byId.variables
        // Read the CLAMPED per-connection page sizes back off the BUILT query rather than off raw
        // options: the builder clamps refundsFirst/returnsFirst to the catalog's connectionMaxPageSize
        // (100). An unclamped options.connectionPageSize (e.g. 200) would make readWhole refill a list
        // only at >=200 while Shopify itself stops at 100 — the refill would switch off exactly when it is needed.
        int refundsFirstEffective = normalizeInt(byIdVariables.get("refundsFirst"), DEFAULT_CONNECTION_PAGE_SIZE)
        int returnsFirstEffective = normalizeInt(byIdVariables.get("returnsFirst"), DEFAULT_CONNECTION_PAGE_SIZE)
        Map<String, Integer> lineFirsts = [
                refundLineItems     : normalizeInt(byIdVariables.get("refundLineItemsFirst"), DEFAULT_CONNECTION_PAGE_SIZE),
                fulfillments        : normalizeInt(byIdVariables.get("fulfillmentsFirst"), DEFAULT_CONNECTION_PAGE_SIZE),
                fulfillmentLineItems: normalizeInt(byIdVariables.get("fulfillmentLineItemsFirst"), DEFAULT_CONNECTION_PAGE_SIZE),
        ]

        // One order, judged: its lists read whole (DAR-BE-447 (5)), then its records. False when it could not be read whole.
        List<Map<String, Object>> judged = []
        Closure<Boolean> judge = { Map node ->
            judged = []
            if (errors) return false
            String unread = readWhole(exec, authConfig, options, node, refundsFirstEffective, returnsFirstEffective, lineFirsts)
            if (unread) {
                errors.add(unread)
                return false
            }
            ordersProcessed++
            judged = toRecords(node, netFloorMillis, windowEndMillis, warnings, suppressionCounters)
            return true
        }

        String windowEndIso = Instant.ofEpochMilli(windowEndMillis).toString()
        Map<String, Object> discovery = discoverOrderIds(authConfig, netFloorIso, windowEndIso, exec, options, warnings)
        if (discovery.get("ok") != true) {
            errors.addAll(((List) (discovery.get("errors") ?: ["Shopify return-event discovery failed."]))
                    .collect { normalize(it) }.findAll { it })
        }
        List<String> discoveredOrderIds = (List<String>) (discovery.get("orderIds") ?: [])
        Map<String, String> eventIdByOrderId = (Map<String, String>) (discovery.get("eventIdByOrderId") ?: [:])
        List<String> unreadableOrderIds = []

        if (!errors) {
            discoveredOrderIds.collate(MAX_IDS_PER_NODES_CALL).each { List<String> idChunk ->
                if (errors) return
                Map<String, Object> variables = new LinkedHashMap<>(byIdVariables)
                variables.put("ids", idChunk.collect { ("gid://shopify/Order/" + it).toString() })
                List rawNodes = fetchNodes(authConfig, byIdDocument, variables, exec, options, errors,
                        "Shopify return-refs by-id fetch failed.", "Shopify return-refs response had no nodes list.")
                if (rawNodes == null) return
                rawNodes.eachWithIndex { Object rawNode, int index ->
                    // nodes(ids:) answers null for an order past Shopify's 60-day read limit (no read_all_orders):
                    // it is read through its event below (PAST THE READ LIMIT).
                    if (!(rawNode instanceof Map)) {
                        if (index < idChunk.size()) unreadableOrderIds.add(idChunk[index])
                        return
                    }
                    if (judge((Map) rawNode)) records.addAll(judged)
                }
            }
        }

        if (!errors && unreadableOrderIds) {
            Map<String, Object> viaEvents = ShopifyGraphqlQueryBuilder.buildNodesQuery([
                    sourceDefinitionId : ShopifySourceCatalog.SHOPIFY_ORDER_RETURN_REFS,
                    connectionPageSizes: requestedConnectionPageSizes,
                    viaEventSubject    : true,
            ])
            readThroughEvents(authConfig, (String) viaEvents.queryDocument, (Map<String, Object>) viaEvents.variables,
                    unreadableOrderIds, eventIdByOrderId, exec, options, errors).each { Map node ->
                if (judge(node)) records.addAll(judged)
            }
        }

        if (errors) {
            return [records: [], recordCount: 0, dataAvailable: false, requestMetadata: [:],
                    warnings: warnings, errors: errors]
        }

        Map<String, Object> metadataFilters = [
                serverReportedOrderCount: ordersProcessed,
                eventRecordCount        : records.size(),
                // ALWAYS present, zero included — same contract as configuredExclusions' zero-count
                // entries below. An absent key would read as "this build predates the rule", which is
                // the exact ambiguity that made the withdrawn IN_PROGRESS pill undiagnosable.
                (CLOSED_UNREFUNDED_SUPPRESSED_KEY):
                        normalizeInt(suppressionCounters.get(CLOSED_UNREFUNDED_SUPPRESSED_KEY), 0),
                (REFUNDED_RETURNS_KEY)            : normalizeInt(suppressionCounters.get(REFUNDED_RETURNS_KEY), 0),
                // ALWAYS present, zero included, for the same reason: orders read through their event (PAST THE READ LIMIT).
                (UNREADABLE_ORDER_COUNT_KEY): unreadableOrderIds.size(),
        ] as Map<String, Object>
        return [
                records        : records,
                recordCount    : records.size(),
                dataAvailable  : !records.isEmpty(),
                requestMetadata: [filters: metadataFilters],
                warnings       : warnings,
                errors         : [],
        ]
    }

    /**
     * Builds this order's EVENT records — one row per refund AND one row per return, each tagged
     * with its own refundOrReturnType (DAR-BE-018; 2026-08-17 returns-refund-grain-alignment plan,
     * Task 1, REVISION 2026-08-18). Each emitted record is a flat scalar map:
     *   { refundOrReturnId, refundOrReturnType: ID_TYPE_REFUND | ID_TYPE_RETURN, orderId, createdAt }
     * createdAt is that SPECIFIC event's own creation date (a refund row carries the refund's
     * createdAt; a return row carries the return's). refundOrReturnId/orderId are bareId-normalized
     * so both land in the same id space as the OMS side's externalId (see
     * CompareDatasetSupport.applyIdNormalizer's SHOPIFY_GID_TAIL).
     *
     * WHY ONE KEY, NO PRECEDENCE RULE (the reason for this revision): OMS
     * reconciliationReturns.externalId is *usually* a Shopify refund id, but the product owner
     * confirmed (2026-08-18) that for a small number of returns it holds the RETURN id instead —
     * exactly the ambiguity the now-retired-in-spirit ReturnPresenceVerificationSupport hedged on by
     * checking refund ids first and falling back to return ids (that class's forward pass, the other
     * repo's ReturnPresenceVerificationSupport.groovy:121-122). A Shopify side that only ever emitted
     * refunds had no equivalent fallback: an OMS row whose externalId happens to be a return id would
     * join against nothing, miss every refund on its order, and report missing-in-Shopify — a SILENT
     * FALSE POSITIVE, exactly the failure class this whole plan exists to remove. Emitting both
     * refunds and returns as same-shaped rows under one refundOrReturnId column removes the need for
     * any precedence rule entirely: whichever kind of id OMS actually put in externalId, the matching
     * Shopify event lands in the same refundOrReturnId column on this side and joins directly, with no
     * lookup order required.
     *
     * SHAPE HISTORY — read before "restoring" a removed field: this class has now been reshaped
     * TWICE. It originally emitted ONE RECORD PER ORDER carrying refundIds[]/returnIds[] plus
     * parallel refunds[]/returns[] {id, createdAt} lists (see git history). The 2026-08-17 plan's
     * Task 1 first reshaped that to ONE RECORD PER REFUND — {refundId, returnId, orderId, createdAt}
     * — to match OMS's per-return grain; this REVISION (2026-08-18) reshapes it again, to one record
     * per EVENT of either kind, once the per-refund shape's OMS-id assumption above turned out not to
     * hold universally. The very first, pre-list shape was itself a `refundsCreatedAt: {id:
     * isoCreatedAt}` MAP keyed by data-derived refund ids (Important #1, fix-wave-C): a plain
     * (schema-inferring) Spark JSON read (ReconciliationServices.ingestFile) turns a JSON object into
     * a fixed-field StructType, never a MapType, so that map's field count tracked the union of every
     * refund/return id across the whole file, and CompareDatasetSupport.buildJsonDataDf's
     * `struct(col("*"))` carried that unbounded width straight into the compare dataset. Every shape
     * since has kept a small, event-count-independent set of field NAMES; per-event rows keep that
     * property too — there are still no list-valued fields anywhere in the output.
     *
     * WHAT THIS REVISION REMOVES relative to the per-refund shape it supersedes:
     *   - refundId/returnId as two separate columns on one row. Refunds and returns are now separate
     *     ROWS instead of one row trying to carry both, so there is no longer a refund->return
     *     association to get right (or wrong) at all — see ASSOCIATION HISTORY below for why that
     *     entire problem is now moot, kept here because it documents real investigation and a real,
     *     reviewed rejection (fix round 1) that would otherwise look inexplicably absent.
     *   - the "no refund yet" narrowing and its warning. A return with no refund yet now emits its
     *     own RETURN row directly, so nothing is dropped and there is nothing to warn about — this is
     *     also precisely how this revision closes the false-positive gap described above: a
     *     return-only OMS row now has a genuine Shopify row to match against even before any refund
     *     for it exists.
     *
     * ASSOCIATION HISTORY (kept for context; no longer load-bearing since refunds and returns are
     * independent rows here): earlier revisions of this class tried to attach a returnId to each
     * refund record. Investigation found the GraphQL selection this class actually queries
     * (ShopifySourceCatalog's SHOPIFY_ORDER_RETURN_REFS fields: refunds.id, refunds.createdAt,
     * returns.nodes.id, returns.nodes.status, returns.nodes.createdAt — confirmed against both the
     * field list and the live-captured fixture,
     * src/test/resources/fixtures/shopify-order-return-refs-response.json) carries no field on either
     * side that names the other. Shopify's Admin GraphQL schema does publish a direct link —
     * Refund.return (a nullable back-reference to the Return object; see shopify.dev's Refund object
     * reference) — but it has never been live-probed against this component (an invalid field would
     * fail the WHOLE query at GraphQL validation time, not just degrade one column) and was
     * deliberately not selected speculatively. A fallback order-level pairing heuristic (pair a
     * refund with its order's one in-window return) was implemented and then rejected on review (fix
     * round 1, 2026-08-18): an order can legitimately carry a real return alongside an unrelated
     * refund — goodwill, shipping, a price adjustment — so the heuristic produced a confidently WRONG
     * returnId rather than an honest null. This revision makes the whole question moot: refunds and
     * returns are independent rows here and this class never associates one with the other. If a
     * future need arises to correlate a refund row with the return it actually belongs to (analytics,
     * not reconciliation), Refund.return remains the answer — still requiring a live probe first.
     *
     * REFUNDED-RETURN NARROWING — IMPLEMENTED via Return.refunds (2026-08-18): a refunded return is
     * represented by its REFUND row ALONE; the return itself does NOT also get a RETURN row. Without
     * this, a refunded return produced TWO rows (its refund and the return), and the OMS-side
     * CONTRACT (OmsReturnsSourceSupport: one row per physical OMS return record;
     * ReturnPresenceVerificationSupport's own doc: exactly one externalId per row, stamped with the
     * refund id once one exists, "never backfilled" back to the return id — "a refunded Shopify
     * Return is never separately expected; its event is its refund", verbatim) means a refunded
     * return gets exactly ONE OMS counterpart, keyed by the refund id — so the extra RETURN row was a
     * PERMANENT, STRUCTURAL phantom missing-in-OMS on every run, not a transient timing gap. No live
     * OMS `reconciliationReturns` payload has ever been captured, so the OMS side of this remains
     * contract-inferred, not live-verified — but the contract is unambiguous on this specific point,
     * and removing a guaranteed false positive on the common case (a return WILL usually get
     * refunded) was worth acting on without it.
     *
     * WHAT DECIDES "HAS THIS RETURN BEEN REFUNDED" — `status` INVESTIGATED AND REJECTED, evidence
     * preserved: the only per-return field this class's query used to select was
     * `returns.nodes.status`, a Shopify ReturnStatus value (REQUESTED, OPEN, CLOSED, DECLINED,
     * CANCELED — shopify.dev's ReturnStatus enum reference). It does NOT work as a refunded/unrefunded
     * discriminator, on direct evidence, not a guess: Shopify's OWN `returnClose` mutation doc states
     * CLOSED is reached "either when a refund has been made and items restocked, OR SIMPLY WHEN IT
     * HAS BEEN MARKED AS RETURNED IN THE SYSTEM" (shopify.dev) — a return can be CLOSED with ZERO
     * refunds (e.g. resolved by exchange). Treating CLOSED as "has a refund" would have silently
     * dropped the RETURN row for exactly that case, leaving it with NO row on the Shopify side at all
     * — reproducing the ORIGINAL bug this whole revision exists to fix. Symmetrically, nothing in the
     * schema prevents a refund existing while a return stays OPEN (Shopify supports partial refunds
     * mid-return), so treating OPEN as "not yet refunded" would have emitted a spurious RETURN row
     * alongside an already-matched refund's row — reproducing the phantom missing-in-OMS bug this
     * narrowing exists to remove. `status` encodes the return's own WORKFLOW STAGE, not whether any
     * refund transaction exists against it — a different question the field was never designed to
     * answer, and both of the failure directions above are live risks from it, not rare corners.
     *
     * SCOPE OF THAT REJECTION, because it is now adjacent to a rule that DOES read status (2026-09-01,
     * DAR-BE-027 — see CLOSED-UNREFUNDED SUPPRESSION below): everything above stands, unamended.
     * status is not, and never becomes, the refunded/unrefunded discriminator; Return.refunds is.
     * The new rule reads status to answer a THIRD question — has this return finished — and reaches
     * the opposite conclusion from the very same Shopify fact quoted above. Because CLOSED does not
     * imply a refund, a CLOSED return whose refunds connection is empty is one that finished without
     * ever producing the refund OMS keys a return on. The 2026-08-18 text feared exactly that row
     * being dropped; what changed is not the Shopify side but the OMS side, which is documented where
     * the new rule is, not here.
     *
     * THE AUTHORITATIVE DISCRIMINATOR — `Return.refunds` (ShopifySourceCatalog's
     * SHOPIFY_ORDER_RETURN_REFS fields, `returns.refunds` fieldPath / `returns.nodes.refunds.nodes.id`
     * selectionPath — corrected same-day, 2026-08-18, after a live run hit Shopify's GraphQL validator
     * rejecting the original "returns.nodes.refunds.id" with "Field 'id' doesn't exist on type
     * 'RefundConnection'"; see ShopifySourceCatalog's own field-level comment for the full story):
     * a RefundConnection — "the refunds associated with the return" — confirmed
     * present (non-null, no required args) on every DATED API version this catalog supports (2025-07,
     * 2025-10, 2026-01, 2026-04; checked directly against shopify.dev's schema reference for each
     * version, not assumed; 2026-07 and 2026-10, added by DAR-BE-456, on their release notes: no removals) — unlike the earlier Refund.return candidate, this removes the exact
     * document-validation risk (an invalid field failing the WHOLE query) that justified refusing to
     * select a field speculatively before. A return whose `refunds` connection comes back EMPTY has
     * no refund and gets its own RETURN row; a return with ANY refund is skipped — its refund's own
     * row (sourced independently from the order-level `refunds` list, not from this nested
     * connection) already carries the match. See collectEvents/toRecords below for exactly how this
     * is read; only emptiness is ever consulted, never the nested refund ids or their count.
     *
     * CLOSED-UNREFUNDED SUPPRESSION (2026-09-01, DAR-BE-027) — the second half of the same idea, and
     * a DELIBERATE REVERSAL of what the section above feared. The narrowing removes a return that HAS
     * a refund; this removes a return that finished and never got one.
     *
     * OMS books a return keyed on the REFUND. A Shopify Return carrying no refund therefore has no OMS
     * counterpart and never had one — there is nothing for it to be missing from, so reporting it
     * missing-in-OMS is a PERMANENT STRUCTURAL false positive on every run, in the same class as the
     * phantom row the narrowing above removed. Restricting it to CLOSED is what keeps it safe: an OPEN
     * or REQUESTED return may still produce its refund later, so it stays reported.
     *
     * ORIGINATING EVIDENCE, live: RAILS return 35442393257 on order 7245977551017 (createdAt
     * 2026-08-31T16:30:15Z, orderReturnStatus RETURNED), reported not-reconciled on a real run. The
     * app that store uses creates the Shopify Return and its refund as SEPARATE, UNLINKED objects, so
     * Return.refunds comes back empty and the narrowing above cannot see the refund that in fact
     * exists. NOT a RAILS peculiarity, and that matters for blast radius: the live-captured gorjana
     * fixture in this component (#GORTEST27950, Admin API 2026-01, 2026-08-13) carries a CLOSED return
     * with no refund too — its test is now this rule's regression case.
     *
     * WHY IT IS NOT A CONFIGURABLE RULE, decided by Aditi 2026-09-01: it is hardcoded for every tenant.
     * A tenant-level exclusion would have to read the return's status off the RECORD, which means
     * re-emitting the per-return status key DAR-BE-026 withdrew hours earlier — a keepFieldsBase edit,
     * a new SourceSystemConnectorField, upgrade-data, a release and a forced RETIRED_FIELDS sweep per
     * environment, to make optional a row that is wrong on every store. As an internal discriminator
     * it costs one GraphQL selection and no record-shape change at all.
     *
     * SCOPED TO CLOSED ONLY, also deliberate. DECLINED and CANCELED returns arguably never sync either,
     * by the same argument — but that is inference and no such row has been observed, so they stay
     * REPORTED. A false positive an operator can see is a bug report; one a rule quietly ate is not.
     *
     * ACCEPTED TRADE: this also drops a closed return resolved by EXCHANGE rather than refund, on
     * every store. Exchange reconciliation covers those separately, which is why this reads as correct
     * rather than merely tolerable — but if a store's returns count falls after this deploys, check it
     * against this rule first, using requestMetadata.filters.closedUnrefundedReturnsSuppressed, which
     * is always present and reports zero rather than going absent.
     *
     * ORDER OF THE TWO CHECKS IS LOAD-BEARING: hasRefund is tested FIRST, so a CLOSED return that does
     * have a refund is attributed to the 2026-08-18 narrowing and never inflates this rule's count.
     *
     * ACCEPTED COST NOW CLOSED: a refunded return previously produced two rows; it now produces
     * exactly one (its refund's). The remaining known limitation is narrower: this narrowing trusts
     * that `Return.refunds` accurately reflects refund state — reasonable given it is the schema's
     * own authoritative connection for exactly this relationship, but, like every other live-Shopify
     * claim in this class, not yet exercised against a real store's actual response for THIS specific
     * field (the shape assumptions elsewhere here — the refunds/returns asymmetry, the no_return trim
     * gap — were each probed live before being trusted; this one is schema-reference-verified only).
     *
     * KNOWN BREAKAGE (not this task's to fix): the other repo's ReturnPresenceVerificationSupport
     * reads the original refundIds/returnIds/refunds/returns fields (and would equally break against
     * the intermediate refundId/returnId shape) at multiple sites, and will fail against this shape
     * too until it is retired or rewritten — a separate, later task in the same plan. Do not "fix" it
     * from here without re-reading that class's own doc first (it has at least one behavior — a
     * per-order forward-match suppression — that is not a plain join and needs a deliberate call).
     */
    /**
     * Resolve the orders that had return/refund activity in [floorIso, windowEndIso) from the
     * top-level events connection — the only Shopify surface dated by the EVENT rather than by the
     * order. Returns [ok, orderIds, errors].
     *
     * <p>Ids come back de-duplicated and in first-seen order: one order commonly carries several
     * events in a window (a return created and its refund created), and it must be fetched once.</p>
     */
    private static Map<String, Object> discoverOrderIds(Map authConfig, String floorIso, String windowEndIso,
                                                        Closure exec, Map options, List<String> warnings) {
        return scanEvents(authConfig, ("subject_type:Order AND (" + DISCOVERY_ACTIONS + ") " +
                "AND created_at:>='" + floorIso + "' AND created_at:<'" + windowEndIso + "'").toString(), exec, options)
    }

    /** Pages events(query:) to the end: the orders, in first-seen order, and each order's first event id. */
    private static Map<String, Object> scanEvents(Map authConfig, String searchQuery, Closure exec, Map options) {
        Map<String, String> eventIdByOrderId = new LinkedHashMap<String, String>()
        String cursor = null
        int pageCount = 0
        while (true) {
            // DAR-OPS-029 S42a (OC126): a scan that cannot finish fails; a partial event list must never read as the
            // whole window.
            if (pageCount++ >= MAX_PAGE_COUNT) {
                return [ok: false, orderIds: [], errors: [("Shopify return events ran past " + MAX_PAGE_COUNT +
                        " pages without ending, so the window was not read in full. Read a shorter window.").toString()]]
            }
            Map<String, Object> variables = [first: EVENTS_PAGE_SIZE, after: cursor, query: searchQuery]
            Map response = (Map) exec(authConfig, EVENTS_DOCUMENT, variables, options ?: [:])
            if (response?.ok != true) {
                return [ok: false, orderIds: [],
                        errors: (response?.errors ?: ["Shopify return-event discovery request failed."])]
            }
            Map eventsConnection = (Map) walk(response, ["data", "events"])
            if (eventsConnection == null) {
                return [ok: false, orderIds: [],
                        errors: ["Shopify return-event discovery response had no events connection."]]
            }
            List nodes = (eventsConnection.get("nodes") instanceof List) ? (List) eventsConnection.get("nodes") : []
            nodes.each { Object rawNode ->
                if (!(rawNode instanceof Map)) return
                String subjectId = bareId(((Map) rawNode).get("subjectId"))
                if (!subjectId) return
                if (!eventIdByOrderId.containsKey(subjectId)) eventIdByOrderId.put(subjectId, bareId(((Map) rawNode).get("id")))
            }
            Map pageInfo = (Map) eventsConnection.get("pageInfo")
            if (pageInfo?.get("hasNextPage") != true) break
            cursor = normalize(pageInfo?.get("endCursor"))
            if (!cursor) {
                return [ok: false, orderIds: [], errors: [("Shopify reported another page of return events but gave no " +
                        "cursor after page " + pageCount + ", so the window was not read in full.").toString()]]
            }
        }
        return [ok: true, orderIds: new ArrayList<String>(eventIdByOrderId.keySet()), eventIdByOrderId: eventIdByOrderId, errors: []]
    }

    /**
     * PAST THE READ LIMIT: each order read through its first event's subject, in the order given. An order its event
     * does not answer, or answers with another order, fails the read: nothing is passed over unchecked.
     */
    private static List<Map> readThroughEvents(Map authConfig, String document, Map<String, Object> byIdVariables,
                                               List<String> orderIds, Map<String, String> eventIdByOrderId,
                                               Closure exec, Map options, List<String> errors) {
        List<Map> orders = []
        orderIds.collate(MAX_IDS_PER_NODES_CALL).each { List<String> chunk ->
            if (errors) return
            Map<String, Object> variables = new LinkedHashMap<>(byIdVariables)
            variables.put("ids", chunk.collect { ("gid://shopify/BasicEvent/" + eventIdByOrderId.get(it)).toString() })
            List rawNodes = fetchNodes(authConfig, document, variables, exec, options, errors,
                    "Shopify read of orders past the 60-day limit through their events failed.",
                    "Shopify's answer for orders past the 60-day limit had no nodes list.")
            if (rawNodes == null) return
            chunk.eachWithIndex { String orderId, int index ->
                Object rawNode = index < rawNodes.size() ? rawNodes[index] : null
                Object subject = rawNode instanceof Map ? ((Map) rawNode).get("subject") : null
                String answered = subject instanceof Map ? bareId(((Map) subject).get("legacyResourceId") ?: ((Map) subject).get("id")) : null
                if (answered == orderId) {
                    orders.add((Map) subject)
                    return
                }
                errors.add(("Order ${orderId} is past Shopify's 60-day read limit and its event ${eventIdByOrderId.get(orderId)} " +
                        (answered ? "answered with order ${answered}" : "gave no order") + ", so its returns were not checked.").toString())
            }
        }
        return orders
    }

    private static final String REFUND_SELECTION =
            "id createdAt refundLineItems(first: ${ShopifyNestedPages.PAGE_SIZE}) { pageInfo { hasNextPage endCursor } nodes { lineItem { id } } }"
    private static final String RETURN_SELECTION = "id createdAt status refunds(first: 1) { nodes { id } }"
    private static final String FULFILLMENT_SELECTION =
            "id fulfillmentLineItems(first: ${ShopifyNestedPages.PAGE_SIZE}) { pageInfo { hasNextPage endCursor } nodes { quantity lineItem { id } } }"

    /**
     * DAR-BE-447 (5), Aditi 2026-12-02: "nothing should be left unchecked EVER". An order's refunds, returns, refund lines,
     * fulfillments and fulfillment lines come one page inside the orders read; any that came back full is read whole for
     * that order by its node id, in place, before the order is judged. Why it could not be, or null. It used to warn "the
     * list may be truncated" and judge the first page (a missing refund read as a missing-in-Shopify difference; a missing
     * shipped line made a cancellation check decline).
     */
    protected static String readWhole(Closure exec, Map authConfig, Map options, Map node, int refundsFirst, int returnsFirst,
                                      Map<String, Integer> lineFirsts) {
        Map transport = options ?: [:]
        String orderGid = normalize(node.get("id"))
        String orderId = bareId(node.get("legacyResourceId") ?: node.get("id"))
        Closure<String> unread = { String what, Map answer ->
            "Shopify did not give the rest of order ${orderId}'s ${what}, so its returns were not checked: ${((List) (answer.errors ?: ['no answer'])).join('; ')}".toString()
        }

        Object refunds = node.get("refunds")
        if (refunds instanceof List && refundsFirst > 0 && ((List) refunds).size() >= refundsFirst) {
            Map whole = ShopifyNestedPages.wholeList(exec, authConfig, transport, orderGid, "Order", "refunds", REFUND_SELECTION)
            if (whole.ok != true) return unread("refunds", whole)
            if (whole.full) return "Order ${orderId} has ${ShopifyNestedPages.SHOPIFY_MOST} refunds or more, the most Shopify gives in one list, so its returns were not checked.".toString()
            node.put("refunds", whole.nodes)
        }
        int refundLinesFirst = normalizeInt(lineFirsts?.get("refundLineItems"), 0)
        for (Object refund : (node.get("refunds") instanceof List ? (List) node.get("refunds") : [])) {
            if (!(refund instanceof Map)) continue
            Object lines = ((Map) refund).get("refundLineItems")
            if (!ShopifyNestedPages.mayHaveMore(lines, refundLinesFirst)) continue
            Map whole = ShopifyNestedPages.whole(exec, authConfig, transport, lines, normalize(((Map) refund).get("id")), "Refund",
                    "refundLineItems", "lineItem { id }")
            if (whole.ok != true) return unread("refund lines", whole)
            ((Map) refund).put("refundLineItems", [nodes: whole.nodes])
        }

        Object returns = node.get("returns")
        if (ShopifyNestedPages.mayHaveMore(returns, returnsFirst)) {
            Map whole = ShopifyNestedPages.whole(exec, authConfig, transport, returns, orderGid, "Order", "returns", RETURN_SELECTION)
            if (whole.ok != true) return unread("returns", whole)
            node.put("returns", [nodes: whole.nodes])
        }

        Object fulfillments = node.get("fulfillments")
        List fulfillmentList = fulfillments instanceof List ? (List) fulfillments : ShopifyNestedPages.nodesOf(fulfillments)
        int fulfillmentsFirst = normalizeInt(lineFirsts?.get("fulfillments"), 0)
        int fulfillmentLinesFirst = normalizeInt(lineFirsts?.get("fulfillmentLineItems"), 0)
        boolean fulfillmentsFull = (fulfillmentsFirst > 0 && fulfillmentList.size() >= fulfillmentsFirst) ||
                fulfillmentList.any { it instanceof Map && ShopifyNestedPages.mayHaveMore(((Map) it).get("fulfillmentLineItems"), fulfillmentLinesFirst) }
        if (fulfillmentsFull) {
            // The read selects no fulfillment id, so the order's fulfillments are asked for again with theirs.
            Map whole = ShopifyNestedPages.wholeList(exec, authConfig, transport, orderGid, "Order", "fulfillments", FULFILLMENT_SELECTION)
            if (whole.ok != true) return unread("fulfillments", whole)
            if (whole.full) return "Order ${orderId} has ${ShopifyNestedPages.SHOPIFY_MOST} fulfillments or more, the most Shopify gives in one list, so its returns were not checked.".toString()
            for (Object fulfillment : (List) whole.nodes) {
                if (!(fulfillment instanceof Map)) continue
                Object lines = ((Map) fulfillment).get("fulfillmentLineItems")
                if (!ShopifyNestedPages.hasMore(lines)) continue
                Map wholeLines = ShopifyNestedPages.whole(exec, authConfig, transport, lines, normalize(((Map) fulfillment).get("id")),
                        "Fulfillment", "fulfillmentLineItems", "quantity lineItem { id }")
                if (wholeLines.ok != true) return unread("fulfillment lines", wholeLines)
                ((Map) fulfillment).put("fulfillmentLineItems", [nodes: wholeLines.nodes])
            }
            node.put("fulfillments", whole.nodes)
        }
        return null
    }

    /** node's lists are whole (readWhole) by the time it is judged here. */
    private static List<Map<String, Object>> toRecords(Map node, long floorMillis, long windowEndMillis,
                                                        List<String> warnings, Map<String, Integer> counters = [:]) {
        String orderId = bareId(node.get("legacyResourceId") ?: node.get("id"))
        // ORDER-LEVEL CANCELLATION (2026-08-20). Stamped onto EVERY event row, refund and return
        // alike, so the missing-in-OMS cancellation-refund suppression can read it off the diff row's
        // own embedded data instead of making a live OMS point lookup per candidate order.
        //
        // The key is ALWAYS written, null when the order is not cancelled — deliberately NOT omitted.
        // A consumer must be able to tell "this extract predates the field" (key absent) from "this
        // order is not cancelled" (key present, null): the former has to fall back to the OMS lookup
        // for a correct answer, the latter must not. Omitting the key on the common not-cancelled
        // path would collapse those two states into one and silently disable the fallback for every
        // stored artifact.
        String orderCancelledAt = normalize(node.get("cancelledAt"))
        // ORDER-LEVEL RETURN STATUS (2026-09-01, DAR-BE-026). Shopify's own Order.returnStatus, an
        // OrderReturnStatus (IN_PROGRESS, INSPECTION_COMPLETE, NO_RETURN, RETURN_FAILED,
        // RETURN_REQUESTED, RETURNED) aggregating the whole order for display. It is the ONLY status
        // this endpoint emits, and it lands on EVERY event row, refund and return alike.
        //
        // IT REPLACED A PER-RETURN FIELD THAT WAS WITHDRAWN. This endpoint briefly emitted
        // Return.status — as `returnStatus` (2026-08-27), then renamed to `returnWorkflowStatus` the
        // same day. Both are gone; do not reintroduce either. Two measured reasons, from a live probe
        // of gorjana prod on 2026-09-01:
        //
        // 1. Its values were unreachable for operators. Return.status spells the in-progress state
        //    OPEN, a word that appears on no surface an operator can see: Shopify admin renders
        //    "Return in progress", the order search spells it `return_status:in_progress`, and the
        //    rules board shows a pill's label and field path but never its description, while
        //    SourceSystemConnectorField has no allowed-values column at all. So excluding on
        //    IN_PROGRESS matched nothing and reported excludedCount 0 — indistinguishable from "the
        //    feature is not deployed". Order.returnStatus is the value they actually see.
        // 2. It could not reach REFUND rows. Return.status is meaningless on a refund, so no rule on
        //    it could ever touch one; 2 of 12 live in-progress orders emitted a refund row.
        //
        // CONSEQUENCE, ACCEPTED KNOWINGLY: because this is an order-wide aggregate, excluding
        // IN_PROGRESS drops an in-progress order's REFUND rows too, not just its return. If OMS holds
        // that refund it will now report missing-in-Shopify. That widening is the point of the field,
        // but it is a real trade — see the exclusion test for the worked case.
        //
        // Key ALWAYS written, null when Shopify reports nothing — same contract as orderCancelledAt
        // above, so a consumer can tell "extract predates the field" from "Shopify said nothing".
        String orderReturnStatus = normalize(node.get("returnStatus"))
        Set<String> fulfilledLineIds = readFulfilledLineIds(node)
        List<Map<String, Object>> refundEvents = collectEvents(node.get("refunds"))
        List<Map<String, Object>> returnEvents = collectEvents(node.get("returns"))

        List<Map<String, Object>> inWindowRefunds = inWindow(refundEvents, orderId, "refund", floorMillis, windowEndMillis, warnings)
        List<Map<String, Object>> inWindowReturns = inWindow(returnEvents, orderId, "return", floorMillis, windowEndMillis, warnings)

        List<Map<String, Object>> records = []
        inWindowRefunds.each { Map<String, Object> refund ->
            records.add([
                    refundOrReturnId       : refund.id,
                    refundOrReturnType     : ID_TYPE_REFUND,
                    orderId                : orderId,
                    createdAt              : refund.createdAt,
                    orderCancelledAt       : orderCancelledAt,
                    orderReturnStatus      : orderReturnStatus,
                    refundLineEverFulfilled: refundLineEverFulfilled(refund.raw, fulfilledLineIds),
                    // DAR-BE-086: the refunded lines, so a refund OMS keyed by no shared id (an AfterShip
                    // warranty return) can still be paired by order + line in the verify stage.
                    (LINE_IDS_FIELD)       : refundLineIds(refund.raw),
            ] as Map<String, Object>)
        }
        inWindowReturns.each { Map<String, Object> ret ->
            // Refunded-return narrowing (2026-08-18): a return with at least one refund (per
            // Return.refunds, read into hasRefund by collectEvents below) is represented by its
            // refund's own REFUND row alone — see the class doc's "REFUNDED-RETURN NARROWING" and
            // "AUTHORITATIVE DISCRIMINATOR" sections above. Only an unrefunded return gets a row here.
            if (ret.hasRefund == true) {
                counters.put(REFUNDED_RETURNS_KEY, normalizeInt(counters.get(REFUNDED_RETURNS_KEY), 0) + 1)
                return
            }
            // CLOSED-unrefunded suppression (2026-09-01, DAR-BE-027) — see the section of this
            // method's doc under that name. A finished return carrying no refund has no OMS
            // counterpart and never had one, so reporting it missing-in-OMS is a permanent false
            // positive. Any other status, and an absent/unreadable one, still emits.
            if (ret.status == RETURN_STATUS_CLOSED) {
                counters.put(CLOSED_UNREFUNDED_SUPPRESSED_KEY,
                        normalizeInt(counters.get(CLOSED_UNREFUNDED_SUPPRESSED_KEY), 0) + 1)
                return
            }
            records.add([
                    refundOrReturnId    : ret.id,
                    refundOrReturnType  : ID_TYPE_RETURN,
                    orderId             : orderId,
                    createdAt           : ret.createdAt,
                    orderCancelledAt    : orderCancelledAt,
                    orderReturnStatus   : orderReturnStatus,
            ] as Map<String, Object>)
        }
        return records
    }

    /**
     * Handles BOTH live shapes, which are asymmetric (probed 2026-08-13, API 2026-01):
     *   refunds -> a plain List of objects, no wrapper and NO pageInfo
     *   returns -> a ReturnConnection: {nodes: [...]} (or edges/node).
     *
     * An understated id set manufactures false missing-in-Shopify diffs, which is precisely what this
     * extractor exists to prevent, so both lists are read whole before this runs (readWhole,
     * DAR-BE-447; it used to warn when a list came back as full as asked and judge the first page).
     * Returns every event (id + own createdAt, plus hasRefund — see below), UNFILTERED by window; the
     * caller (toRecords) applies the window filter afterward via inWindow().
     *
     * hasRefund (2026-08-18 narrowing; connection-shape fix same day): true only when the raw node
     * carries at least one entry under its `refunds` key — i.e. only ever true for a RETURN node
     * selected via Return.refunds (refund nodes have no such key, so a refund event's hasRefund is
     * always false and is never read). `refunds` here is a REAL Shopify RefundConnection (the
     * corrected "returns.nodes.refunds.nodes.id" selectionPath — see ShopifySourceCatalog's field
     * comment and this class's own toRecords doc for why the FIRST version of that path was wrong and
     * how a live run caught it), so the parsed JSON carries it as `{nodes: [...]}`, never a bare List
     * — hasAtLeastOneRefund below reads `.nodes` accordingly. A bare List is still tolerated
     * defensively (mirroring this method's own nodes/edges tolerance for the outer connection just
     * above), but live traffic will never actually send one for this field. A MISSING `refunds` key
     * (null, not an empty list/connection) also computes false — deliberately treated the same as "no
     * refund", matching this class's established bias throughout (see inWindow's unparseable-
     * createdAt handling below): when evidence is absent rather than explicitly negative, default
     * toward EMITTING the row rather than silently suppressing it. Suppressing on missing evidence
     * risks reproducing the original false-missing-in-Shopify bug; emitting an extra row on missing
     * evidence is, at worst, a redundant row a downstream compare can resolve.
     */
    private static List<Map<String, Object>> collectEvents(Object rawConnection) {
        if (rawConnection == null) return []
        List rawNodes = rawConnection instanceof List ? (List) rawConnection : ShopifyNestedPages.nodesOf(rawConnection)
        return rawNodes.findAll { it instanceof Map }.collect { Map rawNode ->
            [
                    id       : bareId(rawNode.get("id")),
                    createdAt: normalize(rawNode.get("createdAt")),
                    hasRefund: hasAtLeastOneRefund(rawNode.get("refunds")),
                    // Return.status, read ONLY by toRecords' CLOSED-unrefunded suppression. Like raw
                    // and hasRefund it is never projected onto a record — DAR-BE-026 withdrew the
                    // per-return status from the record SHAPE and that withdrawal stands.
                    status   : normalize(rawNode.get("status")),
                    // Kept so the cancelled-item test can read this refund's own refundLineItems.
                    // Never emitted on a record -- projection happens in toRecords.
                    raw      : rawNode,
            ]
        }.findAll { Map event -> event.id } as List<Map<String, Object>>
    }


    /**
     * CANCELLED-ITEM DETECTION (2026-08-21). Line ids the order has EVER shipped, plus whether that
     * view might be incomplete.
     *
     * A refunded line that appears in no fulfillment was never shipped, and an item that never
     * shipped cannot have been returned — so such a refund is an item cancellation, which OMS books
     * as a cancellation rather than a return. That is a structural implication, not a correlation,
     * which is why this replaced the restockType proxy: measured over 25 unmatched and 8 matched
     * refunds, "never fulfilled" scored 22/25 and 0/8, while "no RETURN restock" scored 24/25 and
     * 1/8 — it would have suppressed a refund that really did have an OMS counterpart.
     *
     * Two fields that look right and are NOT: lineItem.unfulfilledQuantity is a CURRENT value and the
     * refund has already zeroed the line, so it reads 0 for returns and cancellations alike; and
     * order.displayFulfillmentStatus is FULFILLED on every one of these orders, because the OTHER
     * lines shipped. Only per-line fulfillment history separates them.
     *
     * A missed fulfillment page would make a shipped line look unshipped and wrongly suppress a real
     * difference, so the order's fulfillments are read whole first (readWhole, DAR-BE-447).
     */
    protected static Set<String> readFulfilledLineIds(Map node) {
        Set<String> lineIds = new HashSet<String>()
        Object rawFulfilments = node?.get("fulfillments")
        List fulfilments = (rawFulfilments instanceof List) ? (List) rawFulfilments : ShopifyNestedPages.nodesOf(rawFulfilments)
        fulfilments.each { Object rawFulfilment ->
            if (!(rawFulfilment instanceof Map)) return
            nodesOf((Map) ((Map) rawFulfilment).get("fulfillmentLineItems")).each { Object rawLine ->
                if (!(rawLine instanceof Map)) return
                String id = bareId(((Map) ((Map) rawLine).get("lineItem"))?.get("id"))
                if (id) lineIds.add(id)
            }
        }
        return lineIds
    }

    /**
     * TRUE when at least one line this refund touched was shipped, FALSE when none were (an item
     * cancellation), and NULL when it cannot be known — the refund lists no readable line. Null must never be collapsed into false: that is the difference
     * between "this was cancelled" and "we could not tell", and only the first may suppress.
     */
    protected static Boolean refundLineEverFulfilled(Object rawRefund, Set<String> fulfilledLineIds) {
        if (!(rawRefund instanceof Map)) return null
        List lines = nodesOf((Map) ((Map) rawRefund).get("refundLineItems"))
        if (lines.isEmpty()) return null
        List<String> ids = lines.collect { Object rawLine ->
            rawLine instanceof Map ? bareId(((Map) ((Map) rawLine).get("lineItem"))?.get("id")) : null
        }.findAll { it } as List<String>
        if (ids.isEmpty()) return null
        return ids.any { fulfilledLineIds.contains(it) }
    }

    /** Comma-joined, sorted line ids this refund touched; null when it lists none. */
    protected static String refundLineIds(Object rawRefund) {
        if (!(rawRefund instanceof Map)) return null
        List<String> ids = nodesOf((Map) ((Map) rawRefund).get("refundLineItems")).collect { Object rawLine ->
            rawLine instanceof Map ? bareId(((Map) ((Map) rawLine).get("lineItem"))?.get("id")) : null
        }.findAll { it }.unique().sort() as List<String>
        return ids ? ids.join(",") : null
    }

    /** nodes[] or edges[].node, the two connection shapes this file already tolerates elsewhere. */
    private static List nodesOf(Object rawConnection) {
        if (!(rawConnection instanceof Map)) return []
        Map connection = (Map) rawConnection
        if (connection.get("nodes") instanceof List) return (List) connection.get("nodes")
        if (connection.get("edges") instanceof List) {
            return ((List) connection.get("edges")).collect { ((Map) it)?.get("node") }.findAll { it != null }
        }
        return []
    }

    /**
     * True when a RETURN node's own `refunds` value carries at least one entry. Handles the REAL
     * shape Shopify sends for Return.refunds — a RefundConnection, parsed as `{nodes: [...]}` (or,
     * defensively, `{edges: [...]}`, mirroring collectEvents' own tolerance for the outer connection)
     * — and, defensively, a bare List, though live traffic never actually sends one for this
     * particular field (unlike the order-level Order.refunds, which genuinely is a plain list — see
     * the asymmetry documented on both fields in ShopifySourceCatalog). null, an absent key, an empty
     * list, or an empty connection all resolve to false: "no evidence of a refund", which is exactly
     * the state an unrefunded return's own row needs to still be emitted (see this method's only
     * caller and the REFUNDED-RETURN NARROWING section of the class doc above).
     */
    private static boolean hasAtLeastOneRefund(Object rawRefunds) {
        if (rawRefunds instanceof List) return !((List) rawRefunds).isEmpty()
        if (rawRefunds instanceof Map) {
            Map connection = (Map) rawRefunds
            if (connection.get("nodes") instanceof List) return !((List) connection.get("nodes")).isEmpty()
            if (connection.get("edges") instanceof List) return !((List) connection.get("edges")).isEmpty()
        }
        return false
    }

    /**
     * Keeps only events whose OWN createdAt falls inside the half-open [floorMillis, windowEndMillis)
     * range — the client-side filter the window-semantics fix requires; the Shopify search is only a
     * candidate net (see class doc). floorMillis is windowStart minus the Important #3 lookback, not
     * the plain reporting windowStart — see the class doc's LOOKBACK section. An event with a missing
     * or unparseable createdAt is KEPT rather than silently dropped (with a warning): dropping it
     * would manufacture exactly the false missing-in-Shopify diff this extractor exists to prevent,
     * while an over-inclusive candidate is, at worst, resolved as a forward match downstream.
     */
    private static List<Map<String, Object>> inWindow(List<Map<String, Object>> events, String orderId, String label,
                                                       long floorMillis, long windowEndMillis,
                                                       List<String> warnings) {
        return events.findAll { Map event ->
            Long createdAtMillis = parseIsoMillis(event.createdAt as String)
            if (createdAtMillis == null) {
                warnings.add("Order ${orderId} ${label} ${event.id} has no parseable createdAt; keeping it rather than silently excluding it from the window.".toString())
                return true
            }
            return createdAtMillis >= floorMillis && createdAtMillis < windowEndMillis
        }
    }

    /** One nodes(ids:) call: its nodes list, or null with the reason added to errors (Shopify's own words when it gave any). */
    private static List fetchNodes(Map authConfig, String document, Map variables, Closure exec, Map options,
                                   List<String> errors, String failedMessage, String noNodesMessage) {
        Map response = (Map) exec(authConfig, document, variables, options ?: [:])
        if (response?.ok != true) {
            errors.addAll(((List) (response?.errors ?: [failedMessage])).collect { normalize(it) }.findAll { it })
            return null
        }
        Object rawNodes = walk(response, ["data", "nodes"])
        if (!(rawNodes instanceof List)) {
            errors.add(noNodesMessage)
            return null
        }
        return (List) rawNodes
    }

    private static Long parseIsoMillis(Object rawValue) {
        String text = normalize(rawValue)
        if (!text) return null
        try {
            return Instant.parse(text).toEpochMilli()
        } catch (Exception ignored) {
            return null
        }
    }

    private static Object walk(Object root, List<String> path) {
        Object current = root
        for (String segment : path) {
            if (!(current instanceof Map)) return null
            current = ((Map) current).get(segment)
        }
        return current
    }
}
