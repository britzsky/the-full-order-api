package com.example.demo.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.example.demo.mapper.OrderChangeMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 주문내역관리(2026-12-18 사용자 요청): 이미 보낸 주문의 수량을 고치거나 필요 없는 품목을 취소하면 공급사에 바로(주문변경) 보낸다.
 * <ul>
 * <li>웰스토리: 같은 주문 API(payer-soldto-order)에 dataHeader.ordStatus=U, 품목 ordItemStatus=U(수량)/D(삭제). 웰스토리가 주문을 확정(confirmYn=Y,
 * 마감)하면 수정·삭제가 안 되므로 보내기 전에 주문목록 조회로 확인한다.</li>
 * <li>아워홈: 같은 주문 API(setOrderList)에 crud=U(수량)/D(삭제, 수량 "0"), ordKeyVal·ordSeq(아워홈 주문키)는 보내기 직전 주문목록 조회로 받는다.</li>
 * </ul>
 * 순서: 검증 → 송수신 로그(SENDING)와 변경 이력(UNKNOWN) 저장 → 공급사 호출 → 이력에 품목별 결과를 채운다. 공급사가 받아들인 품목만 우리 수량을 바꾼다.
 * 이력을 먼저 남기므로(2026-12-28) 응답을 못 받거나 그 뒤 저장이 실패해도 UNKNOWN이 남아 주문 대사가 반영 여부를 확정한다.
 * UNKNOWN이 남은 품목은 다시 보내지 않는다(이중 클릭 포함) — 주문 대사로 먼저 확인한다.
 * 입고·결품·검수완료한 품목/발주서, 지난 납품일은 바꾸지 않는다.
 */
