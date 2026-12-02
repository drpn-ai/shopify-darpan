package shopify.reconciliation.automation

import darpan.reconciliation.conclusion.ExcludedRecordsSidecar
import darpan.reconciliation.source.KeepRules
import darpan.reconciliation.source.SourceFilterSupport
import groovy.json.JsonSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertNotNull
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * Per-EVENT extraction for returns reconciliation (DAR-BE-018; 2026-08-17 grain-alignment plan,
 * Task 1, REVISION 2026-08-18). One record per EVENT — a refund OR a return — each windowed on
 * that event's OWN createdAt: {refundOrReturnId, refundOrReturnType: "REFUND"|"RETURN", orderId, createdAt}.
 *
 * This shape replaced an intermediate one-record-per-REFUND shape (with a nullable returnId) once
 * the product owner confirmed OMS `externalId` is usually a Shopify refund id but sometimes a
 * return id instead — a refund-only Shopify side had no fallback for that minority and would
 * silently report those OMS rows missing-in-Shopify. Emitting both refunds and returns as their
 * own same-shaped rows removes the need for any precedence rule: refundOrReturnId is the single join key,
 * whichever kind of id it is. See ShopifyReturnRefsSupport.toRecords for the full history.
 *
 * REFUNDED-RETURN NARROWING (2026-08-18): a refunded return is represented by its REFUND row alone
 * — the return itself does not also get a RETURN row, since OMS gets exactly one counterpart for it
 * (keyed by the refund id). The discriminator is Return.refunds (does this return have at least one
 * refund), NOT returns.nodes.status — status was investigated and rejected first (Shopify's own
 * returnClose mutation doc confirms a return can reach CLOSED with zero refunds, and nothing
 * prevents a refund existing while a return stays OPEN). See ShopifyReturnRefsSupport.toRecords for
 * the full evidence.
 *
 * CLOSED-UNREFUNDED SUPPRESSION (2026-09-01, DAR-BE-027): the mirror of the narrowing above — a
 * return that FINISHED and never got a refund is dropped too. OMS books a return keyed on the refund,
 * so an unrefunded one has no counterpart and never had one. That is why the paragraph above is not
 * contradicted by it: status still does not decide "is this refunded" (Return.refunds does), it
 * decides "is this finished", and the two rules answer different questions. Only CLOSED qualifies —
 * OPEN, REQUESTED, DECLINED and CANCELED all still emit, each pinned by its own test below.
 *
 * Cursor path, not bulk: refunds and returns are connections, and buildBulkQuery rejects those.
 */
class ShopifyReturnRefsSupportTests {

    /**
     * DAR-BE-037. The extract no longer discovers orders through orders(query:) — that net was
     * live-probed at 33.4% coverage — but through return-dated events, then nodes(ids:) for the
     * orders those events name. These tests are overwhelmingly about how an Order NODE projects into
     * records, not about discovery, so rather than restate every fixture this adapter answers the new
     * two-call protocol from the old orders-shaped response: the events leg synthesises one
     * return_created event per order in the fixture, and the fetch leg hands back those same nodes.
     *
     * Discovery itself is covered directly by the tests that assert on the events query and paging.
     */
    private static Map adapt(String doc, Map ordersResponse) {
        List edges = (List) ((Map) ((Map) ordersResponse.data)?.orders)?.edges ?: []
        List nodes = edges.collect { ((Map) it).node }.findAll { it != null }
        if (doc?.contains("events(")) {
            return [ok: true, data: [events: [
                    nodes   : nodes.withIndex().collect { Object n, int i ->
                        [action: "return_created", subjectType: "Order",
                         subjectId: (((Map) n).id ?: "gid://shopify/Order/${900000 + i}").toString()]
                    },
                    pageInfo: [hasNextPage: false, endCursor: null],
            ]]]
        }
        return [ok: true, data: [nodes: nodes]]
    }

    @Test
    void stripsGidPrefixesFromBothRefundAndReturnIds() {
        assertEquals("1234567890", ShopifyReturnRefsSupport.bareId("gid://shopify/Refund/1234567890"))
        assertEquals("9876543210", ShopifyReturnRefsSupport.bareId("gid://shopify/Return/9876543210"))
        assertEquals("7025799037059", ShopifyReturnRefsSupport.bareId("7025799037059"))
    }

