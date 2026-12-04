package shopify.reconciliation.automation

import shopify.graphql.ShopifyGraphqlTransport
import shopify.graphql.ShopifyNestedPages

import java.time.Instant

import static darpan.common.ValueSupport.normalize

/**
 * DAR-BE-137. One record per Shopify order with a return COMPLETED (status CLOSED, closedAt inside the window), for a
 * tenant whose returns all happen in Shopify and only need to be reflected in NetSuite (Dolls Kill): a completed return
 * that was refunded must have a refunded RMA, and a completed exchange must have its exchange sales order.
 *
 * <p>Selected by the SHOPIFY_RETURN_REFS extract option {@code completedReturns}: "refunded" keeps orders with a
 * completed return that has a refund, "exchanged" orders with a completed return that has exchange items. An exchange
 * with no refund is therefore only ever held to the exchange check.</p>
 *
 * <p>"orderRefunded" (DAR-CLIENT-005) keeps orders with a completed return that was refunded, whether the refund is
 * linked to the return or only made on the order on or after the return was created: RAILS's returns app (Loop) closes
 * the Shopify Return and refunds the order without linking the two, so "refunded" would never see its returns.</p>
 *
 * <p>Each row also says how much of the ORDER'S OWN lines Shopify has not fulfilled (originalUnfulfilledQuantity), leaving
 * out the lines an exchange added: an exchange reaches NetSuite only once its original order is fulfilled, so that is
 * the first thing to look at when an exchange is missing there. Order-level fulfillment status cannot answer it, since
 * the exchange's own new lines keep the order "partially fulfilled" until they ship.</p>
 *
 * <p>Same net as ShopifyExchangeSweepSupport: orders updated since the window start that have a return, no upper bound
 * (a later, unrelated edit must not hide an earlier completion); the window itself is applied to each return's own
 * closedAt here.</p>
 */
class ShopifyCompletedReturnsSupport {

    static final String REFUNDED = "refunded"
    static final String EXCHANGED = "exchanged"
    /** DAR-BE-441: one row per completed exchange return, not per order, numbered as HotWax names its EXC- order. */
    static final String EXCHANGED_EACH = "exchangedEach"
    /** Return statuses that never become an exchange order, so they take no exchange number. */
    private static final Set<String> NOT_EXCHANGES = ["CANCELED", "DECLINED"] as Set<String>
    static final String ORDER_REFUNDED = "orderRefunded"
    static final int ORDER_REFUNDS_PER_ORDER = 20
    static final int PAGE_SIZE = 50
    static final int RETURNS_PER_ORDER = 20
    static final int LINES_PER_ORDER = 100
    static final int EXCHANGE_ITEMS_PER_RETURN = 20
    private static final String CLOSED = "CLOSED"

    private static final String QUERY = '''query DarpanShopifyCompletedReturns($first: Int!, $after: String, $query: String, $returnsFirst: Int!, $linesFirst: Int!, $exchangeItemsFirst: Int!) {
  orders(first: $first, after: $after, query: $query, sortKey: UPDATED_AT) {
    pageInfo { hasNextPage endCursor }
    nodes {
      legacyResourceId
      name
      createdAt
      displayFinancialStatus
      displayFulfillmentStatus
      totalPriceSet { shopMoney { amount currencyCode } }
      totalRefundedSet { shopMoney { amount currencyCode } }
      lineItems(first: $linesFirst) { pageInfo { hasNextPage endCursor } nodes { id unfulfilledQuantity } }
      returns(first: $returnsFirst) {
        pageInfo { hasNextPage endCursor }
        nodes {
          id
          status
          closedAt
          refunds(first: 1) { nodes { id } }
          exchangeLineItems(first: $exchangeItemsFirst) { pageInfo { hasNextPage endCursor } nodes { id lineItems { id } } }
        }
      }
    }
  }
}'''

