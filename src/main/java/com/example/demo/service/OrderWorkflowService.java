package com.example.demo.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.example.demo.mapper.OrderWorkflowMapper;
import com.example.demo.mapper.SupplierIntegrationMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 내부 발주를 먼저 확정 저장하고 외부 결과가 불명확한 요청은 재전송하지 않는다. */
@Service
public class OrderWorkflowService {
	private final OrderWorkflowMapper mapper;
	private final SupplierIntegrationMapper catalog;
	private final WelstoryItemLookupService api;
	private final ObjectMapper json;
	private final TransactionTemplate tx;
	private final ShortageProcurementService shortages;
    private OurhomeOrderAdapter ourhome;
    @org.springframework.beans.factory.annotation.Autowired
    public void setOurhome(OurhomeOrderAdapter ourhome) { this.ourhome = ourhome; }
    private MarginRateService margins;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMargins(MarginRateService margins) { this.margins = margins; }

	public OrderWorkflowService(OrderWorkflowMapper mapper, SupplierIntegrationMapper catalog,
			WelstoryItemLookupService api, ObjectMapper json, PlatformTransactionManager manager,
			ShortageProcurementService shortages) {
		this.mapper = mapper;
		this.catalog = catalog;
		this.api = api;
		this.json = json;
		this.shortages = shortages;
		this.tx = new TransactionTemplate(manager);
		this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	public Map<String, Object> list(Map<String, Object> input) {
		Map<String, Object> p = new LinkedHashMap<>(input);
		required(p, "account_id");
		p.put("limit", Math.min(200, Math.max(1, Integer.parseInt(text(p.getOrDefault("limit", 50))))));
		p.put("offset", Math.max(0, Integer.parseInt(text(p.getOrDefault("offset", 0)))));
		for (String field : List.of("date_from", "date_to", "delivery_date"))
			if (!text(p.get(field)).isBlank())
				LocalDate.parse(text(p.get(field)));
		List<Map<String, Object>> orders = mapper.orders(p);
		for (Map<String, Object> order : orders) {
			// 나만의 식재료 주인은 품목 조회에만 쓰고 발주서 응답에는 넣지 않는다
			Map<String, Object> q = new LinkedHashMap<>(order);
			q.put("favorite_owner_type", p.get("favorite_owner_type"));
			q.put("favorite_owner_id", p.get("favorite_owner_id"));
			order.put("items", mapper.items(q));
		}
		return Map.of("orders", orders, "limit", p.get("limit"), "offset", p.get("offset"));
	}

	/** 동일 요청번호는 기존 결과를 반환하며 다른 내용으로 재사용할 수 없다. */
	public Map<String, Object> order(JsonNode payload) {
		JsonNode header = payload.path("order"), items = payload.path("items");
		if (!items.isArray() || items.isEmpty())
			throw new IllegalArgumentException("발주 품목이 필요합니다.");
		String account = required(header, "account_id"), site = required(header, "sold_to");
		String supplier = header.path("supplier_code").asText("WELSTORY");
        if (!Set.of("WELSTORY", "OURHOME").contains(supplier)) throw new IllegalArgumentException("지원하지 않는 공급사입니다.");
        boolean isOurhome = "OURHOME".equals(supplier);
        String requestKey = header.path("request_key").asText("");
		String client = header.path("client_ord").asText("");
		if (!requestKey.isBlank() && !requestKey.matches("[A-Za-z0-9-]{16,64}"))
			throw new IllegalArgumentException("주문 요청키가 올바르지 않습니다.");
		String day = required(header, "req_delivery_date");
		if (!day.matches("\\d{8}"))
			throw new IllegalArgumentException("납품일은 yyyyMMdd 형식이어야 합니다.");
		if (!isOurhome && !site.matches("[A-Za-z0-9]{8}"))
			throw new IllegalArgumentException("웰스토리 사업장 코드는 8자리입니다.");
		if (isOurhome && (requestKey.isBlank() || !site.matches("[A-Za-z0-9]{1,50}")))
            throw new IllegalArgumentException("아워홈 사업장과 주문 요청키를 확인하세요.");
        if (!isOurhome && requestKey.isBlank() && !client.matches("7" + day.substring(2) + site + "[A-Za-z0-9]{2}"))
			throw new IllegalArgumentException("주문번호 형식이 올바르지 않습니다.");
		LocalDate date = LocalDate.parse(day, DateTimeFormatter.BASIC_ISO_DATE);
		String id = UUID
				.nameUUIDFromBytes((account + "|" + supplier + "|" + site + "|" + (requestKey.isBlank() ? client : requestKey))
						.getBytes(StandardCharsets.UTF_8))
				.toString();
		Map<String, Object> p = new LinkedHashMap<>();
		p.put("account_id", account);
		p.put("purchase_order_id", id);
		Map<String, Object> existing = mapper.order(p);
		if (existing != null)
			return existingResult(existing, items, day);
		if (date.isBefore(LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))))
			throw new IllegalArgumentException("지난 납품일로 발주할 수 없습니다.");
		p.put("supplier_code", supplier);
		p.put("sold_to", site);
		p.put("client_ord", isOurhome ? id : client);
		p.put("requested_delivery_date", date.toString());
		p.put("client_note", header.path("client_note").asText(""));
		p.put("user_id", header.path("user_id").asText(""));
		List<Map<String, Object>> rows = new ArrayList<>();
		Set<String> ingredientIds = new HashSet<>();
		BigDecimal total = BigDecimal.ZERO;
		// 현장 화면은 이익율 포함가를 보므로 expected_price가 판매가일 수 있다(SalePriceResponseAdvice)
		MarginRateService.Rates expectedRates = margins == null ? MarginRateService.Rates.NONE : margins.forAccount(account);
		for (JsonNode item : items) {
			String code = item.hasNonNull("supplier_item_code") ? required(item, "supplier_item_code") : required(item, "welstory_item_code");
			Map<String, Object> query = new LinkedHashMap<>();
			query.put("account_id", account);
			query.put("delivery_date", date.toString());
			query.put("price_at", date.toString());
			query.put("external_site_code", site);
			query.put("supplier_code", supplier);
			query.put("supplier_item_code", code);
			List<Map<String, Object>> offers = catalog.offers(query);
			if (offers.size() != 1)
				throw new IllegalArgumentException("구매 가능한 사업장 상품 연결을 확인하세요: " + code);
			Map<String, Object> row = new LinkedHashMap<>(offers.get(0));
			OrderAvailability.requireAvailable(row, date, item.path("delivery_terms_confirmed").asBoolean(false));
			row.put("delivery_terms_confirmed", item.path("delivery_terms_confirmed").asBoolean(false));
			// 재고에 넣을 식재료는 화면이 고른 값(식단·부족 재고 발주). 상품만 검색해 담은 줄은 비어 있고 입고 때 고른다.
			String ingredientId = item.path("source_ingredient_id").asText(item.path("ingredient_id").asText("")).trim();
			row.put("ingredient_id", ingredientId);
			if (!ingredientId.isBlank() && !ingredientIds.add(ingredientId))
				throw new IllegalArgumentException("동일 식재료는 합산하여 한 번만 발주해주세요: " + ingredientId);
			if (!"ACTIVE".equals(row.get("product_status"))
					|| "N".equals(row.get("orderable_yn")))
				throw new IllegalArgumentException("주문 중단 또는 미연결 상품입니다: " + code);
			BigDecimal qty = number(required(item, "order_qty")), price = number(row.get("purchase_price"));
			validateQuantity(qty, number(row.get("minimum_order_qty")), number(row.get("order_increment_qty")),
					text(row.get("decimal_order_allowed")));
			if (price.signum() <= 0 || number(row.get("base_qty")).signum() <= 0)
				throw new IllegalArgumentException("가격·단위 환산을 확인하세요: " + code);
			JsonNode data;
            if (isOurhome) {
                data = ourhome.validate(site, date.toString(), code, row, qty);
            } else {
            ObjectNode lookup = json.createObjectNode();
			lookup.putObject("dataHeader").put("soldTo", site).put("itemCode", code).put("reqDeliveryDate", day);
			lookup.putObject("dataBody");
			JsonNode live = api.call("/fdapi/service/payer-realtime-item", lookup);
			if (!"S0000".equals(live.path("dataBody").path("resCd").asText()))
				throw new IllegalArgumentException("실시간 상품 검증에 실패했습니다: " + code);
			data = live.path("dataBody").path("data");
			if (data.isArray()) {
				if (data.size() != 1)
					throw new IllegalArgumentException("실시간 상품 응답을 확인하세요: " + code);
				data = data.get(0);
			}
			}
			if (!data.isObject() || data.isEmpty())
				throw new IllegalArgumentException("실시간 상품 정보가 없습니다: " + code);
			if (!data.path("stopType").asText("").isBlank())
				throw new IllegalArgumentException("주문 중지 상품입니다: " + code);
			if (!data.path("itemCode").asText(code).equals(code))
				throw new IllegalArgumentException("상품 응답 코드가 다릅니다.");
			if (data.hasNonNull("price") && number(data.path("price").asText()).compareTo(price) != 0)
				throw new IllegalArgumentException("가격이 변경되었습니다. 상품 정보를 동기화한 후 다시 확인하세요: " + code);
			if (item.hasNonNull("expected_price") && number(item.path("expected_price").asText()).compareTo(price) != 0
					&& (margins == null || expectedRates.empty() || number(item.path("expected_price").asText()).compareTo(MarginRateService.salePrice(price,
							margins.rateForProduct(expectedRates, row.get("supplier_id"), row.get("supplier_product_id")))) != 0))
				throw new IllegalArgumentException("화면의 가격이 변경되었습니다. 다시 조회하세요: " + code);
			if (data.hasNonNull("minQntty") && data.hasNonNull("orderIncrs"))
				validateQuantity(qty, number(data.path("minQntty").asText()), number(data.path("orderIncrs").asText()),
						data.path("decYN").asText("N"));
			row.put("purchase_order_id", id);
			row.put("account_id", account);
			row.put("user_id", header.path("user_id").asText(""));
			row.put("source_ingredient_id", ingredientId);
			if (item.hasNonNull("stock_base_qty_per_unit"))
				row.put("stock_base_qty_per_unit", item.path("stock_base_qty_per_unit").asText());
			row.put("product_name_snapshot", row.get("product_name"));
			ObjectNode snapshot = json.valueToTree(row);
			snapshot.set("provider_realtime_product", data.deepCopy());
			row.put("product_snapshot", snapshot.toString());
			row.put("client_ord_item", String.valueOf(rows.size() + 1));
			// 사업장 상품 조건의 배송 구분(웰스토리 CD/VD, 아워홈 문구)을 발주 품목에 남긴다 — 검수 때 배송 묶음별로 본다
			row.put("delivery_type_code", DeliveryTypes.normalize(row.get("delivery_type")));
			row.put("menu_id", item.path("menu_id").asText(""));
			row.put("order_qty", qty);
			BigDecimal amount = qty.multiply(price).setScale(2, java.math.RoundingMode.HALF_UP);
			row.put("line_amount", amount);
			rows.add(row);
			total = total.add(amount);
		}
		p.put("supplier_id", rows.get(0).get("supplier_id"));
		p.put("total_amount", total);
		ObjectNode request = isOurhome ? ourhome.request(p, rows) : json.createObjectNode();
		if (!isOurhome) {
		request.putObject("dataHeader").put("clientOrd", client).put("soldTo", site).put("reqDeliveryDate", day)
				.put("ordStatus", "N").put("clientNote", text(p.get("client_note")));
		var details = request.putObject("dataBody").putArray("ordDetail");
		for (var row : rows)
			details.addObject().put("clientOrd", client).put("clientOrdItem", text(row.get("client_ord_item")))
					.put("itemCode", text(row.get("supplier_item_code"))).put("ordQty", text(row.get("order_qty")))
					.put("specialNote", "").put("itemDeliveryDate", day).put("ordItemStatus", "N");
		}
		p.put("request_payload", request.toString());
		p.put("fingerprint", digest(request.toString()));
		try {
			tx.executeWithoutResult(s -> {
				// Serialize reservations so another request cannot reuse the same shortage.
				mapper.lockSupplier(p);
				for (Map<String,Object> row : rows) OrderAvailability.requireAvailable(row,date,Boolean.TRUE.equals(row.get("delivery_terms_confirmed")));
				for (Map<String, Object> row : rows) prepareProduct(row);
				Map<String, List<Map<String, Object>>> basis = Map.of();
				if (header.hasNonNull("shortage_criteria")) {
					Map<String, Object> context = json.convertValue(header.path("shortage_criteria"), Map.class);
					// 2026-12-18 사용자 결정: 식단 기준 발주는 저장된 식단으로만(어느 끼니 기준인지 남겨야 해서)
					if ("DRAFT".equals(text(context.get("source"))))
						throw new IllegalArgumentException("저장하지 않은 식단으로는 발주할 수 없습니다. 식단표를 먼저 저장한 뒤 발주하세요.");
					context.put("account_id", account);
					context.put("sold_to", site);
					context.put("supplier_code", supplier);
					context.put("delivery_date", date.toString());
					shortages.validateSubmission(context, rows);
					basis = shortages.planBasis(context);
				}
				if (!isOurhome && !requestKey.isBlank()) {
					Set<String> used = new HashSet<>(mapper.clientOrderKeys(p));
					String allocated = null;
					for (int sequence = 1; sequence < 1296; sequence++) {
						String suffix = Integer.toString(sequence, 36).toUpperCase(Locale.ROOT);
						String candidate = "7" + day.substring(2) + site + (suffix.length() == 1 ? "0" : "") + suffix;
						if (!used.contains(candidate)) {
							allocated = candidate;
							break;
						}
					}
					if (allocated == null)
						throw new IllegalArgumentException("해당 납품일의 주문번호를 모두 사용했습니다.");
					p.put("client_ord", allocated);
					((ObjectNode) request.path("dataHeader")).put("clientOrd", allocated);
					for (JsonNode detail : request.path("dataBody").path("ordDetail"))
						((ObjectNode) detail).put("clientOrd", allocated);
					p.put("request_payload", request.toString());
					p.put("fingerprint", digest(request.toString()));
				}
				// 고객사 이익율 스냅샷(발주서 만들 때 고정). 공급사 전송·line_amount는 공급가 그대로.
				MarginRateService.Rates rates = margins == null ? MarginRateService.Rates.NONE : margins.forAccount(account);
				for (Map<String, Object> row : rows)
					row.put("margin_rate", margins == null ? java.math.BigDecimal.ZERO
							: margins.rateForProduct(rates, row.get("supplier_id"), row.get("supplier_product_id")));
				mapper.insertOrder(p);
				rows.forEach(mapper::insertItem);
				insertMealBasis(account, rows, basis);
				mapper.insertExchange(p);
			});
		} catch (DuplicateKeyException e) {
			existing = mapper.order(p);
			if (existing == null)
				throw e;
			return existingResult(existing, items, day);
		}
		JsonNode response;
		try {
			response = isOurhome ? ourhome.submit(request, p, rows) : api.call("/fdapi/service/payer-soldto-order", request);
		} catch (RuntimeException e) {
			// 응답 유실(시간 초과·5xx 등)은 접수 여부를 알 수 없으므로 재전송하지 않는다. 원인 종류는 대사·문의용으로 남긴다.
			String reason = e instanceof IllegalStateException && e.getMessage() != null && e.getMessage().length() <= 200 ? " " + e.getMessage() : "";
			finishUnknown(p, ("응답을 확인하지 못했습니다." + reason + " 발주서에서 주문 대사 후 확인하세요.").trim());
			return result(p, "UNKNOWN", true);
		}
		try {
			recordResponse(p, rows, response, false);
		} catch (RuntimeException e) {
			finishUnknown(p, "외부 응답 저장을 확인하지 못했습니다. 같은 주문을 다시 전송하지 말고 대사하세요.");
			return result(p, "UNKNOWN", true);
		}
		return result(p, text(p.get("status")), false);
	}

	/**
	 * 발주 품목마다 근거 끼니를 남긴다(2026-12-18). 품목 식재료가 필요한 끼니·메뉴를 발주 당시 날짜·식수·필요량과 함께.
	 * 끼니를 옮기거나 취소해도 이 기록으로 '이 식단 기준으로 들어온 재료'를 찾는다.
	 */
	private void insertMealBasis(String account, List<Map<String, Object>> rows, Map<String, List<Map<String, Object>>> basis) {
		if (basis.isEmpty()) return;
		for (Map<String, Object> row : rows)
			for (Map<String, Object> meal : basis.getOrDefault(text(row.get("source_ingredient_id")), List.of())) {
				Map<String, Object> line = new HashMap<>(meal);
				line.put("account_id", account);
				line.put("purchase_order_id", row.get("purchase_order_id"));
				line.put("client_ord_item", row.get("client_ord_item"));
				mapper.insertMealBasis(line);
			}
	}

	public Map<String, Object> reconcile(Map<String, Object> input) {
		required(input, "account_id");
		required(input, "purchase_order_id");
		Map<String, Object> p = mapper.order(input);
		if (p == null)
			throw new IllegalArgumentException("발주서를 찾을 수 없습니다.");
		// 응답을 기다리는 변경을 '반영 안 됨'으로 잘못 확정하지 않게
		if (mapper.sendingItemChanges(p) > 0)
			throw new IllegalArgumentException("이 주문의 변경을 공급사에 보내는 중입니다. 2분쯤 뒤에 다시 대사해 주세요.");
		if ("OURHOME".equals(p.get("supplier_code"))) {
            var rows = mapper.items(p);
            JsonNode response = ourhome.reconcile(p, rows);
            if (resolvePendingChanges(p, rows, ourhomeLines(p, response))) {
                p.putAll(mapper.order(input));
                rows = mapper.items(p);
                response = ourhome.renormalize(response, p, rows);
            }
            if (!response.path("dataBody").path("data").isEmpty()) recordResponse(p, rows, response, true);
            else if (notFoundLongEnough(p)) recordResponse(p, rows, notFoundResponse(p, rows), true);
            return result(p, text(p.get("status")), false);
        }
        if (!"WELSTORY".equals(p.get("supplier_code")))
			throw new IllegalArgumentException("해당 공급사 주문 조회 연동을 확인하세요.");
		ObjectNode request = json.createObjectNode();
		request.putObject("dataHeader").put("soldTo", text(p.get("sold_to")))
				.put("reqDeliveryDate", text(p.get("requested_delivery_date")).replace("-", ""))
				.put("clientOrd", text(p.get("client_ord")));
		request.putObject("dataBody");
		JsonNode response = api.call("/fdapi/service/payer-order-list", request);
		String queryCode = response.path("dataBody").path("resCd").asText("");
		JsonNode queryData = response.path("dataBody").path("data");
		if (!"S0000".equals(queryCode) || !queryData.isArray() || queryData.isEmpty()) {
			// A failed/empty lookup is not new evidence about whether the order was
			// accepted.
			Map<String, Object> result = new LinkedHashMap<>(result(p, text(p.get("status")), false));
			result.put("query_result_code", queryCode);
			result.put("query_message",
					response.path("dataBody").path("resMsg").asText("조회 결과가 없습니다.") + " 기존 주문 처리 상태와 최초 응답을 유지합니다.");
			return result;
		}
		if (resolvePendingChanges(p, mapper.items(p), welstoryLines(p, queryData)))
			p.putAll(mapper.order(input));
		recordResponse(p, mapper.items(p), response, true);
		return result(p, text(p.get("status")), false);
	}

	/** 공급사 조회에 보이는 품목 한 줄: 수량(없으면 null)과 삭제 여부 */
	record SupplierLine(BigDecimal qty, boolean deleted) {}

	static Map<String, SupplierLine> welstoryLines(Map<String, Object> p, JsonNode data) {
		Map<String, SupplierLine> lines = new HashMap<>();
		Set<String> duplicated = new HashSet<>();
		for (JsonNode line : data) {
			if (!line.path("clientOrd").asText(text(p.get("client_ord"))).equals(text(p.get("client_ord"))))
				continue;
			String no = line.path("clientOrdItem").asText("").replaceFirst("^0+(?!$)", "");
			if (no.isBlank())
				continue;
			BigDecimal qty = null;
			try { if (line.hasNonNull("ordQty")) qty = number(line.path("ordQty").asText()); } catch (RuntimeException ignored) { }
			if (lines.put(no, new SupplierLine(qty, "D".equals(line.path("ordItemStatus").asText()))) != null)
				duplicated.add(no);
		}
		duplicated.forEach(lines::remove);
		return lines;
	}

	/** 아워홈 대사 결과에 함께 저장된 원문(provider_response)에서 이 주문의 품목별 확정수량(clhaqty)·삭제(delYn) */
	static Map<String, SupplierLine> ourhomeLines(Map<String, Object> p, JsonNode normalized) {
		Map<String, SupplierLine> lines = new HashMap<>();
		Set<String> duplicated = new HashSet<>();
		for (JsonNode line : normalized.path("provider_response").path("data")) {
			if (!text(p.get("client_ord")).equals(line.path("extnOrderKey").asText()))
				continue;
			String no = line.path("extnOrderNo").asText("");
			if (no.isBlank())
				continue;
			BigDecimal qty = null;
			try { if (!line.path("clhaqty").asText("").isBlank()) qty = number(line.path("clhaqty").asText()); } catch (RuntimeException ignored) { }
			if (lines.put(no, new SupplierLine(qty, "Y".equals(line.path("delYn").asText()))) != null)
				duplicated.add(no);
		}
		duplicated.forEach(lines::remove);
		return lines;
	}

	/**
	 * 주문 변경(주문내역관리) 응답을 못 받은 품목(이력 UNKNOWN)을 공급사 조회 결과로 확정한다(2026-12-21).
	 * 공급사 수량이 바꾼 수량이거나(수량 변경) 품목이 삭제·사라졌으면(취소) 반영된 것 → 우리 품목에도 적용하고 APPLIED.
	 * 공급사 수량이 바꾸기 전 수량이면 반영 안 된 것 → REJECTED. 그 밖에는 그대로 두고 아래 대사 판정에 맡긴다.
	 * 이게 없으면 공급사엔 바뀌었는데 우리 수량은 그대로라 대사가 수량 불일치로 품목을 UNKNOWN으로 만들어 입고·변경이 모두 막힌다.
	 * @return 품목을 바꿨으면 true(호출한 쪽에서 품목을 다시 읽는다)
	 */
	private boolean resolvePendingChanges(Map<String, Object> p, List<Map<String, Object>> rows, Map<String, SupplierLine> lines) {
		if (lines.isEmpty())
			return false;
		List<Map<String, Object>> pending = mapper.pendingItemChanges(p);
		if (pending == null || pending.isEmpty())
			return false;
		boolean changedItems = false;
		for (Map<String, Object> change : pending) {
			String no = text(change.get("client_ord_item"));
			Map<String, Object> row = rows.stream().filter(r -> no.equals(text(r.get("client_ord_item")))).findFirst().orElse(null);
			if (row == null || number(row.get("received_order_qty")).signum() > 0 || number(row.get("shortage_order_qty")).signum() > 0)
				continue;
			boolean cancel = "CANCEL".equals(text(change.get("change_type")));
			SupplierLine line = lines.get(no);
			String verdict = null, message = null;
			if (cancel && (line == null || line.deleted())) {
				verdict = "APPLIED";
				message = "주문 대사로 공급사 취소 반영을 확인했습니다.";
			} else if (line != null && !line.deleted() && line.qty() != null) {
				if (!cancel && line.qty().compareTo(number(change.get("after_qty"))) == 0) {
					verdict = "APPLIED";
					message = "주문 대사로 공급사 수량 변경 반영을 확인했습니다.";
				} else if (line.qty().compareTo(number(change.get("before_qty"))) == 0) {
					verdict = "REJECTED";
					message = "주문 대사 결과 공급사에 반영되지 않았습니다(변경 전 수량 그대로). 필요하면 다시 변경하세요.";
				} else {
					// 자동으로 정할 수 없다 — 이유만 남기고 UNKNOWN 유지
					verdict = "UNKNOWN";
					message = "공급사 수량(" + line.qty().stripTrailingZeros().toPlainString() + ")이 변경 전·후 수량과 모두 다릅니다. 공급사에 확인해 주세요.";
				}
			}
			if (verdict == null)
				continue;
			boolean apply = "APPLIED".equals(verdict);
			Map<String, Object> params = new HashMap<>(change);
			params.put("account_id", p.get("account_id"));
			params.put("purchase_order_id", p.get("purchase_order_id"));
			params.put("change_status", verdict);
			params.put("supplier_message", message);
			Boolean updated = tx.execute(s -> {
				mapper.lockOrder(p);
				if (mapper.resolveItemChange(params) == 0)
					return false;
				if (apply) {
					mapper.applyConfirmedItemChange(params);
					mapper.refreshOrderTotal(params);
				}
				return apply;
			});
			changedItems |= Boolean.TRUE.equals(updated);
		}
		return changedItems;
	}

	public Map<String, Object> markNotReceived(Map<String, Object> input) {
		required(input, "account_id");
		required(input, "purchase_order_id");
		return tx.execute(s -> {
			Map<String, Object> p = mapper.lockOrder(input);
			if (p == null)
				throw new IllegalArgumentException("발주서를 찾을 수 없습니다.");
			if (!Set.of("ORDERED", "CONFIRMED", "NOT_RECEIVED").contains(text(p.get("status")))
					|| mapper.items(p).stream().anyMatch(i -> number(i.get("received_order_qty")).signum() > 0))
				throw new IllegalArgumentException("기입고 품목이 있거나 주문 결과가 확인되지 않았습니다.");
			p.put("status", "NOT_RECEIVED");
			p.put("supplier_result_code", null);
			p.put("supplier_result_message", "사용자가 미입고를 확인했습니다.");
			mapper.updateOrder(p);
			return result(p, "NOT_RECEIVED", false);
		});
	}

	/** 품목 순서가 바뀌어도 외부 품목키로 연결하며 확인되지 않은 품목은 성공으로 간주하지 않는다. */
	private void recordResponse(Map<String, Object> p, List<Map<String, Object>> allRows, JsonNode response,
			boolean reconcile) {
		// 주문내역관리에서 취소한 품목(2026-12-18)은 공급사 조회에 삭제로 나오므로 대사에서 뺀다
		List<Map<String, Object>> rows = reconcile
				? allRows.stream().filter(r -> !"CANCELED".equals(text(r.get("item_status")))).toList() : allRows;
		if (rows.isEmpty())
			return;
		String code = response.path("dataBody").path("resCd").asText("");
		JsonNode data = response.path("dataBody").path("data");
		int success = 0, failed = 0;
		for (var row : rows) {
			JsonNode match = null;
			if (data.isArray())
				for (JsonNode candidate : data) {
					if (!candidate.path("clientOrd").asText(text(p.get("client_ord")))
							.equals(text(p.get("client_ord"))))
						continue;
					if (candidate.path("clientOrdItem").asText("").replaceFirst("^0+(?!$)", "")
							.equals(text(row.get("client_ord_item")))) {
						match = candidate;
						break;
					}
				}
			if (reconcile && match == null) {
				String previous = text(row.get("item_status"));
				if (Set.of("ORDERED", "CONFIRMED", "RECEIVED", "PARTIAL_RECEIVED").contains(previous))
					success++;
				if ("FAILED".equals(previous))
					failed++;
				continue;
			}
			String lineCode = match == null ? "" : match.path("resCd").asText("");
			boolean identityMatches = match != null && match.path("itemCode")
					.asText(text(row.get("supplier_item_code"))).equals(text(row.get("supplier_item_code")));
			boolean quantityMatches = match != null && (!match.hasNonNull("ordQty")
					|| number(match.path("ordQty").asText()).compareTo(number(row.get("order_qty"))) == 0);
			boolean accepted = "S0000".equals(code) && identityMatches && quantityMatches
					&& match.path("provider_verified").asBoolean(true)
					&& !"D".equals(match.path("ordItemStatus").asText())
					&& (Set.of("S0000", "S").contains(lineCode) || (reconcile && lineCode.isBlank()));
			boolean rejected = !lineCode.isBlank() && !Set.of("S0000", "S").contains(lineCode);
			String status = accepted ? (reconcile ? "CONFIRMED" : "ORDERED") : rejected ? "FAILED" : "UNKNOWN";
			if (accepted)
				success++;
			if (rejected)
				failed++;
			row.put("item_status", status);
			row.put("supplier_result_code", lineCode);
			row.put("supplier_error_message", match == null ? "외부 품목 결과 확인 필요" : match.path("errorMsg").asText(""));
		}
		String status = success == rows.size() ? (reconcile ? "CONFIRMED" : "ORDERED")
				: failed == rows.size() ? "FAILED" : success > 0 ? "PARTIAL_FAILED" : "UNKNOWN";
		p.put("status", status);
		p.put("supplier_result_code", code);
		p.put("supplier_result_message", response.path("dataBody").path("resMsg").asText(""));
		p.put("response_payload", response.toString());
		tx.executeWithoutResult(s -> {
			mapper.lockOrder(p);
			rows.forEach(mapper::updateItem);
			mapper.updateOrder(p);
			if (!reconcile)
				mapper.finishExchange(p);
            else
                mapper.insertReconciliation(p);
		});
	}

	/** 아워홈 주문 조회에 없는 접수 불명확 주문을 미접수로 확정하기 전 대기 시간(공급사 반영 지연 대비). */
	static final java.time.Duration NOT_FOUND_GRACE = java.time.Duration.ofMinutes(5);

	/** 접수 불명확(UNKNOWN/SENDING) 주문이 전송 후 대기 시간이 지났는지. 조회는 성공했는데 공급사 주문 목록에 없을 때만 쓴다. */
	static boolean notFoundLongEnough(Map<String, Object> p) {
		if (!Set.of("UNKNOWN", "SENDING").contains(text(p.get("status")))) return false;
		Object at = p.get("ordered_at") == null ? p.get("created_at") : p.get("ordered_at");
		if (at == null) return false;
		try {
			LocalDateTime ordered = at instanceof LocalDateTime time ? time
					: at instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime()
					: LocalDateTime.parse(at.toString().replace(' ', 'T'));
			return ordered.plus(NOT_FOUND_GRACE).isBefore(LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")));
		} catch (RuntimeException e) { return false; }
	}

	/** 공급사 주문 조회에 없어 미접수로 확정하는 품목별 결과(대사). */
	private JsonNode notFoundResponse(Map<String, Object> p, List<Map<String, Object>> rows) {
		ObjectNode response = json.createObjectNode();
		var body = response.putObject("dataBody").put("resCd", "NOT_FOUND").put("resMsg", "공급사 주문 조회에 없음");
		var data = body.putArray("data");
		for (var row : rows)
			data.addObject().put("clientOrd", text(p.get("client_ord"))).put("clientOrdItem", text(row.get("client_ord_item")))
					.put("itemCode", text(row.get("supplier_item_code"))).put("resCd", "NOT_FOUND")
					.put("errorMsg", "아워홈 주문 조회에 없어 미접수로 처리했습니다. 필요하면 다시 발주하세요.");
		return response;
	}

	private void finishUnknown(Map<String, Object> p, String message) {
		p.put("status", "UNKNOWN");
		p.put("supplier_result_code", "UNKNOWN");
		p.put("supplier_result_message", message);
		p.put("response_payload", null);
		tx.executeWithoutResult(s -> {
			mapper.updateOrder(p);
			mapper.finishExchange(p);
		});
	}

	private Map<String, Object> existingResult(Map<String, Object> p, JsonNode requested, String day) {
		List<Map<String, Object>> rows = mapper.items(p);
		if (rows.size() != requested.size() || !text(p.get("requested_delivery_date")).replace("-", "").equals(day))
			throw new IllegalArgumentException("동일 주문번호의 요청 내용이 다릅니다.");
		for (int i = 0; i < rows.size(); i++)
			if (!text(rows.get(i).get("supplier_item_code"))
					.equals(requested.get(i).path("supplier_item_code").asText(requested.get(i).path("welstory_item_code").asText()))
					|| number(rows.get(i).get("order_qty"))
							.compareTo(number(requested.get(i).path("order_qty").asText())) != 0
					|| !text(rows.get(i).get("source_ingredient_id")).equals(requested.get(i).path("source_ingredient_id")
						.asText(requested.get(i).path("ingredient_id").asText(""))))
				throw new IllegalArgumentException("동일 주문번호의 상품·수량이 다릅니다.");
		return result(p, text(p.get("status")), true);
	}

	private Map<String, Object> result(Map<String, Object> p, String status, boolean replay) {
		boolean unresolved = Set.of("UNKNOWN", "SENDING").contains(status);
		if ("PARTIAL_FAILED".equals(status)) {
			var items = mapper.items(p);
			unresolved = items.isEmpty() || items.stream().anyMatch(i -> !Set.of("ORDERED", "CONFIRMED", "FAILED",
					"RECEIVED", "PARTIAL_RECEIVED", "NOT_RECEIVED", "CANCELED").contains(text(i.get("item_status"))));
		}
		return Map.of("purchase_order_id", p.get("purchase_order_id"), "status", status, "replayed", replay, "message",
				text(p.get("supplier_result_message")), "requires_reconciliation", unresolved);
	}

	/**
	 * 발주 품목의 재고 환산. 식재료를 정한 줄은 상품 규격(대표·두 번째) 중 식재료 기준단위로 바꿀 수 있는 것을 쓰고,
	 * 바꿀 수 없으면(EA 상품 ↔ g 식재료 등) 화면이 입력한 '1포장당 식재료 수량'(stock_base_qty_per_unit)을 쓴다.
	 * 식재료를 정하지 않은 줄은 상품 대표 규격으로 저장하고 입고 때 식재료와 환산값을 다시 정한다.
	 */
	private void prepareProduct(Map<String, Object> row) {
		if (text(row.get("supplier_product_id")).isBlank())
			throw new IllegalArgumentException("공급사 상품을 확인할 수 없습니다: " + text(row.get("supplier_item_code")));
		if (text(row.get("source_ingredient_id")).isBlank())
			return;
		Map<String, Object> source = mapper.lockSourceIngredient(row);
		if (source == null || source.isEmpty())
			throw new IllegalArgumentException("재고에 넣을 거래처 식재료를 찾을 수 없습니다: " + text(row.get("source_ingredient_id")));
		BigDecimal manual = number(row.get("stock_base_qty_per_unit"));
		if (manual.signum() > 0) {
			row.put("base_qty", manual);
			row.put("base_unit", QuantityUnits.unit(source.get("base_unit")));
			return;
		}
		var packs = new ArrayList<QuantityUnits.Pack>();
		packs.add(new QuantityUnits.Pack(number(row.get("product_base_qty") == null ? row.get("base_qty") : row.get("product_base_qty")),
				text(row.get("product_base_unit") == null ? row.get("base_unit") : row.get("product_base_unit"))));
		packs.add(new QuantityUnits.Pack(number(row.get("alt_base_qty")), text(row.get("alt_base_unit"))));
		var pack = QuantityUnits.packFor(packs, source.get("base_unit"));
		if (pack == null)
			throw new IllegalArgumentException("상품 규격을 식재료 기준단위(" + text(source.get("base_unit")) + ")로 바꿀 수 없습니다: "
					+ text(row.get("product_name")) + " · 1포장당 수량 입력 요망");
		row.put("base_qty", pack.quantity());
		row.put("base_unit", pack.baseUnit());
	}

	static void validateQuantity(BigDecimal qty, BigDecimal minimum, BigDecimal increment, String decimalAllowed) {
		if (qty.signum() <= 0 || qty.scale() > 3 || minimum.signum() <= 0 || increment.signum() <= 0
				|| qty.compareTo(minimum) < 0 || qty.remainder(increment).signum() != 0
				|| (!"Y".equals(decimalAllowed) && qty.stripTrailingZeros().scale() > 0))
			throw new IllegalArgumentException("최소수량·발주배수·소수점 허용 조건을 확인하세요.");
	}

	static String text(Object o) {
		return o == null ? "" : o.toString();
	}

	static BigDecimal number(Object o) {
		return text(o).isBlank() ? BigDecimal.ZERO : new BigDecimal(text(o));
	}

	static String required(JsonNode n, String f) {
		String v = n.path(f).asText("").trim();
		if (v.isEmpty())
			throw new IllegalArgumentException(f + "은 필수입니다.");
		return v;
	}

	static String required(Map<String, Object> p, String f) {
		String v = text(p.get(f)).trim();
		if (v.isEmpty())
			throw new IllegalArgumentException(f + "은 필수입니다.");
		return v;
	}

	private static String digest(String value) {
		try {
			return HexFormat.of()
					.formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