    @Test
    void anOrderWithTwoRefundsAndOneReturnProducesThreeRecordsTwoRefundOneReturn() {
        // The defining case for the per-event shape: every refund AND every return on the order
        // gets its own row. refundOrReturnType and refundOrReturnId (that specific event's own id) must be correct on
        // each, and createdAt must be that event's own date, not the order's or any other event's.
        // The return's own `refunds` is explicitly empty — it is UNREFUNDED, distinct from either of
        // the two order-level refunds (201, 202), so the narrowing does not suppress its row.
        // Status is OPEN and that is now load-bearing rather than arbitrary: it was CLOSED until
        // 2026-09-01, chosen when status meant nothing here, and DAR-BE-027 gave it meaning. This
        // test is about the per-event GRAIN, so its return must be one that survives both narrowings.
        Map node = [
                id              : "gid://shopify/Order/2020",
                legacyResourceId: "2020",
                name            : "#2020",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [
                        [id: "gid://shopify/Refund/201", createdAt: "2026-05-01T09:00:00Z"],
                        [id: "gid://shopify/Refund/202", createdAt: "2026-05-01T10:00:00Z"],
                ],
                returns         : [nodes: [[id: "gid://shopify/Return/301", status: "OPEN", createdAt: "2026-05-01T09:05:00Z", refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(3, result.recordCount)
        List records = (List) result.records
        Map refund201 = (Map) records.find { ((Map) it).refundOrReturnId == "201" }
        Map refund202 = (Map) records.find { ((Map) it).refundOrReturnId == "202" }
        Map return301 = (Map) records.find { ((Map) it).refundOrReturnId == "301" }
        assertTrue(refund201 != null && refund202 != null && return301 != null,
                "two REFUND records and one RETURN record are expected: ${records}")

        assertEquals("REFUND", refund201.refundOrReturnType)
        assertEquals("2026-05-01T09:00:00Z", refund201.createdAt)
        assertEquals("2020", refund201.orderId)

        assertEquals("REFUND", refund202.refundOrReturnType)
        assertEquals("2026-05-01T10:00:00Z", refund202.createdAt)

        assertEquals("RETURN", return301.refundOrReturnType)
        assertEquals("2026-05-01T09:05:00Z", return301.createdAt)
        assertEquals("2020", return301.orderId)

        // No record ever carries a refundId or returnId field any more — refundOrReturnId/refundOrReturnType replace
        // both entirely.
        records.each { Object raw ->
            Map record = (Map) raw
            assertFalse(record.containsKey("refundId"), "refundId must not appear on any record: ${record}")
            assertFalse(record.containsKey("returnId"), "returnId must not appear on any record: ${record}")
        }
    }

    @Test
    void anOldOrderWithARecentRefundIsEmitted() {
        // The real-world common case: the order can be months old, but a refund minted THIS window
        // must still be picked up. Windowing is on the refund's own createdAt, never the order's.
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("888",
                            ["gid://shopify/Refund/81"], [],
                            "2025-01-01T00:00:00Z",   // order createdAt: months before the window
                            "2026-05-01T12:00:00Z",   // refund createdAt: INSIDE the window
                            "2026-05-01T10:30:00Z")]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount)
        Map record = (Map) ((List) result.records)[0]
        assertEquals("81", record.refundOrReturnId)
        assertEquals("REFUND", record.refundOrReturnType)
        assertEquals("2026-05-01T12:00:00Z", record.createdAt)
    }

    @Test
    void aRecentOrderWithAnOutOfWindowReturnIsNotEmitted() {
        // The mirror of the refund case above, on the RETURN side: the order surfaces in the
        // Shopify net because something on it changed recently, but the return itself predates the
        // window. Only the event's OWN createdAt may decide inclusion — this applies to returns
        // exactly as it does to refunds now that both are windowed and emitted the same way.
        Map node = [
                id              : "gid://shopify/Order/779",
                legacyResourceId: "779",
                name            : "#779",
                createdAt       : "2026-01-01T00:00:00Z",   // order createdAt: irrelevant to windowing
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/791", status: "CLOSED",
                                             createdAt: "2026-04-15T00:00:00Z"]]],   // BEFORE the window
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount, "an out-of-window return must not appear: ${result.records}")
    }

    @Test
    void aRecentOrderWithAnOutOfWindowRefundIsNotEmitted() {
        // C1: the refund-side counterpart of the return case above.
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("777",
                            ["gid://shopify/Refund/71"], [],
                            "2026-01-01T00:00:00Z",
                            "2026-04-15T00:00:00Z",   // refund createdAt: BEFORE the window
                            "2026-05-01T10:30:00Z")]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount, "an out-of-window refund must not appear: ${result.records}")
    }

    @Test
    void aReturnWithNoRefundEmitsItsOwnReturnRow() {
        // This is the case that closes the false-positive gap this revision exists for: previously
        // (the per-refund shape) a return with no refund yet emitted NOTHING and only a warning. An
        // OMS row whose externalId happened to be this return's id would then have no Shopify row to
        // join against at all and would misreport as missing-in-Shopify. Now it gets a genuine RETURN
        // row, no warning needed, nothing dropped.
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("9999", [], ["gid://shopify/Return/8801"])]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "a return with no refund must still emit its own row: ${result.records}")
        Map record = (Map) ((List) result.records)[0]
        assertEquals("8801", record.refundOrReturnId)
        assertEquals("RETURN", record.refundOrReturnType)
        assertEquals("9999", record.orderId)
        // No narrowing warning any more — nothing was dropped, so there is nothing to disclose.
        assertEquals([], result.warnings)
    }

    @Test
    void aRefundedReturnEmitsNoReturnRowOnlyItsRefundsRow() {
        // The narrowing itself: a return with at least one refund (per Return.refunds) is skipped —
        // it is represented by its refund's own REFUND row alone, matching the OMS contract (one
        // counterpart per return, keyed by the refund id). The refund 911 is deliberately present
        // BOTH as an order-level refund (its own row) AND nested under the return's own `refunds`
        // (the existence signal) — exactly how live Shopify data would actually look for a return
        // that has since been refunded.
        Map node = [
                id              : "gid://shopify/Order/9001",
                legacyResourceId: "9001",
                name            : "#9001",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/911", createdAt: "2026-05-01T09:00:00Z"]],
                returns         : [nodes: [[id: "gid://shopify/Return/912", status: "CLOSED", createdAt: "2026-05-01T08:30:00Z",
                                             refunds: [[id: "gid://shopify/Refund/911"]]]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "a refunded return must emit only its refund's row: ${result.records}")
        Map record = (Map) ((List) result.records)[0]
        assertEquals("911", record.refundOrReturnId)
        assertEquals("REFUND", record.refundOrReturnType)
        assertTrue(((List) result.records).every { ((Map) it).refundOrReturnId != "912" },
                "the refunded return itself must not also appear as a RETURN row: ${result.records}")
    }

    @Test
    void anUnrefundedReturnWithAnEmptyRefundsConnectionEmitsAReturnRow() {
        // The other half of the narrowing: Return.refunds explicitly present but EMPTY (not merely
        // absent from the payload) must still be read as "no refund" and emit a RETURN row.
        Map node = [
                id              : "gid://shopify/Order/9002",
                legacyResourceId: "9002",
                name            : "#9002",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/922", status: "OPEN", createdAt: "2026-05-01T08:30:00Z",
                                             refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "an unrefunded return must still emit its own row: ${result.records}")
        Map record = (Map) ((List) result.records)[0]
        assertEquals("922", record.refundOrReturnId)
        assertEquals("RETURN", record.refundOrReturnType)
    }

    @Test
    void anOrderWithOneRefundedReturnAndOneUnrefundedReturnEmitsExactlyTwoRows() {
        // The mixed case: one return already has a refund (911, skipped — represented by its refund's
        // row), the other does not (932, gets its own RETURN row). Exactly one REFUND row and one
        // RETURN row, no more.
        Map node = [
                id              : "gid://shopify/Order/9003",
                legacyResourceId: "9003",
                name            : "#9003",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/931", createdAt: "2026-05-01T09:00:00Z"]],
                returns         : [nodes: [
                        [id: "gid://shopify/Return/930", status: "CLOSED", createdAt: "2026-05-01T08:20:00Z",
                         refunds: [[id: "gid://shopify/Refund/931"]]],
                        [id: "gid://shopify/Return/932", status: "OPEN", createdAt: "2026-05-01T08:40:00Z",
                         refunds: []],
                ]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(2, result.recordCount, "exactly one REFUND row and one RETURN row are expected: ${result.records}")
        List records = (List) result.records
        assertTrue(records.any { ((Map) it).refundOrReturnId == "931" && ((Map) it).refundOrReturnType == "REFUND" })
        assertTrue(records.any { ((Map) it).refundOrReturnId == "932" && ((Map) it).refundOrReturnType == "RETURN" })
        assertTrue(records.every { ((Map) it).refundOrReturnId != "930" }, "the refunded return (930) must not also appear: ${records}")
    }

    @Test
    void aClosedReturnWithNoRefundIsSuppressedBecauseItNeverSyncedToOms() {
        // DAR-BE-027, 2026-09-01. THIS TEST IS THE INVERSE OF THE ONE IT REPLACED, on purpose — read
        // this before "restoring" the old behaviour.
        //
        // What it used to assert, and why that was right at the time: a 2026-08-18 narrowing had
        // considered returns.nodes.status as a REFUNDED/UNREFUNDED discriminator and rejected it, on
        // Shopify's own returnClose doc ("either when a refund has been made and items restocked, or
        // simply when it has been marked as returned in the system"). CLOSED does not imply refunded,
        // so reading it as "has a refund" would have dropped an exchange-resolved return that OMS was
        // believed to expect. Return.refunds is still that discriminator and is untouched here.
        //
        // What changed is the OMS-side fact, not the Shopify-side one. OMS books a return keyed on the
        // REFUND. A closed return carrying no refund therefore has no OMS counterpart and never did —
        // there is nothing for it to be missing from. Originating evidence is a live RAILS row,
        // return 35442393257 on order 7245977551017: the app that store uses creates the Shopify
        // Return and its refund as separate, unlinked objects, so the return reaches this extractor
        // with an empty refunds connection and is reported missing-in-OMS on every single run. A
        // permanent structural false positive, not a timing gap.
        //
        // Deliberately still reported (see the two tests below): OPEN, DECLINED and CANCELED returns.
        // Scope is CLOSED only, so a second class of false positive would stay VISIBLE rather than be
        // silently explained away by a rule that had quietly grown.
        Map node = [
                id              : "gid://shopify/Order/9004",
                legacyResourceId: "9004",
                name            : "#9004",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/942", status: "CLOSED", createdAt: "2026-05-01T08:30:00Z",
                                             refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount,
                "a CLOSED return carrying no refund has no OMS counterpart and must not be emitted: ${result.records}")
    }

    @Test
    void aDeclinedOrCanceledReturnWithNoRefundStillEmitsItsRow() {
        // The scope boundary, pinned so it cannot drift by accident. DECLINED and CANCELED returns
        // arguably never sync to OMS either — by the same argument that suppresses CLOSED — but that
        // is inference, and no such row has been observed. Aditi scoped this to CLOSED only
        // (2026-09-01) so those two stay reported: a false positive you can see is a bug report, a
        // false positive a rule silently ate is not. Widening is a decision, not a tidy-up.
        Map node = [
                id              : "gid://shopify/Order/9005",
                legacyResourceId: "9005",
                name            : "#9005",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [
                        [id: "gid://shopify/Return/951", status: "DECLINED", createdAt: "2026-05-01T08:30:00Z", refunds: []],
                        [id: "gid://shopify/Return/952", status: "CANCELED", createdAt: "2026-05-01T08:40:00Z", refunds: []],
                ]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(2, result.recordCount,
                "only CLOSED is suppressed; DECLINED and CANCELED must stay visible: ${result.records}")
        List records = (List) result.records
        assertTrue(records.any { ((Map) it).refundOrReturnId == "951" })
        assertTrue(records.any { ((Map) it).refundOrReturnId == "952" })
    }

    @Test
    void theClosedUnrefundedSuppressionIsCountedInTheRequestMetadata() {
        // Not silent. The 2026-08-18 refunded-return narrowing suppresses rows with no count anywhere,
        // which makes "the rule fired" and "there was nothing to fire on" the same observation from
        // outside. This one reports what it dropped, so a returns-count fall after deploy can be
        // attributed instead of investigated.
        Map node = [
                id              : "gid://shopify/Order/9006",
                legacyResourceId: "9006",
                name            : "#9006",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [
                        [id: "gid://shopify/Return/961", status: "CLOSED", createdAt: "2026-05-01T08:30:00Z", refunds: []],
                        [id: "gid://shopify/Return/962", status: "CLOSED", createdAt: "2026-05-01T08:40:00Z", refunds: []],
                        [id: "gid://shopify/Return/963", status: "OPEN", createdAt: "2026-05-01T08:50:00Z", refunds: []],
                ]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "only the OPEN return survives: ${result.records}")
        Map metadataFilters = (Map) ((Map) result.requestMetadata).get("filters")
        assertEquals(2, metadataFilters.get("closedUnrefundedReturnsSuppressed"),
                "the suppression must report its own count: ${metadataFilters}")
    }

    /**
     * DAR-OPS-029 S42a (I3 conservation). Every in-window return is accounted for: a row of its own, represented by its
     * refund's row, or suppressed as CLOSED-unrefunded, and each term is counted, so the three add up to the returns read.
     */
    @Test
    void everyInWindowReturnIsAccountedForAndTheCountsAddUp() {
        Map node = [
                id              : "gid://shopify/Order/9010",
                legacyResourceId: "9010",
                name            : "#9010",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/1001", createdAt: "2026-05-01T09:00:00Z"]],
                returns         : [nodes: [
                        // refunded: represented by its refund's row
                        [id: "gid://shopify/Return/9101", status: "CLOSED", createdAt: "2026-05-01T08:30:00Z",
                         refunds: [nodes: [[id: "gid://shopify/Refund/1001"]]]],
                        [id: "gid://shopify/Return/9102", status: "OPEN", createdAt: "2026-05-01T08:35:00Z",
                         refunds: [nodes: [[id: "gid://shopify/Refund/1001"]]]],
                        // CLOSED, no refund: suppressed
                        [id: "gid://shopify/Return/9103", status: "CLOSED", createdAt: "2026-05-01T08:40:00Z", refunds: [nodes: []]],
                        // OPEN, no refund: its own row
                        [id: "gid://shopify/Return/9104", status: "OPEN", createdAt: "2026-05-01T08:50:00Z", refunds: [nodes: []]],
                        // outside the window: not read at all
                        [id: "gid://shopify/Return/9105", status: "OPEN", createdAt: "2026-05-03T08:50:00Z", refunds: [nodes: []]],
                ]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        List<Map> records = (List<Map>) result.records
        int returnRows = records.count { it.refundOrReturnType == ShopifyReturnRefsSupport.ID_TYPE_RETURN } as int
        Map filters = (Map) ((Map) result.requestMetadata).get("filters")
        assertEquals(1, records.count { it.refundOrReturnType == ShopifyReturnRefsSupport.ID_TYPE_REFUND }, "one REFUND row: ${records}")
        assertEquals(1, returnRows, "only the OPEN unrefunded return has its own row: ${records}")
        assertEquals(2, filters.get("refundedReturnsRepresentedByRefund"), "refunded returns are counted: ${filters}")
        assertEquals(1, filters.get("closedUnrefundedReturnsSuppressed"), "${filters}")
        assertEquals(4, returnRows + (filters.get("refundedReturnsRepresentedByRefund") as int) +
                (filters.get("closedUnrefundedReturnsSuppressed") as int), "the four in-window returns add up")
    }

    @Test
    void theSuppressionCountIsAlwaysPresentEvenWhenNothingWasSuppressed() {
        // Same reasoning as configuredExclusions' zero-count entries just below: an ABSENT key reads
        // as "this build does not have the rule", which is exactly the ambiguity that made the
        // withdrawn IN_PROGRESS pill undiagnosable. Zero must be stated, not implied.
        Map node = [
                id              : "gid://shopify/Order/9007",
                legacyResourceId: "9007",
                name            : "#9007",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/971", status: "OPEN",
                                             createdAt: "2026-05-01T08:30:00Z", refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        Map metadataFilters = (Map) ((Map) result.requestMetadata).get("filters")
        assertEquals(0, metadataFilters.get("closedUnrefundedReturnsSuppressed"),
                "a run that suppressed nothing must still say so: ${metadataFilters}")
        assertEquals(0, metadataFilters.get("refundedReturnsRepresentedByRefund"),
                "the refunded-return count is always present too: ${metadataFilters}")
    }

    @Test
    void anOrderWithNeitherRefundsNorReturnsInWindowEmitsNoRecordAndNoWarning() {
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("333", [], [])]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount)
        assertEquals([], result.warnings)
    }

    @Test
    void followsEventCursorPaginationUntilHasNextPageIsFalse() {
        // Pagination moved with discovery: it is the EVENTS connection that pages now, not orders.
        // Two event pages naming two different orders, then one nodes(ids:) fetch for both.
        List<String> documents = []
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            documents.add(doc.contains("events(") ? "events" : "nodes")
            if (doc.contains("events(")) {
                boolean firstPage = vars.after == null
                return [ok: true, data: [events: [
                        nodes   : [[action: "return_created", subjectType: "Order",
                                    subjectId: firstPage ? "gid://shopify/Order/111" : "gid://shopify/Order/222"]],
                        pageInfo: [hasNextPage: firstPage, endCursor: firstPage ? "e1" : null],
                ]]]
            }
            return [ok: true, data: [nodes: [
                    orderNode("111", ["gid://shopify/Refund/1"], []),
                    orderNode("222", ["gid://shopify/Refund/2"], []),
            ]]]
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(["events", "events", "nodes"], documents,
                "both event pages must be read before a single by-id fetch")
        assertEquals(2, result.recordCount)
        assertEquals(["1", "2"] as Set, ((List) result.records).collect { ((Map) it).refundOrReturnId } as Set)
    }

    // DAR-BE-447 (5), Aditi 2026-12-02: "nothing should be left unchecked EVER". A full list (returned as many as asked, so
    // there may be more) is read whole for that one order by its node id; the order is judged on every event, where it
    // used to warn "may be truncated" and judge the first page.

    /** Answers the refill queries (by node id) from answers, keyed by the field asked for; the rest as adapt does. */
    private static Closure refilling(Map orderNodeValue, Map<String, Object> answers, List asked) {
        return { Map cfg, String doc, Map vars, Map opts ->
            if (doc.contains("DarpanNestedRest") || doc.contains("DarpanWholeList")) {
                String field = answers.keySet().find { doc.contains("${it}(first") }
                asked.add([field, vars.id, vars.after])
                Object answer = answers.get(field)
                return answer instanceof Closure ? ((Closure) answer).call(vars) : answer
            }
            return adapt(doc, [ok: true, data: [orders: [edges: [[cursor: "c1", node: orderNodeValue]],
                                                          pageInfo: [hasNextPage: false, endCursor: "c1"]]]])
        }
    }

    @Test
    void aFullReturnsListIsReadWholeForThatOrder() {
        List asked = []
        Map node = orderNode("444", [], ["gid://shopify/Return/1", "gid://shopify/Return/2"])
        Closure executor = refilling(node, [returns: [ok: true, data: [node: [returns: [
                pageInfo: [hasNextPage: false],
                nodes   : (1..3).collect { [id: "gid://shopify/Return/${it}".toString(), status: "OPEN", createdAt: "2026-05-01T10:30:00Z"] }]]]]], asked)

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [connectionPageSize: 2], executor)

        assertEquals([], result.errors)
        assertEquals([["returns", "gid://shopify/Order/444", null]], asked)
        assertEquals(["1", "2", "3"] as Set, ((List) result.records).collect { ((Map) it).refundOrReturnId } as Set)
        assertFalse(((List) result.warnings).any { it.toString().contains("truncated") }, result.warnings.toString())
    }

    @Test
    void aFullRefundsListIsAskedAgainAtShopifysMost() {
        // refunds is a plain list (no cursor): the whole list is asked for again at 250, the most Shopify gives in one.
        List asked = []
        Map node = orderNode("555", ["gid://shopify/Refund/1", "gid://shopify/Refund/2"], [])
        Closure executor = refilling(node, [refunds: [ok: true, data: [node: [refunds:
                (1..3).collect { [id: "gid://shopify/Refund/${it}".toString(), createdAt: "2026-05-01T11:00:00Z"] }]]]], asked)

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [connectionPageSize: 2], executor)

        assertEquals([], result.errors)
        assertEquals([["refunds", "gid://shopify/Order/555", null]], asked)
        assertEquals(["1", "2", "3"] as Set, ((List) result.records).collect { ((Map) it).refundOrReturnId } as Set)
    }

    @Test
    void anOrderWithMoreRefundsThanShopifyGivesInOneListFailsTheReadInWords() {
        Map node = orderNode("556", ["gid://shopify/Refund/1", "gid://shopify/Refund/2"], [])
        Closure executor = refilling(node, [refunds: [ok: true, data: [node: [refunds:
                (1..250).collect { [id: "gid://shopify/Refund/${it}".toString(), createdAt: "2026-05-01T11:00:00Z"] }]]]], [])

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [connectionPageSize: 2], executor)

        assertEquals([], result.records)
        assertEquals(["Order 556 has 250 refunds or more, the most Shopify gives in one list, so its returns were not checked."], result.errors)
    }

    @Test
    void aListThatCannotBeReadWholeFailsTheRead() {
        Map node = orderNode("666", [], (1..100).collect { "gid://shopify/Return/${it}".toString() })
        Closure executor = refilling(node, [returns: [ok: false, errors: ["throttled"]]], [])

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [connectionPageSize: 200], executor)

        assertEquals([], result.records)
        assertEquals(["Shopify did not give the rest of order 666's returns, so its returns were not checked: throttled"], result.errors)
    }

    @Test
    void windowIsHalfOpenIncludingStartButExcludingEnd() {
        Map node = [
                id              : "gid://shopify/Order/999",
                legacyResourceId: "999",
                name            : "#999",
                createdAt       : "2026-05-01T00:00:00Z",
                refunds         : [
                        [id: "gid://shopify/Refund/91", createdAt: "2026-05-01T00:00:00Z"], // == windowStart: included
                        [id: "gid://shopify/Refund/92", createdAt: "2026-05-02T00:00:00Z"], // == windowEnd: excluded
                ],
                returns         : [nodes: []],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount)
        assertEquals("91", ((Map) ((List) result.records)[0]).refundOrReturnId)
    }

    @Test
    void refundOnlyOrderSurvivesTheWidenedTrimWhileTheCapturedClosedUnrefundedReturnIsSuppressed() {
        // C1: live-captured fixture (gorjana-sandbox.myshopify.com, Admin API 2026-01, 2026-08-13).
        // #GORTEST27948 is a refund-only order — no Return object attached — which a bare
        // `-return_status:no_return` trim silently drops (probed: 25 orders back, all with
        // returns >= 1, zero refund-only). The OR-widened trim this class builds must let it survive
        // extraction end to end, as a REFUND event row. That half is unchanged and is still the point.
        //
        // THE OTHER HALF INVERTED ON 2026-09-01 (DAR-BE-027), and this fixture is the best evidence
        // in the suite for why, BECAUSE IT IS REAL: #GORTEST27950 is return-only, and its return's
        // status — CLOSED — is live-captured, not invented. Its `refunds: []` is a 2026-08-18
        // synthesized addition (the original probe never selected Return.refunds; see the fixture's
        // own `_returnRefundsField` note) consistent with the order's live, unchanged `refunds: []`.
        // So a closed return carrying no refund is not a RAILS peculiarity — gorjana produced one on
        // the day this fixture was captured. Under DAR-BE-018 it emitted a RETURN row; OMS books a
        // return keyed on the REFUND, so that row had no counterpart to match and reported
        // missing-in-OMS forever. It is now suppressed, and the fixture is deliberately left
        // BYTE-FOR-BYTE UNCHANGED — editing captured data to make an assertion pass would destroy the
        // only live evidence this test carries.
        Map fixture = loadFixture()
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: fixture.data])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-08-12T00:00:00Z", "2026-08-13T00:00:00Z", [:], executor)

        List records = (List) result.records
        assertEquals(1, records.size(), "only the refund-only order still produces a row: ${records}")

        Map refundEvent = (Map) records.find { ((Map) it).orderId == "6942591025196" }
        assertTrue(refundEvent != null, "the refund-only order must produce a REFUND event: ${records}")
        assertEquals("1005422084140", refundEvent.refundOrReturnId)
        assertEquals("REFUND", refundEvent.refundOrReturnType)

        assertTrue(records.every { ((Map) it).orderId != "6942747197484" },
                "the captured CLOSED unrefunded return has no OMS counterpart and must not be emitted: ${records}")
        Map metadataFilters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(1, metadataFilters.get("closedUnrefundedReturnsSuppressed"),
                "and the run must say so rather than just showing one fewer row: ${metadataFilters}")

        // This fixture was captured 2026-08-13, before Order.returnStatus was selected, so its nodes
        // carry no returnStatus at all. That is exactly the "extract predates the field" case the key
        // must stay PRESENT for: absent key and null value are different answers, and a stored
        // artifact from before the field must not read as "Shopify said nothing".
        assertTrue(refundEvent.containsKey("orderReturnStatus"), "key must be present: ${refundEvent}")
        assertNull(refundEvent.orderReturnStatus)
    }

    @Test
    void discoversOrdersFromReturnDatedEventsRatherThanAnOrderUpdatedAtNet() {
        // DAR-BE-037. The retired net searched orders on updated_at, which orders(query:) can filter
        // but which is NOT when a return was created — and creating a Return does not reliably bump
        // it. Live-probed, that net reached 33.4% of the OMS return population against
        // return_created's 96.7%. The floor is still windowStart minus the default 3h lookback
        // (Important #3): OMS lags Shopify by ~38min (RQ-23), so discovery must reach back far enough
        // that an event just before windowStart is still seen for the forward match.
        Map captured = [:]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            if (doc.contains("events(")) { captured.doc = doc; captured.query = vars.query }
            return adapt(doc, [ok: true, data: [orders: [edges: [], pageInfo: [hasNextPage: false, endCursor: null]]]])
        }

        ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        String query = captured.query as String
        assertEquals("subject_type:Order AND (action:return_created OR action:refund_created) " +
                "AND created_at:>='2026-04-30T21:00:00Z' AND created_at:<'2026-05-02T00:00:00Z'", query)
        // The event window is CLOSED at both ends, unlike the retired net: an event carries its own
        // date, so there is no reason to fetch past windowEnd and filter it out again client-side.
        assertTrue(query.contains("created_at:<"), "the event window must carry an upper bound: ${query}")
        assertFalse((captured.doc as String).contains("updated_at"),
                "discovery must not reference the retired order net: ${captured.doc}")
    }

    @Test
    void lookbackHoursOptionOverridesTheDefaultAndMovesTheDiscoveryFloor() {
        Map captured = [:]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            if (doc.contains("events(")) captured.query = vars.query
            return adapt(doc, [ok: true, data: [orders: [edges: [], pageInfo: [hasNextPage: false, endCursor: null]]]])
        }

        ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [lookbackHours: 1], executor)

        assertTrue((captured.query as String).contains("created_at:>='2026-04-30T23:00:00Z'"),
                "a caller-supplied lookbackHours must move the discovery floor: ${captured.query}")
    }

    @Test
    void includesARefundCreatedWithinTheDefaultLookbackBeforeWindowStart() {
        // Important #3: OMS lags Shopify by ~38min (RQ-23) -- widen the fetch/emit floor by the
        // default 3h lookback so a refund minted just before windowStart is still available for the
        // OMS-side forward match once the (later-arriving) OMS return shows up just inside the window.
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("1111",
                            ["gid://shopify/Refund/111"], [],
                            "2026-01-01T00:00:00Z",
                            "2026-04-30T22:00:00Z",   // 2h before windowStart -- inside the 3h lookback
                            "2026-05-01T10:30:00Z")]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "a refund within the lookback before windowStart must be included: ${result.records}")
        assertEquals("111", ((Map) ((List) result.records)[0]).refundOrReturnId)
    }

    @Test
    void excludesARefundCreatedBeforeTheLookbackFloor() {
        // The lookback is bounded -- an event further back than lookbackHours must still be
        // excluded, exactly like the pre-fix window boundary was.
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: orderNode("1112",
                            ["gid://shopify/Refund/112"], [],
                            "2026-01-01T00:00:00Z",
                            "2026-04-30T20:00:00Z",   // 4h before windowStart -- outside the 3h lookback
                            "2026-05-01T10:30:00Z")]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount, "a refund before the lookback floor must still be excluded: ${result.records}")
    }

    @Test
    void neitherRetiredPerReturnStatusKeyIsEmittedAnyMore() {
        // WITHDRAWN 2026-09-01 (DAR-BE-026). This endpoint carried a per-return status key twice —
        // first `returnStatus` (2026-08-27, named after Shopify's ORDER-level field but holding
        // Return.status), then `returnWorkflowStatus` (renamed hours later to stop that collision).
        // Both are gone. The board now offers ONE status field, orderReturnStatus, holding Shopify's
        // own Order.returnStatus — the value operators actually see and search on.
        //
        // Asserting both old keys are ABSENT is the load-bearing half: a stale rule naming either one
        // must not keep silently matching nothing, and an EXCLUDE_IN rule keeps any record whose field
        // is absent, so a lingering key would be a permanent silent no-op.
        Map node = [
                id              : "gid://shopify/Order/7005",
                legacyResourceId: "7005",
                name            : "#7005",
                createdAt       : "2026-05-01T08:00:00Z",
                returnStatus    : "IN_PROGRESS",
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/705", status: "OPEN",
                                             createdAt: "2026-05-01T09:30:00Z", refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        Map returnRow = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "705" }
        assertNotNull(returnRow, "the return row is expected: ${result.records}")
        assertEquals("IN_PROGRESS", returnRow.orderReturnStatus)
        assertFalse(returnRow.containsKey("returnWorkflowStatus"),
                "the 2026-08-27 key must be gone: ${returnRow}")
        assertFalse(returnRow.containsKey("returnStatus"),
                "the original colliding key must stay gone too: ${returnRow}")
    }

    @Test
    void aReturnWhoseStatusShopifyOmittedStillEmitsItsRowWithANullStatus() {
        // Fail toward EMITTING, matching this class's established bias everywhere else (see inWindow's
        // unparseable-createdAt handling): a missing status must never suppress a row. A null
        // orderReturnStatus is also what makes such a row un-excludable by any status rule, since
        // an EXCLUDE_IN rule skips a blank candidate — the safe direction.
        Map node = [
                id              : "gid://shopify/Order/7002",
                legacyResourceId: "7002",
                name            : "#7002",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [],
                returns         : [nodes: [[id: "gid://shopify/Return/703",
                                             createdAt: "2026-05-01T09:30:00Z", refunds: []]]],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: node]],
                    pageInfo: [hasNextPage: false, endCursor: "c1"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals(1, result.recordCount, "a status-less return must still emit its row: ${result.records}")
        Map record = (Map) ((List) result.records)[0]
        assertEquals("703", record.refundOrReturnId)
        assertNull(record.orderReturnStatus)
    }

    private static final List<Map<String, Object>> KEEP_FILTERS = [
            [sequenceNum: 1, fieldExpression: "orderReturnStatus", operator: "EXCLUDE_IN", filterValues: "IN_PROGRESS"],
            [sequenceNum: 2, fieldExpression: "orderId", operator: "EXCLUDE_IN", filterValues: "8103"]]

    /** Three orders: one in progress (refund + open return), one returned (refund + closed unrefunded return), one with no returnStatus. */
    private static Closure statusOrdersExecutor() {
        Map inProgress = [
                id: "gid://shopify/Order/8001", legacyResourceId: "8001", name: "#8001", createdAt: "2026-05-01T08:00:00Z",
                returnStatus: "IN_PROGRESS",
                refunds: [[id: "gid://shopify/Refund/801", createdAt: "2026-05-01T09:00:00Z"]],
                returns: [nodes: [[id: "gid://shopify/Return/802", status: "OPEN", createdAt: "2026-05-01T09:10:00Z", refunds: []]]]]
        Map finished = [
                id: "gid://shopify/Order/8010", legacyResourceId: "8010", name: "#8010", createdAt: "2026-05-01T08:00:00Z",
                returnStatus: "RETURNED",
                refunds: [[id: "gid://shopify/Refund/811", createdAt: "2026-05-01T09:00:00Z"]],
                returns: [nodes: [[id: "gid://shopify/Return/812", status: "CLOSED", createdAt: "2026-05-01T09:10:00Z", refunds: []]]]]
        Map noStatus = [
                id: "gid://shopify/Order/8103", legacyResourceId: "8103", name: "#8103", createdAt: "2026-05-01T08:00:00Z",
                refunds: [[id: "gid://shopify/Refund/9103", createdAt: "2026-05-01T09:20:00Z"]],
                returns: [nodes: [[id: "gid://shopify/Return/8103", status: "CLOSED", createdAt: "2026-05-01T09:30:00Z", refunds: []]]]]
        return { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: inProgress], [cursor: "c2", node: finished], [cursor: "c3", node: noStatus]],
                    pageInfo: [hasNextPage: false, endCursor: "c3"],
            ]]])
        }
    }

    @Test
    void everyEventIsWrittenWhateverTheFilters() {
        // DAR-BE-318 (Task 23): the extract no longer filters, whatever sourceFilters it is handed (null, empty, valid, malformed).
        // Spark Keep (darpan core) sets records aside. The CLOSED-unrefunded suppression is a built-in and stays: 812 and 8103's
        // closed return are never rows, and are counted.
        List<List<Map<String, Object>>> variants = [null, [], KEEP_FILTERS,
                [[sequenceNum: 1, fieldExpression: "orderReturnStatus", operator: "INCLUDE_ONLY", filterValues: "IN_PROGRESS"]]]
        variants.eachWithIndex { List<Map<String, Object>> filters, int i ->
            Map options = filters == null ? [:] : [sourceFilters: filters]
            Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                    "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", options, statusOrdersExecutor())
            assertEquals([], result.errors, "variant ${i}")
            assertEquals(["801", "802", "811", "9103"], ((List<Map>) result.records)*.refundOrReturnId, "variant ${i}")
            assertEquals(4, result.recordCount)
            Map metadataFilters = (Map) ((Map) result.requestMetadata).filters
            assertFalse(metadataFilters.containsKey("configuredExclusions"), "no read-time exclusion block: ${metadataFilters}")
            assertEquals(2, metadataFilters.get("closedUnrefundedReturnsSuppressed"), "built-in suppression unchanged: ${metadataFilters}")
            // orderReturnStatus still rides on every row, for Keep to read.
            assertEquals(["IN_PROGRESS", "IN_PROGRESS", "RETURNED", null], ((List<Map>) result.records)*.orderReturnStatus)
        }
    }

    @Test
    void theUnfilteredEventsAreExactlyWhatTheReadTimeFilterWasHandedAndItsOutcomeIsPinned() {
        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], statusOrdersExecutor())
        List<Map> events = (List<Map>) result.records
        List<Map<String, Object>> parsed = SourceFilterSupport.parseRules(KEEP_FILTERS)
        // applyToRecords does not mutate its input: what Keep is handed is what the old filter was handed.
        String before = groovy.json.JsonOutput.toJson(events)
        Map old = SourceFilterSupport.applyToRecords(events, parsed)
        assertEquals(before, groovy.json.JsonOutput.toJson(events))
        ExcludedRecordsSidecar.discard((Map) old.excludedCollector)

        // 801 and 802 (IN_PROGRESS: rule 1), 9103 (order 8103: rule 2), 811 kept.
        assertEquals(["811"], ((List<Map>) old.records)*.refundOrReturnId)
        assertEquals([[1, 2, 0], [2, 1, 0]], ((List<Map>) old.configuredExclusions).collect {
            [it.sequenceNum, it.excludedCount, it.fieldAbsentCount]
        })
        List<Map> keepRules = SourceFilterSupport.toKeepRules(parsed)
        KeepRules.validate(keepRules)
        assertEquals(["A:1", "A:2"], keepRules*.id)
    }

    private static Map authConfig() {
        return [shopApiUrl: "https://example.myshopify.com", apiVersion: "2025-07", accessToken: "t"]
    }

    private static Map loadFixture() {
        InputStream stream = ShopifyReturnRefsSupportTests.class.getResourceAsStream(
                "/fixtures/shopify-order-return-refs-response.json")
        return (Map) new JsonSlurper().parseText(stream.getText("UTF-8"))
    }

    private static Map orderNode(String legacyId, List refundGids, List returnGids) {
        return orderNode(legacyId, refundGids, returnGids,
                "2026-05-01T10:00:00Z", "2026-05-01T11:00:00Z", "2026-05-01T10:30:00Z")
    }

    private static Map orderNode(String legacyId, List refundGids, List returnGids,
                                 String orderCreatedAt, String refundsCreatedAt, String returnsCreatedAt) {
        return [
                id              : "gid://shopify/Order/${legacyId}".toString(),
                legacyResourceId: legacyId,
                name            : "#${legacyId}".toString(),
                createdAt       : orderCreatedAt,
                // LIVE-PROBED 2026-08-13 on API 2026-01 — the two fields are ASYMMETRIC:
                //   refunds : NON_NULL -> LIST  → a bare List of objects. No edges, no nodes, NO pageInfo.
                //   returns : NON_NULL -> ReturnConnection → { nodes: [...] }. pageInfo is never
                //             actually rendered for a nested connection (see
                //             ShopifyReturnRefsSupport.collectEvents) so it is deliberately absent here.
                // Do not make these match each other. Real captured response:
                // src/test/resources/fixtures/shopify-order-return-refs-response.json
                refunds         : refundGids.collect { [id: it, createdAt: refundsCreatedAt] },
                // OPEN, not CLOSED (changed 2026-09-01, DAR-BE-027): this helper backs tests about
                // ids, windows and grain, none of which want their return suppressed. CLOSED here was
                // an arbitrary default from when status was read by nothing.
                returns         : [nodes: returnGids.collect { [id: it, status: "OPEN", createdAt: returnsCreatedAt] }],
        ]
    }

    @Test
    void everyEventRowCarriesTheOrderCancellationMarkerAndTheKeyIsAlwaysPresent() {
        // The cancellation-refund suppression reads this off the diff row's own embedded data, so it
        // must land on BOTH row kinds (refund and return) and the key must be present even when the
        // order is not cancelled — see ShopifyReturnRefsSupport.toRecords for why absent and null
        // cannot be allowed to mean the same thing.
        Map cancelled = [
                id              : "gid://shopify/Order/5001",
                legacyResourceId: "5001",
                name            : "#5001",
                createdAt       : "2026-05-01T08:00:00Z",
                cancelledAt     : "2026-05-03T11:22:33Z",
                refunds         : [[id: "gid://shopify/Refund/501", createdAt: "2026-05-01T09:00:00Z"]],
                returns         : [nodes: [[id: "gid://shopify/Return/601", status: "OPEN", createdAt: "2026-05-01T09:05:00Z", refunds: []]]],
        ]
        Map live = [
                id              : "gid://shopify/Order/5002",
                legacyResourceId: "5002",
                name            : "#5002",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/502", createdAt: "2026-05-01T09:30:00Z"]],
                returns         : [nodes: []],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: cancelled], [cursor: "c2", node: live]],
                    pageInfo: [hasNextPage: false, endCursor: "c2"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        List records = (List) result.records
        Map refund501 = (Map) records.find { ((Map) it).refundOrReturnId == "501" }
        Map return601 = (Map) records.find { ((Map) it).refundOrReturnId == "601" }
        Map refund502 = (Map) records.find { ((Map) it).refundOrReturnId == "502" }
        assertTrue(refund501 != null && return601 != null && refund502 != null,
                "all three events are expected: ${records}")

        // Both row kinds on the cancelled order carry the order's cancellation timestamp.
        assertEquals("2026-05-03T11:22:33Z", refund501.orderCancelledAt)
        assertEquals("2026-05-03T11:22:33Z", return601.orderCancelledAt)

        // Not cancelled -> key PRESENT, value null. Absent would mean "extract predates the field".
        assertTrue(refund502.containsKey("orderCancelledAt"),
                "the key must be present even when the order is not cancelled: ${refund502}")
        assertNull(refund502.orderCancelledAt)

        records.each { Object raw ->
            assertTrue(((Map) raw).containsKey("orderCancelledAt"),
                    "every event row must carry the key: ${raw}")
        }
    }

    @Test
    void everyEventRowCarriesTheOrderLevelReturnStatusAndTheKeyIsAlwaysPresent() {
        // Order.returnStatus is the OrderReturnStatus aggregate an operator actually sees (Shopify
        // admin's "Return in progress", the return_status: search filter), and since 2026-09-01 it is
        // the ONLY status field this endpoint emits. It must land on BOTH row kinds: a refund row has
        // no per-return status of its own, so this is what makes it reachable by a rule at all.
        //
        // Shape below is order #GOR196958636 as live-probed on gorjana 2026-09-01: IN_PROGRESS at
        // the order level, carrying one CLOSED return that HAS a refund (suppressed as a RETURN row
        // by the refunded-return narrowing) and one OPEN return that does not (emitted).
        Map inProgress = [
                id              : "gid://shopify/Order/7001",
                legacyResourceId: "7001",
                name            : "#GOR196958636",
                createdAt       : "2026-05-01T08:00:00Z",
                returnStatus    : "IN_PROGRESS",
                refunds         : [[id: "gid://shopify/Refund/701", createdAt: "2026-05-01T09:00:00Z"]],
                returns         : [nodes: [
                        [id: "gid://shopify/Return/801", status: "CLOSED", createdAt: "2026-05-01T09:05:00Z",
                         refunds: [nodes: [[id: "gid://shopify/Refund/701"]]]],
                        [id: "gid://shopify/Return/802", status: "OPEN", createdAt: "2026-05-01T09:06:00Z",
                         refunds: [nodes: []]],
                ]],
        ]
        // An order Shopify reports no returnStatus for at all: the key must still be present, so a
        // consumer can tell "this extract predates the field" from "Shopify said nothing".
        Map silent = [
                id              : "gid://shopify/Order/7002",
                legacyResourceId: "7002",
                name            : "#7002",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/702", createdAt: "2026-05-01T09:30:00Z"]],
                returns         : [nodes: []],
        ]
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [
                    edges   : [[cursor: "c1", node: inProgress], [cursor: "c2", node: silent]],
                    pageInfo: [hasNextPage: false, endCursor: "c2"],
            ]]])
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        List records = (List) result.records
        Map refund701 = (Map) records.find { ((Map) it).refundOrReturnId == "701" }
        Map return802 = (Map) records.find { ((Map) it).refundOrReturnId == "802" }
        Map refund702 = (Map) records.find { ((Map) it).refundOrReturnId == "702" }
        assertTrue(refund701 != null && return802 != null && refund702 != null,
                "refund, surviving return and the silent order's refund are all expected: ${records}")

        // The REFUND row had no status field at all before this change; it must carry the order-level
        // value so "exclude IN_PROGRESS" reaches it.
        assertEquals("IN_PROGRESS", refund701.orderReturnStatus)
        assertEquals("IN_PROGRESS", return802.orderReturnStatus)

        // Shopify reported nothing -> key PRESENT, value null.
        assertTrue(refund702.containsKey("orderReturnStatus"),
                "the key must be present even when Shopify reports no return status: ${refund702}")
        assertNull(refund702.orderReturnStatus)

        records.each { Object raw ->
            assertTrue(((Map) raw).containsKey("orderReturnStatus"),
                    "every event row must carry the key: ${raw}")
        }
    }

    // --- CANCELLED-ITEM DETECTION (2026-08-21): a refunded line that never shipped cannot have been
    // returned. Measured 22/25 on unmatched refunds and 0/8 on matched ones.

    private static Map orderWithFulfilment(String refundId, String refundedLineId, List fulfilledLineIds,
                                           Map extras = [:]) {
        Map node = [
                id              : "gid://shopify/Order/9100",
                legacyResourceId: "9100",
                name            : "#9100",
                createdAt       : "2026-05-01T08:00:00Z",
                refunds         : [[id: "gid://shopify/Refund/${refundId}".toString(), createdAt: "2026-05-01T09:00:00Z",
                                    refundLineItems: [nodes: [[lineItem: [id: "gid://shopify/LineItem/${refundedLineId}".toString()]]]]]],
                returns         : [nodes: []],
                fulfillments    : [[fulfillmentLineItems: [nodes: fulfilledLineIds.collect {
                                        [quantity: 1, lineItem: [id: "gid://shopify/LineItem/${it}".toString()]] }]]],
        ]
        node.putAll(extras)
        return node
    }

    private Map extractOne(Map node, Map options = [:]) {
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            return adapt(doc, [ok: true, data: [orders: [edges: [[cursor: "c1", node: node]],
                                              pageInfo: [hasNextPage: false, endCursor: "c1"]]]])
        }
        return ShopifyReturnRefsSupport.extractReturnRefs(authConfig(), "2026-05-01T00:00:00Z",
                "2026-05-02T00:00:00Z", options, executor)
    }

    @Test
    void aRefundWhoseLineWasShippedIsMarkedFulfilled() {
        Map result = extractOne(orderWithFulfilment("701", "5001", ["5001"]))

        Map record = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "701" }
        assertEquals(Boolean.TRUE, record.refundLineEverFulfilled)
    }

    @Test
    void aRefundWhoseLineNeverShippedIsMarkedUnfulfilled() {
        // The ORDER has a fulfillment — just not of this line. That is the live shape: every one of
        // these orders reads displayFulfillmentStatus FULFILLED because the OTHER lines shipped.
        Map result = extractOne(orderWithFulfilment("702", "5002", ["5999"]))

        Map record = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "702" }
        assertEquals(Boolean.FALSE, record.refundLineEverFulfilled)
    }

    @Test
    void aFullFulfilmentListIsReadWholeSoAShippedLineOnALaterPageCounts() {
        // A missed fulfillment page would make a shipped line look unshipped. The order's fulfillments are asked for again
        // at Shopify's most, and a fulfillment whose lines have more is read to the end by its own id.
        List asked = []
        Map node = orderWithFulfilment("703", "5003", ["l1", "l2"])
        Closure executor = refilling(node, [
                fulfillments        : [ok: true, data: [node: [fulfillments: [[id: "gid://shopify/Fulfillment/9",
                        fulfillmentLineItems: [pageInfo: [hasNextPage: true, endCursor: "f1"],
                                               nodes   : [[quantity: 1, lineItem: [id: "gid://shopify/LineItem/l1"]]]]]]]]],
                fulfillmentLineItems: [ok: true, data: [node: [fulfillmentLineItems: [pageInfo: [hasNextPage: false],
                        nodes: [[quantity: 1, lineItem: [id: "gid://shopify/LineItem/5003"]]]]]]],
        ], asked)
        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(), "2026-05-01T00:00:00Z",
                "2026-05-02T00:00:00Z", [connectionPageSize: 2], executor)

        assertEquals([], result.errors)
        assertEquals([["fulfillments", "gid://shopify/Order/9100", null], ["fulfillmentLineItems", "gid://shopify/Fulfillment/9", "f1"]], asked)
        Map record = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "703" }
        assertEquals(Boolean.TRUE, record.refundLineEverFulfilled)
    }

    @Test
    void aRefundWithNoLineItemsYieldsUnknown() {
        Map node = orderWithFulfilment("704", "5004", ["5004"])
        ((Map) ((List) node.refunds).first()).put("refundLineItems", [nodes: []])
        Map result = extractOne(node)

        Map record = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "704" }
        assertNull(record.refundLineEverFulfilled)
    }

    @Test
    void returnRowsDoNotCarryTheFulfilmentVerdict() {
        // The verdict is about a REFUND's lines. A RETURN row has none, and carrying a null column
        // would invite a consumer to read it as "not fulfilled".
        Map node = orderWithFulfilment("705", "5005", ["5005"])
        node.put("returns", [nodes: [[id: "gid://shopify/Return/805", createdAt: "2026-05-01T09:05:00Z", refunds: []]]])
        Map result = extractOne(node)

        Map ret = (Map) ((List) result.records).find { ((Map) it).refundOrReturnType == "RETURN" }
        assertNotNull(ret)
        assertFalse(ret.containsKey("refundLineEverFulfilled"))
    }

    // --- DAR-BE-086: refund line ids for order + line pairing ------------------------------------

    @Test
    void aRefundRowCarriesItsRefundedLineIds() {
        Map result = extractOne(orderWithFulfilment("703", "16502340714627", ["16502340714627"]))

        Map record = (Map) ((List) result.records).find { ((Map) it).refundOrReturnId == "703" }
        assertEquals("16502340714627", record.lineIds,
                "the warranty pairing in the verify stage joins OMS OrderItem.externalId on these")
    }

    // --- DAR-BE-085: orders past Shopify's 60-day read limit -------------------------------------

    /**
     * The live shape on gorjana 2026-10-19: discovery names order 6872256348291 through return_created +
     * refund_created events, nodes(ids:) answers null for it (created 2026-06-14, no read_all_orders), and
     * its return line item still resolves by id to line 15542749593731.
     */
    private static Closure unreadableOrderExecutor(List<Map> events, Map<String, String> lineByReturnLineItem,
                                                   List<String> documents = [], List<Map> lifecycleEvents = [],
                                                   List<String> queries = [], boolean lifecycleFails = false) {
        return { Map cfg, String doc, Map vars, Map opts ->
            if (doc.contains("events(")) {
                queries.add((String) vars.query)
                boolean lifecycle = ((String) vars.query).contains("return_canceled")
                documents.add(lifecycle ? "lifecycleEvents" : "events")
                if (lifecycle && lifecycleFails) return [ok: false, errors: ["Throttled"]]
                return [ok: true, data: [events: [nodes: lifecycle ? lifecycleEvents : events,
                                                  pageInfo: [hasNextPage: false, endCursor: null]]]]
            }
            if (doc.contains("ReturnLineItem")) {
                documents.add("returnLineItems")
                return [ok: true, data: [nodes: ((List<String>) vars.ids).collect { String gid ->
                    String id = gid.substring(gid.lastIndexOf('/') + 1)
                    lineByReturnLineItem.containsKey(id) ?
                            [id: gid, fulfillmentLineItem: [lineItem: [id: "gid://shopify/LineItem/${lineByReturnLineItem[id]}".toString()]]] : null
                }]]
            }
            documents.add("nodes")
            return [ok: true, data: [nodes: ((List) vars.ids).collect { null }]]
        }
    }

    private static Map event(String id, String action, String orderId, String createdAt, List<String> returnLineItemIds = [],
                             String returnName = null) {
        Map e = [id: "gid://shopify/BasicEvent/${id}".toString(), createdAt: createdAt, action: action,
                 subjectType: "ORDER", subjectId: "gid://shopify/Order/${orderId}".toString()]
        // Live shapes, gorjana 2026-11-02: return_created and return_canceled list the return line items,
        // return_closed lists none; every return event names the return in its message.
        e.arguments = action == "refund_created" ? [[refund_shipping_lines: []]] :
                returnLineItemIds ? [[return_line_items: returnLineItemIds.collect { [id: it as Long, quantity: 1] }, exchange_line_items: []]] :
                        []
        String verb = action.replace("return_", "")
        e.message = returnName ? "AfterShip Returns ${verb} return ${returnName}.".toString() : "Refund created."
        return e
    }

    // --- DAR-BE-179: a rebuilt return's status, from its own lifecycle events ----------------------

    private static Map rebuild(List<Map> events, List<Map> lifecycle, List<String> documents = [], List<String> queries = [],
                               boolean lifecycleFails = false, Map options = [:]) {
        Closure executor = unreadableOrderExecutor(events, ["49829642371": "14872976228483", "49143316611": "15542749593731"],
                documents, lifecycle, queries, lifecycleFails)
        return ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-10-29T00:00:00Z", "2026-10-30T00:00:00Z", options, executor)
    }

    @Test
    void anOpenRebuiltReturnIsInProgressAndIsWrittenWhateverTheFilters() {
        // Dolls Kill RS_RETURNS_2 2026-10-31: 7327623053569's return was still open. The row carries orderReturnStatus
        // IN_PROGRESS so Keep can set it aside; the extract itself no longer excludes it.
        Map result = rebuild(
                [event("170389095383297", "return_created", "7327623053569", "2026-10-29T07:36:05Z", ["49829642371"])],
                [], [], [], false, [sourceFilters: KEEP_FILTERS])

        assertEquals(1, result.recordCount, "${result.records}")
        assertEquals("IN_PROGRESS", ((Map) ((List) result.records)[0]).orderReturnStatus)
        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertFalse(filters.containsKey("configuredExclusions"), "${filters}")
    }

    @Test
    void aRebuiltRowCarriesTheOrderStatusShopifyWouldShowAndSaysWhereItCameFrom() {
        Map result = rebuild(
                [event("1", "return_created", "6872256348291", "2026-10-29T23:34:50Z", ["49143316611"], "#GOR196861210-R1")],
                [event("2", "return_closed", "6872256348291", "2026-10-29T23:36:07Z", [], "#GOR196861210-R1")])

        assertEquals(1, result.recordCount)
        Map row = (Map) ((List) result.records)[0]
        assertEquals("RETURNED", row.orderReturnStatus)
        assertEquals("events", row.orderReturnStatusSource, "derived, not Shopify's own Order.returnStatus")
    }

    @Test
    void theOrderStatusIsTheOrdersAcrossAllItsRebuiltReturns() {
        // Shopify's rule, matched on 137/137 readable gorjana orders: any OPEN -> IN_PROGRESS, else any
        // CLOSED -> RETURNED, all CANCELED -> NO_RETURN.
        Map result = rebuild(
                [event("1", "return_created", "6659786047619", "2026-10-29T10:00:00Z", ["49143316611"], "#GOR196459679-R2"),
                 event("2", "return_created", "6659786047619", "2026-10-29T11:00:00Z", ["49829642371"], "#GOR196459679-R3")],
                [event("3", "return_closed", "6659786047619", "2026-10-29T12:00:00Z", [], "#GOR196459679-R2")])

        List<Map> rows = (List<Map>) result.records
        assertEquals(2, rows.size())
        assertTrue(rows.every { it.orderReturnStatus == "IN_PROGRESS" }, "R3 is still open: ${rows}")
        assertEquals(["CLOSED", "OPEN"], rows.collect { it.returnStatusFromEvents }.sort())
    }

    @Test
    void aCanceledSiblingStillCountsTowardTheOrderStatus() {
        Map result = rebuild(
                [event("1", "return_created", "6659786047619", "2026-10-29T10:00:00Z", ["49143316611"], "#GOR196459679-R2"),
                 event("2", "return_created", "6659786047619", "2026-10-29T11:00:00Z", ["49829642371"], "#GOR196459679-R3")],
                [event("3", "return_canceled", "6659786047619", "2026-10-29T10:10:00Z", ["49143316611"], "#GOR196459679-R2"),
                 event("4", "return_closed", "6659786047619", "2026-10-29T11:01:00Z", [], "#GOR196459679-R3")])

        List<Map> rows = (List<Map>) result.records
        assertEquals(1, rows.size(), "the canceled R2 is dropped: ${rows}")
        assertEquals("RETURNED", rows[0].orderReturnStatus)
    }

    @Test
    void aRebuiltReturnLaterCanceledIsDroppedAndCounted() {
        // gorjana 6457693798531: created 18:09:22, canceled 18:19:34 — reported missing-in-OMS until now.
        Map result = rebuild(
                [event("303177640607875", "return_created", "6457693798531", "2026-10-29T18:09:22Z", ["49829642371"], "#GOR195817958-R1")],
                [event("303177900000000", "return_canceled", "6457693798531", "2026-10-29T18:19:34Z", ["49829642371"], "#GOR195817958-R1")])

        assertEquals(0, result.recordCount, "a canceled return never reaches OMS: ${result.records}")
        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(1, filters.unreadableOrderCanceledReturnsSuppressed)
        assertEquals(0, filters.unreadableOrderReturnRows)
    }

    @Test
    void aCancelAfterTheWindowStillCountsBecauseTheLifecycleScanRunsToNow() {
        List<String> queries = []
        Map result = rebuild(
                [event("1", "return_created", "6457693798531", "2026-10-29T23:58:00Z", ["49829642371"], "#GOR195817958-R1")],
                [event("2", "return_canceled", "6457693798531", "2026-10-30T00:08:00Z", ["49829642371"], "#GOR195817958-R1")],
                [], queries)

        assertEquals(0, result.recordCount)
        String lifecycleQuery = queries.find { it.contains("return_canceled") }
        assertTrue(lifecycleQuery.contains("created_at:>='2026-10-29T23:58:00Z'"), lifecycleQuery)
        assertFalse(lifecycleQuery.contains("created_at:<"), "no upper bound: status as of now: ${lifecycleQuery}")
    }

    @Test
    void aRebuiltReturnClosedIsKeptWithItsStatusMatchedByNameAlone() {
        // 6872256348291 (DAR-BE-085): closed and refunded, really missing in HotWax. return_closed lists no
        // line items, so only the name links it. CLOSED is NOT suppressed here: the refund is unreadable,
        // so this row is the return's only representation.
        Map result = rebuild(
                [event("301523693011075", "return_created", "6872256348291", "2026-10-29T23:34:50Z", ["49143316611"], "#GOR196861210-R1")],
                [event("301523700000000", "return_closed", "6872256348291", "2026-10-29T23:36:07Z", [], "#GOR196861210-R1")])

        assertEquals(1, result.recordCount)
        Map row = (Map) ((List) result.records)[0]
        assertEquals("CLOSED", row.returnStatusFromEvents)
        assertEquals("15542749593731", row.lineIds)
    }

    @Test
    void aRebuiltReturnWithNoLaterEventIsOpen() {
        Map result = rebuild(
                [event("1", "return_created", "6457693798531", "2026-10-29T18:09:22Z", ["49829642371"], "#GOR195817958-R1")], [])

        assertEquals("OPEN", ((Map) ((List) result.records)[0]).returnStatusFromEvents)
        assertEquals(0, ((Map) ((Map) result.requestMetadata).filters).unreadableOrderCanceledReturnsSuppressed)
    }

    @Test
    void anotherReturnsCancelOnTheSameOrderDoesNotDropThisOne() {
        // 6659786047619: R2 canceled, R3 closed. Neither name nor line overlaps between them.
        Map result = rebuild(
                [event("1", "return_created", "6659786047619", "2026-10-29T21:20:59Z", ["49143316611"], "#GOR196459679-R3")],
                [event("2", "return_canceled", "6659786047619", "2026-10-29T21:30:00Z", ["49782161539"], "#GOR196459679-R2")])

        assertEquals(1, result.recordCount)
        assertEquals("OPEN", ((Map) ((List) result.records)[0]).returnStatusFromEvents)
    }

    @Test
    void aCanceledThenReopenedReturnIsKeptAsOpen() {
        Map result = rebuild(
                [event("1", "return_created", "6457693798531", "2026-10-29T10:00:00Z", ["49829642371"], "#GOR195817958-R1")],
                [event("3", "return_reopened", "6457693798531", "2026-10-29T12:00:00Z", [], "#GOR195817958-R1"),
                 event("2", "return_canceled", "6457693798531", "2026-10-29T11:00:00Z", ["49829642371"], "#GOR195817958-R1")])

        assertEquals(1, result.recordCount, "the LAST event decides, by createdAt, not by arrival order")
        assertEquals("OPEN", ((Map) ((List) result.records)[0]).returnStatusFromEvents)
    }

    @Test
    void aLifecycleEventBeforeTheReturnWasCreatedIsIgnored() {
        // A reused line on an earlier, already-canceled return must not cancel the new one.
        Map result = rebuild(
                [event("1", "return_created", "6457693798531", "2026-10-29T12:00:00Z", ["49829642371"], "#GOR195817958-R2")],
                [event("2", "return_canceled", "6457693798531", "2026-10-29T11:00:00Z", ["49829642371"], "#GOR195817958-R1")])

        assertEquals(1, result.recordCount)
    }

    @Test
    void aFailedLifecycleScanKeepsEveryRowAndSaysSo() {
        Map result = rebuild(
                [event("1", "return_created", "6457693798531", "2026-10-29T18:09:22Z", ["49829642371"], "#GOR195817958-R1")],
                [], [], [], true)

        assertEquals([], result.errors, "status is enrichment: its failure must not fail the extract")
        assertEquals(1, result.recordCount, "fail safe: unknown status keeps the row reported")
        Map row = (Map) ((List) result.records)[0]
        assertFalse(row.containsKey("returnStatusFromEvents"), "unknown, not OPEN")
        assertFalse(row.containsKey("orderReturnStatus"), "unknown: absent, as before DAR-BE-179")
        assertTrue(((List) result.warnings).any { it.toString().contains("return status") }, "${result.warnings}")
    }

    @Test
    void noLifecycleScanRunsWhenNothingWasRebuilt() {
        List<String> documents = []
        Closure executor = unreadableOrderExecutor([event("401", "refund_created", "6000000000001", "2026-10-16T10:00:00Z")],
                [:], documents)
        ShopifyReturnRefsSupport.extractReturnRefs(authConfig(), "2026-10-16T00:00:00Z", "2026-10-17T00:00:00Z", [:], executor)

        assertFalse(documents.contains("lifecycleEvents"), "${documents}")
    }

    @Test
    void returnNamesAreReadFromEveryLiveMessageShape() {
        // gorjana (AfterShip) and Dolls Kill (AfterShip for TikTok, Cavalry, Shopify's own wording), 2026-11-02.
        assertEquals("#GOR196861210-R1", ShopifyReturnRefsSupport.returnName("AfterShip Returns created return #GOR196861210-R1."))
        assertEquals("#GOR19495-20010-R1", ShopifyReturnRefsSupport.returnName("AfterShip Returns canceled return #GOR19495-20010-R1."))
        assertEquals("DK577640022111326495-R1", ShopifyReturnRefsSupport.returnName("AfterShip for TikTok created return DK577640022111326495-R1."))
        assertEquals("DK4867492-R1", ShopifyReturnRefsSupport.returnName("Cavalry closed return DK4867492-R1."))
        assertEquals("DK5129406-R1", ShopifyReturnRefsSupport.returnName("Return DK5129406-R1 was closed."))
        assertEquals("DK5129406-R1", ShopifyReturnRefsSupport.returnName("A staff member processed 2 items from return DK5129406-R1."))
        assertNull(ShopifyReturnRefsSupport.returnName("A refund was created."))
        assertNull(ShopifyReturnRefsSupport.returnName(null))
    }

    @Test
    void aDollsKillCloseWithNoLineItemsMatchesByItsUnprefixedName() {
        Map created = event("1", "return_created", "7327623053569", "2026-10-29T07:36:05Z", ["49829642371"])
        created.message = "AfterShip for TikTok created return DK5129406-R1."
        Map closed = event("2", "return_closed", "7327623053569", "2026-10-29T09:00:00Z", [])
        closed.message = "Return DK5129406-R1 was closed."

        assertEquals("CLOSED", ((Map) ((List) rebuild([created], [closed]).records)[0]).returnStatusFromEvents)
    }

    @Test
    void theReturnNameIsReadThroughALinkInTheMessage() {
        Map created = event("1", "return_created", "6322769625219", "2026-10-29T19:13:34Z", ["49829642371"])
        created.message = 'AfterShip Returns created return <a href="https://x.myshopify.com/admin/orders/1/returns/2">#GOR195405111-R1</a>.'
        Map closed = event("2", "return_closed", "6322769625219", "2026-10-29T19:14:07Z", [])
        closed.message = 'AfterShip Returns closed return <a href="https://x.myshopify.com/admin/orders/1/returns/2">#GOR195405111-R1</a>.'

        Map result = rebuild([created], [closed])

        assertEquals("CLOSED", ((Map) ((List) result.records)[0]).returnStatusFromEvents)
    }

    @Test
    void aReturnOnAnOrderShopifyWillNotReturnIsRebuiltFromItsEventInsteadOfDropped() {
        List<String> documents = []
        Closure executor = unreadableOrderExecutor([
                event("301523693011075", "return_created", "6872256348291", "2026-10-16T23:34:50Z", ["49143316611"]),
                event("301523699335299", "refund_created", "6872256348291", "2026-10-16T23:34:57Z"),
        ], ["49143316611": "15542749593731"], documents)

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-10-16T00:00:00Z", "2026-10-17T00:00:00Z", [:], executor)

        assertEquals(["events", "nodes", "returnLineItems", "lifecycleEvents"], documents)
        assertEquals(1, result.recordCount, "one RETURN row per return_created event: ${result.records}")
        Map row = (Map) ((List) result.records)[0]
        assertEquals("301523693011075", row.refundOrReturnId, "keyed by the event: no refund or return id is reachable")
        assertEquals("RETURN", row.refundOrReturnType)
        assertEquals("6872256348291", row.orderId)
        assertEquals("2026-10-16T23:34:50Z", row.createdAt)
        assertEquals("15542749593731", row.lineIds)
        assertEquals(false, row.orderReadable)
        assertFalse(row.containsKey("orderCancelledAt"),
                "unknown, not 'not cancelled': absent keeps the cancellation fallback lookup in play")
        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(1, filters.unreadableOrderCount)
        assertEquals(1, filters.unreadableOrderReturnRows)
        assertEquals(0, filters.unreadableOrderRefundOnlyCount)
        assertTrue(((List) result.warnings).any { it.toString().contains("60-day order read limit") }, "${result.warnings}")
    }

    /**
     * OC128 (I3 conservation): every in-window refund event on an order past the read limit is counted, the ones beside a
     * rebuilt return too, and an event with no parseable createdAt is kept with the readable path's warning, not dropped.
     */
    @Test
    void everyUncheckedRefundOnAnUnreadableOrderIsCountedAndNoEventIsDroppedSilently() {
        Closure executor = unreadableOrderExecutor([
                event("501", "return_created", "6000000000002", "2026-10-16T09:00:00Z", ["49829642371"], "#R1"),
                event("502", "refund_created", "6000000000002", "2026-10-16T10:00:00Z"),   // beside a rebuilt return
                event("503", "refund_created", "6000000000003", "2026-10-16T11:00:00Z"),   // refund-only order
                event("504", "return_created", "6000000000004", "not a time", ["49143316611"], "#R2"),
        ], ["49829642371": "14872976228483", "49143316611": "15542749593731"])

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-10-16T00:00:00Z", "2026-10-17T00:00:00Z", [:], executor)

        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(2, filters.unreadableOrderRefundEventsUnchecked, filters.toString())
        assertEquals(1, filters.unreadableOrderRefundOnlyCount)
        assertEquals(["501", "504"], ((List) result.records).collect { ((Map) it).refundOrReturnId }.sort(),
                "the event with no parseable createdAt is kept, as on the readable path")
        assertTrue(((List) result.warnings).any { it.toString().contains("Order 6000000000004 event 504 has no parseable createdAt") },
                result.warnings.toString())
        assertTrue(((List) result.warnings).any { it.toString().contains("1 refund(s) on them were not checked") },
                result.warnings.toString())
    }

    /** OC126 (I4): Shopify saying "more pages" with no cursor fails the read; it never passes as the whole window. */
    @Test
    void anEventScanThatCannotContinueFailsInsteadOfPassingPartial() {
        Closure executor = { Map cfg, String doc, Map vars, Map opts ->
            if (doc.contains("events(")) {
                return [ok: true, data: [events: [
                        nodes   : [[action: "refund_created", subjectType: "Order", subjectId: "gid://shopify/Order/111"]],
                        pageInfo: [hasNextPage: true, endCursor: null]]]]
            }
            return [ok: true, data: [nodes: [orderNode("111", ["gid://shopify/Refund/1"], [])]]]
        }

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-05-01T00:00:00Z", "2026-05-02T00:00:00Z", [:], executor)

        assertEquals([], result.records)
        assertEquals(false, result.dataAvailable)
        assertTrue(((List) result.errors).any { it.toString().contains("gave no cursor after page 1") }, result.errors.toString())
    }

    @Test
    void anUnreadableOrderWithOnlyARefundIsCountedAndNamedRatherThanSilentlySkipped() {
        Closure executor = unreadableOrderExecutor([
                event("401", "refund_created", "6000000000001", "2026-10-16T10:00:00Z"),
        ], [:])

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-10-16T00:00:00Z", "2026-10-17T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount)
        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(1, filters.unreadableOrderCount)
        assertEquals(1, filters.unreadableOrderRefundOnlyCount)
        assertTrue(((List) result.warnings).any { it.toString().contains("6000000000001") },
                "the order must be named so someone can look: ${result.warnings}")
    }

    @Test
    void anOutOfWindowReturnEventOnAnUnreadableOrderIsNotRebuilt() {
        // Discovery is windowed already; this guards the rebuild's own window, which must match inWindow's.
        Closure executor = unreadableOrderExecutor([
                event("501", "return_created", "6000000000002", "2026-10-17T00:00:00Z", ["1"]),
        ], ["1": "2"])

        Map result = ShopifyReturnRefsSupport.extractReturnRefs(authConfig(),
                "2026-10-16T00:00:00Z", "2026-10-17T00:00:00Z", [:], executor)

        assertEquals(0, result.recordCount, "windowEnd is exclusive")
    }

    @Test
    void theUnreadableCountsAreAlwaysPresentEvenWhenEveryOrderWasReadable() {
        Map result = extractOne(orderNode("333", ["gid://shopify/Refund/1"], []))

        Map filters = (Map) ((Map) result.requestMetadata).filters
        assertEquals(0, filters.unreadableOrderCount)
        assertEquals(0, filters.unreadableOrderReturnRows)
        assertEquals(0, filters.unreadableOrderRefundOnlyCount)
        assertEquals(0, filters.unreadableOrderCanceledReturnsSuppressed)
        assertEquals([], result.warnings)
    }
}