    /** orderRefunded's document: the same read plus each return's creation time and the order's own refunds. */
    private static final String ORDER_REFUNDED_QUERY = QUERY
            .replace('$exchangeItemsFirst: Int!) {', '$exchangeItemsFirst: Int!, $orderRefundsFirst: Int!) {')
            .replace("      name\n", "      name\n      refunds(first: \$orderRefundsFirst) { createdAt }\n")
            .replace("          status\n", "          status\n          createdAt\n")

    static Map<String, Object> extract(Map authConfig, String completedReturns, long windowStartMillis, long windowEndMillis,
                                       Map options = [:], Closure executor = null) {
        String kind = [REFUNDED, EXCHANGED, EXCHANGED_EACH, ORDER_REFUNDED].find { it.equalsIgnoreCase(normalize(completedReturns) ?: "") }
        if (!kind) {
            return [records: [], errors: ["completedReturns is '${REFUNDED}', '${EXCHANGED}', '${EXCHANGED_EACH}' or '${ORDER_REFUNDED}', got: ${completedReturns}".toString()],
                    warnings: [], requestMetadata: [:]]
        }
        Closure exec = executor ?: { Map cfg, String document, Map variables, Map opts ->
            ShopifyGraphqlTransport.execute(cfg, document, variables, opts)
        }
        Map transportOptions = [connectTimeoutMillis: options?.connectTimeoutMillis, readTimeoutMillis: options?.readTimeoutMillis,
                                maxAttempts         : options?.maxAttempts]
        // DRP-191: a read by key (an audit re-checking its open findings) searches those order ids instead of the window
        // net; everything after the search, the closedAt window included, is the same. No keys reads nothing.
        boolean byKey = options?.lookupIds instanceof List
        List<String> lookupIds = byKey ? ((List) options.lookupIds).collect { normalize(it) }.findAll { it }.unique() as List<String> : []
        // The ids are joined into Shopify's search syntax, so anything but digits could change the search (as the orders
        // read's idList filter, ShopifyGraphqlQueryBuilder): the whole read is refused before Shopify is asked.
        List<String> notIds = lookupIds.findAll { !(it ==~ /\d+/) }
        if (notIds) {
            return [records: [], warnings: [], requestMetadata: [:],
                    errors : ["Shopify completed returns can be read by order id (digits) only, not by: ${notIds.join(', ')}".toString()]]
        }
        List<String> searches = byKey
                ? ShopifyExtractSupport.lookupIdChunks(lookupIds)
                    .collect { List<String> chunk -> "(${chunk.collect { "id:${it}" }.join(" OR ")}) AND -return_status:no_return".toString() }
                : ["updated_at:>='${Instant.ofEpochMilli(windowStartMillis)}' AND -return_status:no_return".toString()]

        List<Map<String, Object>> records = []
        List<String> warnings = []
        Map<String, Integer> nested = [calls: 0]
        int pages = 0
        int pageSize = PAGE_SIZE
        for (String search : searches) {
            Set<String> cursors = new HashSet<String>()
            String after = null
            while (true) {
                pages++
                Map variables = [first: pageSize, after: after, query: search, returnsFirst: RETURNS_PER_ORDER,
                                 linesFirst: LINES_PER_ORDER, exchangeItemsFirst: EXCHANGE_ITEMS_PER_RETURN]
                if (kind == ORDER_REFUNDED) variables.orderRefundsFirst = ORDER_REFUNDS_PER_ORDER
                Map result = (Map) exec(authConfig, kind == ORDER_REFUNDED ? ORDER_REFUNDED_QUERY : QUERY, variables, transportOptions)
                // Each order asks for its lines, returns and exchange items, so a page can cost more than Shopify allows
                // in one query. That refusal is not a failure: the same page is asked again with half as many orders.
                if (result?.ok != true && pageSize > 1 && overCostLimit(result)) {
                    pageSize = Math.max(1, (int) (pageSize / 2))
                    pages--
                    continue
                }
                if (result?.ok != true) {
                    return [records: [], warnings: warnings, requestMetadata: [:],
                            errors : ((result?.errors ?: ["Shopify completed-returns read failed."]) as List).collect { it.toString() }]
                }
                Map orders = (Map) (((Map) (result.data ?: [:])).get("orders") ?: [:])
                for (Object node : (List) (orders.get("nodes") ?: [])) {
                    String unread = readWhole(exec, authConfig, transportOptions, (Map) node, kind, nested)
                    if (unread) return [records: [], warnings: warnings, requestMetadata: [:], errors: [unread]]
                }
                ((List) (orders.get("nodes") ?: [])).each { Object node ->
                    if (kind == EXCHANGED_EACH) {
                        records.addAll(toExchangeRecords((Map) node, windowStartMillis, windowEndMillis, warnings))
                        return
                    }
                    Map record = toRecord((Map) node, kind, windowStartMillis, windowEndMillis, warnings)
                    if (record) records.add(record)
                }
                Map pageInfo = (Map) (orders.get("pageInfo") ?: [:])
                if (pageInfo.get("hasNextPage") != true) break
                // DAR-BE-447 (5): every page is read; a cursor that does not move fails the read, never a quiet stop.
                String next = normalize(pageInfo.get("endCursor"))
                if (!next || !cursors.add(next)) {
                    return [records: [], warnings: warnings, requestMetadata: [:],
                            errors : ["Shopify said there are more orders but gave no new cursor, so completed returns were not checked."]]
                }
                after = next
            }
        }
        return [records: records, errors: [], warnings: warnings,
                requestMetadata: [completedReturns: kind, ordersPages: pages, ordersPageSize: pageSize,
                                  (byKey ? "searches" : "search"): (byKey ? searches : searches[0]),
                                  nestedCalls: nested.calls]]
    }