@Service
public class OrderChangeService {
	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OrderChangeService.class);
	static final String WELSTORY_ORDER = "/fdapi/service/payer-soldto-order";
	static final String WELSTORY_ORDER_LIST = "/fdapi/service/payer-order-list";
	private static final Set<String> CHANGEABLE_ORDERS = Set.of("ORDERED", "CONFIRMED", "PARTIAL_FAILED");
	private static final Set<String> CHANGEABLE_ITEMS = Set.of("ORDERED", "CONFIRMED");

	private final OrderChangeMapper mapper;
	private final OrderWorkflowService workflow;
	private final WelstoryItemLookupService welstory;
	private final OurhomeSiteService ourhome;
	private final ObjectMapper json;
	private final TransactionTemplate tx;
	private final Supplier<LocalDate> today;

	@Autowired
	public OrderChangeService(OrderChangeMapper mapper, OrderWorkflowService workflow, WelstoryItemLookupService welstory,
			OurhomeSiteService ourhome, ObjectMapper json, PlatformTransactionManager manager) {
		this(mapper, workflow, welstory, ourhome, json, manager, () -> LocalDate.now(ZoneId.of("Asia/Seoul")));
	}

	OrderChangeService(OrderChangeMapper mapper, OrderWorkflowService workflow, WelstoryItemLookupService welstory,
			OurhomeSiteService ourhome, ObjectMapper json, PlatformTransactionManager manager, Supplier<LocalDate> today) {
		this.mapper = mapper;
		this.workflow = workflow;
		this.welstory = welstory;
		this.ourhome = ourhome;
		this.json = json;
		this.tx = new TransactionTemplate(manager);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.today = today;
	}

	/** 주문내역: 납품일 기간의 발주서(품목 포함) + 품목 변경 이력 */
	public Map<String, Object> history(Map<String, Object> input) {
		Map<String, Object> p = new LinkedHashMap<>(input);
		OrderWorkflowService.required(p, "account_id");
		for (String field : List.of("delivery_from", "delivery_to"))
			if (!text(p.get(field)).isBlank())
				LocalDate.parse(text(p.get(field)));
		p.putIfAbsent("limit", 200);
		Map<String, Object> listed = workflow.list(p);
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> orders = (List<Map<String, Object>>) listed.get("orders");
		Map<String, List<Map<String, Object>>> changes = new HashMap<>();
		if (!orders.isEmpty()) {
			Map<String, Object> q = new HashMap<>();
			q.put("account_id", p.get("account_id"));
			q.put("purchase_order_ids", orders.stream().map(o -> o.get("purchase_order_id")).toList());
			for (Map<String, Object> change : mapper.itemChanges(q))
				changes.computeIfAbsent(text(change.get("purchase_order_id")), k -> new ArrayList<>()).add(change);
		}
		LocalDate now = today.get();
		for (Map<String, Object> order : orders) {
			order.put("changes", changes.getOrDefault(text(order.get("purchase_order_id")), List.of()));
			order.put("changeable", changeBlock(order, now) == null);
			order.put("change_block_reason", changeBlock(order, now));
		}
		return Map.of("orders", orders, "today", now.toString());
	}

	/**
	 * 수량 변경·품목 취소를 공급사에 보낸다. body: account_id, purchase_order_id, user_id, changes:[{client_ord_item, order_qty}] (order_qty 0 = 취소)
	 */
	public Map<String, Object> change(JsonNode body) {
		String account = OrderWorkflowService.required(body, "account_id");
		String orderId = OrderWorkflowService.required(body, "purchase_order_id");
		String user = body.path("user_id").asText("");
		JsonNode requested = body.path("changes");
		if (!requested.isArray() || requested.isEmpty())
			throw new IllegalArgumentException("바꿀 품목을 골라 주세요.");

		Map<String, Object> key = new HashMap<>();
		key.put("account_id", account);
		key.put("purchase_order_id", orderId);
		// 1) 검증(잠금 안에서 현재 값으로)
		Plan plan = tx.execute(s -> plan(key, requested));
		// 2) 요청 만들기 — 아워홈은 주문키를, 웰스토리는 마감 여부를 공급사에서 바로 확인
		ObjectNode request = plan.ourhome ? ourhomeRequest(plan) : welstoryRequest(plan);
		String correlation = "CHANGE|" + orderId + "|" + UUID.randomUUID();
		Map<String, Object> exchange = new HashMap<>();
		exchange.put("supplier_id", plan.order.get("supplier_id"));
		exchange.put("correlation_id", correlation);
		exchange.put("request_payload", request.toString());
		tx.executeWithoutResult(s -> reserve(key, requested, plan, exchange, user));
		// 3) 공급사 호출
		JsonNode response;
		try {
			response = plan.ourhome ? ourhome.submitOrder(request) : welstory.call(WELSTORY_ORDER, request);
		} catch (RuntimeException e) {
			String message = "공급사 응답을 확인하지 못했습니다. 다시 보내기 전에 발주서·입고 화면에서 '주문 대사'로 반영 여부를 확인하세요.";
			return recordSafely(plan, exchange, null, Map.of(), "UNKNOWN", message);
		}
		// 4) 품목별 결과
		Map<String, LineResult> results = plan.ourhome ? ourhomeResults(plan, response) : welstoryResults(plan, response);
		String top = plan.ourhome ? response.path("rtnMsg").asText("") : response.path("dataBody").path("resMsg").asText("");
		return recordSafely(plan, exchange, response, results, null, top);
	}

	/** 보내기 직전: 다시 잠그고 그 사이 바뀐 것이 없는지 확인한 뒤 송수신 로그와 UNKNOWN 이력을 남긴다. 같은 품목의 두 번째 요청은 여기서 막힌다 */
	private void reserve(Map<String, Object> key, JsonNode requested, Plan plan, Map<String, Object> exchange, String user) {
		Plan now = plan(key, requested);
		boolean same = now.lines.size() == plan.lines.size();
		for (int i = 0; same && i < plan.lines.size(); i++)
			same = now.lines.get(i).no.equals(plan.lines.get(i).no) && now.lines.get(i).before.compareTo(plan.lines.get(i).before) == 0;
		if (!same)
			throw new IllegalArgumentException("그 사이 주문이 바뀌었습니다. 다시 조회한 뒤 변경해 주세요.");
		mapper.insertExchange(exchange);
		for (Line line : plan.lines) {
			Map<String, Object> p = changeRow(plan, line);
			p.put("change_status", "UNKNOWN");
			p.put("supplier_result_code", null);
			p.put("supplier_message", "공급사 결과를 아직 확인하지 못했습니다. 주문 대사로 확인하세요.");
			p.put("correlation_id", exchange.get("correlation_id"));
			p.put("user_id", user);
			mapper.insertItemChange(p);
			plan.changeIds.put(line.no, p.get("change_id"));
		}
	}

	private static Map<String, Object> changeRow(Plan plan, Line line) {
		Map<String, Object> p = new HashMap<>();
		p.put("purchase_order_id", plan.order.get("purchase_order_id"));
		p.put("client_ord_item", line.no);
		p.put("account_id", plan.order.get("account_id"));
		p.put("change_type", line.type);
		p.put("before_qty", line.before);
		p.put("after_qty", line.after);
		p.put("order_unit", text(line.item.get("order_unit")));
		return p;
	}

	/** 보낸 뒤 저장이 실패해도 오류로 끝내지 않는다 — 공급사에는 반영됐을 수 있으므로 '확인 필요'로 알리고 먼저 남긴 UNKNOWN 이력을 대사가 푼다 */
	private Map<String, Object> recordSafely(Plan plan, Map<String, Object> exchange, JsonNode response, Map<String, LineResult> results,
			String forced, String topMessage) {
		try {
			return record(plan, exchange, response, results, forced, topMessage);
		} catch (RuntimeException e) {
			log.warn("주문 변경 결과 저장 실패 purchase_order_id={} correlation={}: {}", plan.order.get("purchase_order_id"),
					exchange.get("correlation_id"), e.toString());
			String message = "공급사에 보냈지만 결과를 저장하지 못했습니다. 다시 보내지 말고 발주서·입고 화면에서 '주문 대사'로 확인하세요.";
			return withLines(plan, result(plan, 0, 0, plan.lines.size(), message), line -> new LineResult("UNKNOWN", "", message));
		}
	}

	/** 바꿀 수 없는 발주서면 그 이유(화면에 회색으로 보여 준다) */
	static String changeBlock(Map<String, Object> order, LocalDate now) {
		String supplier = text(order.get("supplier_code"));
		if (!Set.of("WELSTORY", "OURHOME").contains(supplier))
			return "이 공급사는 주문변경 연동이 없어요.";
		if (!CHANGEABLE_ORDERS.contains(text(order.get("status"))))
			return switch (text(order.get("status"))) {
				case "SENDING", "UNKNOWN" -> "접수 확인 전이에요. 발주서·입고에서 주문 대사부터 해 주세요.";
				case "RECEIVED", "PARTIAL_RECEIVED" -> "입고한 주문은 바꿀 수 없어요.";
				case "CANCELED" -> "취소한 주문이에요.";
				default -> "바꿀 수 없는 상태예요.";
			};
		if (order.get("inspected_at") != null && !text(order.get("inspected_at")).isBlank())
			return "검수완료한 주문은 바꿀 수 없어요.";
		String day = text(order.get("requested_delivery_date"));
		if (!day.isBlank() && LocalDate.parse(day.substring(0, 10)).isBefore(now))
			return "지난 납품일 주문이에요.";
		return null;
	}

	private Plan plan(Map<String, Object> key, JsonNode requested) {
		Map<String, Object> order = mapper.lockOrder(key);
		if (order == null)
			throw new IllegalArgumentException("발주서를 찾을 수 없습니다.");
		String block = changeBlock(order, today.get());
		if (block != null)
			throw new IllegalArgumentException(block);
		Map<String, Map<String, Object>> items = new LinkedHashMap<>();
		for (Map<String, Object> item : mapper.lockItems(key))
			items.put(text(item.get("client_ord_item")), item);
		Set<String> unresolved = new java.util.HashSet<>(mapper.unresolvedItems(key));
		List<Line> lines = new ArrayList<>();
		Set<String> seen = new java.util.HashSet<>();
		for (JsonNode change : requested) {
			String no = change.path("client_ord_item").asText("").trim();
			Map<String, Object> item = items.get(no);
			if (item == null || !seen.add(no))
				throw new IllegalArgumentException("발주서에 없는 품목이 있습니다: " + no);
			String name = text(item.get("product_name_snapshot")).isBlank() ? text(item.get("supplier_item_code")) : text(item.get("product_name_snapshot"));
			if (!CHANGEABLE_ITEMS.contains(text(item.get("item_status")))
					|| OrderWorkflowService.number(item.get("received_order_qty")).signum() > 0
					|| OrderWorkflowService.number(item.get("shortage_order_qty")).signum() > 0)
				throw new IllegalArgumentException(name + ": 입고·결품·취소한 품목은 바꿀 수 없습니다.");
			if (unresolved.contains(no))
				throw new IllegalArgumentException(name + ": 앞서 보낸 변경의 결과를 아직 확인하지 못했습니다. 잠시 뒤 발주서·입고 화면에서 '주문 대사'를 먼저 해 주세요.");
			BigDecimal before = OrderWorkflowService.number(item.get("order_qty"));
			BigDecimal after;
			try {
				after = new BigDecimal(change.path("order_qty").asText("").trim());
			} catch (NumberFormatException e) {
				throw new IllegalArgumentException(name + ": 수량을 확인해 주세요.");
			}
			if (after.signum() < 0)
				throw new IllegalArgumentException(name + ": 수량을 확인해 주세요.");
			if (after.compareTo(before) == 0)
				continue;
			if (after.signum() > 0)
				validateQuantity(item, after, name);
			lines.add(new Line(item, no, before, after, after.signum() == 0 ? "CANCEL" : "QTY", name));
		}
		if (lines.isEmpty())
			throw new IllegalArgumentException("바뀐 수량이 없습니다.");
		return new Plan(order, lines, "OURHOME".equals(order.get("supplier_code")), new HashMap<>());
	}

	/** 발주 당시 상품 조건(최소수량·발주배수·소수 허용)으로 새 수량을 확인한다 */
	private void validateQuantity(Map<String, Object> item, BigDecimal qty, String name) {
		JsonNode snapshot;
		try {
			snapshot = json.readTree(text(item.get("product_snapshot")).isBlank() ? "{}" : text(item.get("product_snapshot")));
		} catch (Exception e) {
			snapshot = json.createObjectNode();
		}
		JsonNode live = snapshot.path("provider_realtime_product");
		BigDecimal min = decimal(live.path("minQntty").asText(snapshot.path("minimum_order_qty").asText("1")));
		BigDecimal step = decimal(live.path("orderIncrs").asText(snapshot.path("order_increment_qty").asText("1")));
		String dec = live.path("decYN").asText(snapshot.path("decimal_order_allowed").asText("N"));
		try {
			OrderWorkflowService.validateQuantity(qty, min.signum() > 0 ? min : BigDecimal.ONE, step.signum() > 0 ? step : BigDecimal.ONE, dec);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException(name + ": 최소 " + min.stripTrailingZeros().toPlainString() + ", "
					+ step.stripTrailingZeros().toPlainString() + " 단위로 주문해야 합니다" + ("Y".equals(dec) ? "." : "(소수 불가)."));
		}
	}

	private ObjectNode welstoryRequest(Plan plan) {
		String day = text(plan.order.get("requested_delivery_date")).substring(0, 10).replace("-", "");
		String client = text(plan.order.get("client_ord"));
		String soldTo = text(plan.order.get("sold_to"));
		// 마감(confirmYn=Y) 확인: 웰스토리가 확정한 주문은 수정·삭제가 안 된다
		ObjectNode query = json.createObjectNode();
		query.putObject("dataHeader").put("soldTo", soldTo).put("reqDeliveryDate", day).put("clientOrd", client);
		query.putObject("dataBody");
		JsonNode listed;
		try {
			listed = welstory.call(WELSTORY_ORDER_LIST, query);
		} catch (RuntimeException e) {
			throw new IllegalStateException("웰스토리 주문 상태를 확인하지 못했습니다. 잠시 뒤 다시 해 주세요.");
		}
		JsonNode rows = listed.path("dataBody").path("data");
		if (rows.isArray())
			for (JsonNode row : rows) {
				if (!client.equals(row.path("clientOrd").asText(client)))
					continue;
				if ("Y".equals(row.path("confirmYn").asText()))
					throw new IllegalArgumentException("웰스토리가 이미 주문을 확정(마감)해서 바꿀 수 없습니다. 웰스토리 담당자에게 연락해 주세요.");
			}
		ObjectNode request = json.createObjectNode();
		request.putObject("dataHeader").put("clientOrd", client).put("soldTo", soldTo).put("reqDeliveryDate", day)
				.put("ordStatus", "U").put("clientNote", text(plan.order.get("client_note")));
		var details = request.putObject("dataBody").putArray("ordDetail");
		for (Line line : plan.lines)
			details.addObject().put("clientOrd", client).put("clientOrdItem", line.no)
					.put("itemCode", text(line.item.get("supplier_item_code")))
					// 삭제(D)도 수량 칸은 필수라 지금 수량을 그대로 보낸다
					.put("ordQty", (line.cancel() ? line.before : line.after).stripTrailingZeros().toPlainString())
					.put("specialNote", "").put("itemDeliveryDate", day).put("ordItemStatus", line.cancel() ? "D" : "U");
		return request;
	}

	private ObjectNode ourhomeRequest(Plan plan) {
		String day = text(plan.order.get("requested_delivery_date")).substring(0, 10);
		String client = text(plan.order.get("client_ord"));
		var site = ourhome.requireSite(text(plan.order.get("sold_to")));
		// 아워홈 주문키(ordKeyVal·ordSeq)는 수정·삭제에 필수 — 주문목록에서 우리 주문번호(extnOrderKey)·품목순번(extnOrderNo)으로 찾는다
		List<Map<String, String>> listed;
		try {
			listed = ourhome.orders(site.siteCode(), day).orders();
		} catch (RuntimeException e) {
			throw new IllegalStateException("아워홈 주문을 확인하지 못했습니다. 잠시 뒤 다시 해 주세요.");
		}
		ObjectNode request = json.createObjectNode();
		request.put("busiplcd", site.siteCode()).put("headGrpCd", site.headCode()).put("depositDt", day.replace("-", ""))
				.put("userId", site.siteCode()).put("txnMode", "EACH");
		var list = request.putArray("ordList");
		for (Line line : plan.lines) {
			Map<String, String> found = null;
			for (Map<String, String> row : listed)
				if (client.equals(row.get("extnOrderKey")) && line.no.equals(row.get("extnOrderNo")) && !"Y".equals(row.get("delYn")))
					found = row;
			if (found == null || text(found.get("ordKeyVal")).isBlank() || text(found.get("ordSeq")).isBlank())
				throw new IllegalArgumentException(line.name + ": 아워홈 주문에서 이 품목을 찾지 못했습니다. 발주서·입고에서 주문 대사 후 다시 해 주세요.");
			list.addObject().put("crud", line.cancel() ? "D" : "U").put("extnOrderKey", client).put("extnOrderNo", line.no)
					.put("goodcd", text(line.item.get("supplier_item_code")))
					.put("ordQty", line.cancel() ? "0" : line.after.stripTrailingZeros().toPlainString())
					.put("reqSalsUcost", line.cancel() ? "" : OrderWorkflowService.number(line.item.get("unit_price_snapshot")).stripTrailingZeros().toPlainString())
					.put("remark", text(plan.order.get("client_note"))).put("ordKeyVal", text(found.get("ordKeyVal"))).put("ordSeq", text(found.get("ordSeq")));
		}
		return request;
	}

	private static Map<String, LineResult> welstoryResults(Plan plan, JsonNode response) {
		String top = response.path("dataBody").path("resCd").asText("");
		String topMessage = response.path("dataBody").path("resMsg").asText("");
		JsonNode data = response.path("dataBody").path("data");
		Map<String, LineResult> results = new HashMap<>();
		for (Line line : plan.lines) {
			JsonNode match = null;
			if (data.isArray())
				for (JsonNode row : data)
					if (row.path("clientOrdItem").asText("").replaceFirst("^0+(?!$)", "").equals(line.no))
						match = row;
			String code = match == null ? "" : match.path("resCd").asText("");
			boolean lineOk = code.isBlank() || Set.of("S0000", "S").contains(code);
			if ("S0000".equals(top) && lineOk)
				results.put(line.no, new LineResult("APPLIED", code.isBlank() ? top : code, ""));
			else
				results.put(line.no, new LineResult("REJECTED", code.isBlank() ? top : code,
						match == null ? topMessage : match.path("errorMsg").asText(match.path("resMsg").asText(topMessage))));
		}
		return results;
	}

	private static Map<String, LineResult> ourhomeResults(Plan plan, JsonNode response) {
		boolean topOk = response.path("rtnCd").isIntegralNumber() && response.path("rtnCd").asInt() == 0;
		String topMessage = response.path("rtnMsg").asText("");
		JsonNode data = response.path("result").path("data");
		Map<String, LineResult> results = new HashMap<>();
		for (Line line : plan.lines) {
			JsonNode match = null;
			if (data.isArray())
				for (JsonNode row : data)
					if (line.no.equals(row.path("extnOrderNo").asText()))
						match = row;
			if (match != null && match.path("rtnCd").isIntegralNumber() && match.path("rtnCd").asInt() == 0 && topOk)
				results.put(line.no, new LineResult("APPLIED", "0", ""));
			else if (match != null && match.path("rtnCd").isIntegralNumber() && match.path("rtnCd").asInt() < 0)
				results.put(line.no, new LineResult("REJECTED", match.path("rtnCd").asText(), match.path("rtnMsg").asText("아워홈 거절")));
			else if (!topOk && (match == null))
				results.put(line.no, new LineResult("REJECTED", response.path("rtnCd").asText(""), topMessage.isBlank() ? "아워홈 거절" : topMessage));
			else
				results.put(line.no, new LineResult("UNKNOWN", "", "아워홈 처리 결과를 확인하지 못했습니다. 주문 대사로 확인하세요."));
		}
		return results;
	}

	/** 결과를 품목·발주서·이력·송수신 로그에 채운다. forced가 있으면 모든 줄을 그 상태로(응답 없음) */
	private Map<String, Object> record(Plan plan, Map<String, Object> exchange, JsonNode response, Map<String, LineResult> results,
			String forced, String topMessage) {
		int[] counts = new int[3]; // applied, rejected, unknown
		Map<String, LineResult> saved = new HashMap<>();
		tx.executeWithoutResult(s -> {
			mapper.lockOrder(plan.key());
			for (Line line : plan.lines) {
				LineResult r = forced != null ? new LineResult(forced, "", topMessage) : results.getOrDefault(line.no,
						new LineResult("UNKNOWN", "", "공급사 처리 결과를 확인하지 못했습니다."));
				Map<String, Object> p = changeRow(plan, line);
				p.put("change_id", plan.changeIds.get(line.no));
				p.put("supplier_result_code", r.code);
				p.put("supplier_message", r.message.isBlank() ? null : r.message);
				// 보내는 사이 우리 품목이 입고·대사로 바뀌어 적용하지 못하면 반영됐다고 하지 않고 대사에 맡긴다
				if ("APPLIED".equals(r.status) && mapper.applyItemChange(p) == 0) {
					r = new LineResult("UNKNOWN", r.code, "공급사는 받았지만 그 사이 우리 발주 품목 상태가 바뀌어 적용하지 못했습니다. 주문 대사로 확인하세요.");
					p.put("supplier_message", r.message);
				}
				p.put("change_status", r.status);
				counts["APPLIED".equals(r.status) ? 0 : "REJECTED".equals(r.status) ? 1 : 2]++;
				mapper.finishItemChange(p);
				saved.put(line.no, r);
			}
			if (counts[0] > 0)
				mapper.refreshOrder(plan.key());
			exchange.put("response_payload", response == null ? null : response.toString());
			exchange.put("exchange_status", counts[2] > 0 ? "UNKNOWN" : counts[1] == 0 ? "SUCCESS" : counts[0] == 0 ? "FAILED" : "PARTIAL");
			exchange.put("supplier_result_code", response == null ? "UNKNOWN"
					: plan.ourhome ? response.path("rtnCd").asText("") : response.path("dataBody").path("resCd").asText(""));
			exchange.put("supplier_message", topMessage == null || topMessage.isBlank() ? null : topMessage.length() > 500 ? topMessage.substring(0, 500) : topMessage);
			mapper.finishExchange(exchange);
		});
		String message = counts[1] == 0 && counts[2] == 0 ? "공급사에 반영했습니다." : forced != null ? topMessage
				: counts[0] > 0 ? "일부만 반영됐습니다. 품목별 결과를 확인하세요."
				: counts[2] > 0 ? "결과를 확인하지 못한 품목이 있습니다. 주문 대사로 확인하세요." : "공급사가 받아들이지 않았습니다. 품목별 결과를 확인하세요.";
		return withLines(plan, result(plan, counts[0], counts[1], counts[2], message), line -> saved.get(line.no));
	}

	private static Map<String, Object> withLines(Plan plan, Map<String, Object> out, java.util.function.Function<Line, LineResult> results) {
		List<Map<String, Object>> lines = new ArrayList<>();
		for (Line line : plan.lines) {
			LineResult r = results.apply(line);
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("client_ord_item", line.no);
			row.put("product_name", line.name);
			row.put("change_type", line.type);
			row.put("before_qty", line.before);
			row.put("after_qty", line.after);
			row.put("status", r.status);
			row.put("message", r.message);
			lines.add(row);
		}
		out.put("lines", lines);
		return out;
	}

	private static Map<String, Object> result(Plan plan, int applied, int rejected, int unknown, String message) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("purchase_order_id", plan.order.get("purchase_order_id"));
		out.put("applied", applied);
		out.put("rejected", rejected);
		out.put("unknown", unknown);
		out.put("message", message);
		return out;
	}

	private static BigDecimal decimal(String value) {
		try {
			return new BigDecimal(value.trim());
		} catch (RuntimeException e) {
			return BigDecimal.ZERO;
		}
	}

	private static String text(Object value) {
		return value == null ? "" : value.toString();
	}

	record Line(Map<String, Object> item, String no, BigDecimal before, BigDecimal after, String type, String name) {
		boolean cancel() {
			return "CANCEL".equals(type);
		}
	}

	record LineResult(String status, String code, String message) {
	}

	/** changeIds: 보내기 전에 남긴 변경 이력(품목 순번 → change_id) */
	record Plan(Map<String, Object> order, List<Line> lines, boolean ourhome, Map<String, Object> changeIds) {
		Map<String, Object> key() {
			Map<String, Object> key = new HashMap<>();
			key.put("account_id", order.get("account_id"));
			key.put("purchase_order_id", order.get("purchase_order_id"));
			return key;
		}
	}
}