    /** Shopify's most a plain list (Order.refunds, which has no cursor) gives in one ask. */
    static final int SHOPIFY_MOST = 250

    /**
     * DAR-BE-447 (5): fills the order's lines, returns and each return's exchange items to the end, and its refunds to
     * Shopify's most, in place; null when the order is whole, else why it could not be read whole (the read then fails).
     */
    private static String readWhole(Closure exec, Map authConfig, Map transportOptions, Map order, String kind, Map<String, Integer> nested) {
        String orderId = normalize(order?.get("legacyResourceId"))
        if (!orderId) return null
        String orderGid = "gid://shopify/Order/${orderId}".toString()
        String returnSelection = "id status closedAt ${kind == ORDER_REFUNDED ? 'createdAt ' : ''}refunds(first: 1) { nodes { id } } " +
                "exchangeLineItems(first: ${EXCHANGE_ITEMS_PER_RETURN}) { pageInfo { hasNextPage endCursor } nodes { id lineItems { id } } }"
        Closure<String> fill = { Map owner, String ownerGid, String typeName, String field, String selection, String what ->
            Object connection = owner.get(field)
            if (!ShopifyNestedPages.hasMore(connection)) return null
            Map more = ShopifyNestedPages.rest(exec, authConfig, transportOptions, ownerGid, typeName, field, selection,
                    ShopifyNestedPages.endCursor(connection))
            nested.calls += ((more.calls ?: 0) as int)
            if (more.ok != true) {
                return "Shopify did not give the rest of order ${orderId}'s ${what}, so completed returns were not checked: ${((List) more.errors).join('; ')}".toString()
            }
            ((List) ((Map) connection).get("nodes")).addAll((List) more.nodes)
            ((Map) connection).put("pageInfo", [hasNextPage: false])
            return null
        }
        String why = fill(order, orderGid, "Order", "lineItems", "id unfulfilledQuantity", "lines") ?:
                fill(order, orderGid, "Order", "returns", returnSelection, "returns")
        if (why) return why
        for (Object ret : (List) (((Map) (order.get("returns") ?: [:])).get("nodes") ?: [])) {
            String returnGid = normalize(((Map) ret).get("id"))
            why = returnGid ? fill((Map) ret, returnGid, "Return", "exchangeLineItems", "id lineItems { id }", "exchange items") : null
            if (why) return why
        }
        if (kind == ORDER_REFUNDED && ((List) (order.get("refunds") ?: [])).size() >= ORDER_REFUNDS_PER_ORDER) {
            nested.calls += 1
            Map answer = (Map) exec(authConfig, ORDER_REFUNDS_QUERY, [id: orderGid, first: SHOPIFY_MOST], transportOptions)
            Object refunds = answer?.ok == true ? ((Map) (((Map) (answer.data ?: [:])).get("node") ?: [:])).get("refunds") : null
            if (!(refunds instanceof List)) {
                return "Shopify did not give order ${orderId}'s refunds, so completed returns were not checked: ${((answer?.errors ?: ['no answer']) as List).join('; ')}".toString()
            }
            if (((List) refunds).size() >= SHOPIFY_MOST) {
                return "Order ${orderId} has ${SHOPIFY_MOST} refunds or more, the most Shopify gives in one list, so completed returns were not checked.".toString()
            }
            order.put("refunds", refunds)
        }
        return null
    }

    private static final String ORDER_REFUNDS_QUERY = '''query DarpanOrderRefunds($id: ID!, $first: Int!) {
  node(id: $id) { ... on Order { refunds(first: $first) { createdAt } } }
}'''

    /** Shopify's single-query cost refusal: "Query cost is N, which exceeds the single query max cost limit (M)." */
    private static boolean overCostLimit(Map result) {
        List<String> messages = ((List) (result?.graphqlErrors ?: result?.errors ?: [])).collect { it.toString().toLowerCase() }
        return messages.any { it.contains("max cost") || it.contains("max_cost_exceeded") }
    }

    /** The order's record when it has a matching return completed in [start, end); null otherwise. */
    static Map<String, Object> toRecord(Map order, String kind, long windowStartMillis, long windowEndMillis, List<String> warnings) {
        String orderId = normalize(order?.get("legacyResourceId"))
        if (!orderId) return null
        List returns = (List) (((Map) (order.get("returns") ?: [:])).get("nodes") ?: [])
        List<Map> matched = returns.findAll { Object raw ->
            Map ret = (Map) raw
            Long closedAt = millis(ret.get("closedAt"))
            boolean completed = normalize(ret.get("status")) == CLOSED && closedAt != null &&
                    closedAt >= windowStartMillis && closedAt < windowEndMillis
            if (!completed) return false
            if (kind == ORDER_REFUNDED) return hasNode(ret.get("refunds")) || orderRefundedSince(order, millis(ret.get("createdAt")))
            return hasNode(ret.get(kind == REFUNDED ? "refunds" : "exchangeLineItems"))
        } as List<Map>
        if (!matched) return null
        // DAR-BE-359 (Aditi: "why is it mostly dashes"): what a finding needs to say what happened, from this same read,
        // under the names the audit's record facts already know (orderDate, displayFinancialStatus, totalPrice).
        Map total = shopMoney(order.get("totalPriceSet"))
        return [orderId                    : orderId,
                orderName                  : normalize(order.get("name"))?.replaceFirst(/^#/, ""),
                orderDate                  : normalize(order.get("createdAt")),
                displayFinancialStatus     : normalize(order.get("displayFinancialStatus")),
                displayFulfillmentStatus   : normalize(order.get("displayFulfillmentStatus")),
                totalPrice                 : total?.amount,
                currencyCode               : total?.currencyCode,
                totalRefunded              : shopMoney(order.get("totalRefundedSet"))?.amount,
                returnIds                  : matched.collect { bareId(it.get("id")) }.join(","),
                returnCount                : matched.size(),
                closedAt                   : matched.collect { normalize(it.get("closedAt")) }.max(),
                originalUnfulfilledQuantity: originalUnfulfilledQuantity(order, returns, orderId, warnings)] as Map<String, Object>
    }

    /**
     * DAR-BE-441. One row per exchange return completed in [start, end), so an order exchanged more than once is checked
     * exchange by exchange (Dolls Kill RS_100007 keyed one row per order, and a second exchange's missing NetSuite order
     * hid behind the first). Each row is the order's "exchanged" row with its own returnId, closedAt and exchangeNumber:
     * the return's place among ALL the order's exchange returns (exchange items, not cancelled or declined), oldest
     * (lowest id) first, so a first exchange not completed in the window still takes number 1. exchangeOrderName is the
     * NetSuite exchange order HotWax names for it, EXC-<orderName>-<n> (5 of 5 traced on Dolls Kill, 2026-12-01).
     */
    static List<Map<String, Object>> toExchangeRecords(Map order, long windowStartMillis, long windowEndMillis, List<String> warnings) {
        Map<String, Object> base = toRecord(order, EXCHANGED, windowStartMillis, windowEndMillis, warnings)
        if (base == null) return []
        List returns = (List) (((Map) (order.get("returns") ?: [:])).get("nodes") ?: [])
        List<Map> exchanges = returns.findAll { Object raw ->
            Map ret = (Map) raw
            hasNode(ret.get("exchangeLineItems")) && !NOT_EXCHANGES.contains(normalize(ret.get("status"))) && bareId(ret.get("id"))
        }.sort { Map ret -> new BigInteger(bareId(ret.get("id")).replaceAll(/\D/, "") ?: "0") } as List<Map>
        return exchanges.withIndex().findAll { Map ret, int i ->
            Long closedAt = millis(ret.get("closedAt"))
            normalize(ret.get("status")) == CLOSED && closedAt != null && closedAt >= windowStartMillis && closedAt < windowEndMillis
        }.collect { Map ret, int i ->
            String returnId = bareId(ret.get("id"))
            base + [returnId         : returnId,
                    returnIds        : returnId,
                    returnCount      : 1,
                    closedAt         : normalize(ret.get("closedAt")),
                    exchangeNumber   : i + 1,
                    exchangeOrderName: "EXC-${base.orderName}-${i + 1}".toString()] as Map<String, Object>
        }
    }

    /** Unfulfilled quantity on the order's lines, leaving out every line an exchange (of any return) added. */
    static int originalUnfulfilledQuantity(Map order, List returns, String orderId, List<String> warnings) {
        Set<String> exchangeLineIds = [] as Set
        returns.each { Object ret ->
            List items = (List) (((Map) (((Map) ret).get("exchangeLineItems") ?: [:])).get("nodes") ?: [])
            items.each { Object item -> ((List) (((Map) item).get("lineItems") ?: [])).each { exchangeLineIds.add(normalize(((Map) it).get("id"))) } }
        }
        List lines = (List) (((Map) (order.get("lineItems") ?: [:])).get("nodes") ?: [])
        return (int) lines.findAll { !exchangeLineIds.contains(normalize(((Map) it).get("id"))) }
                .sum(0) { Object line -> (((Map) line).get("unfulfilledQuantity") ?: 0) as int }
    }

    /** True when the order carries a refund made on or after the return was created (any refund when that is unknown). */
    private static boolean orderRefundedSince(Map order, Long returnCreatedMillis) {
        return ((List) (order?.get("refunds") ?: [])).any { Object refund ->
            Long at = millis(((Map) refund).get("createdAt"))
            at != null && (returnCreatedMillis == null || at >= returnCreatedMillis)
        }
    }

    /** A MoneyBag's shop-currency amount and code; null when the read gave none. */
    private static Map shopMoney(Object bag) {
        Object money = bag instanceof Map ? ((Map) bag).get("shopMoney") : null
        String amount = money instanceof Map ? normalize(((Map) money).get("amount")) : null
        return amount ? [amount: amount, currencyCode: normalize(((Map) money).get("currencyCode"))] : null
    }

    private static boolean hasNode(Object connection) {
        return connection instanceof Map && ((List) (((Map) connection).get("nodes") ?: [])).size() > 0
    }

    private static Long millis(Object iso) {
        String text = normalize(iso)
        if (!text) return null
        try {
            return Instant.parse(text).toEpochMilli()
        } catch (Exception ignored) {
            return null
        }
    }

    private static String bareId(Object gid) {
        String text = normalize(gid)
        return text?.substring(text.lastIndexOf("/") + 1)
    }
}
