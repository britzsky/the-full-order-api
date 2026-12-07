package com.example.demo.service;

import static com.example.demo.service.OrderWorkflowService.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.demo.mapper.OrderWorkflowMapper;
import com.example.demo.mapper.SupplierIntegrationMapper;
import com.fasterxml.jackson.databind.JsonNode;

/** 자동·수동 입고의 중복 확인과 이동평균 재고 반영을 한 트랜잭션으로 처리한다. */
@Service
public class ReceiptPostingService {
	private final SupplierIntegrationMapper mapper;
	private final OrderWorkflowMapper orders;
	private final PurchasePriceBasis priceBasis;

	public ReceiptPostingService(SupplierIntegrationMapper mapper, OrderWorkflowMapper orders) {
		this(mapper, orders, PurchasePriceBasis.excludingVat());
	}

	@org.springframework.beans.factory.annotation.Autowired
	public ReceiptPostingService(SupplierIntegrationMapper mapper, OrderWorkflowMapper orders, PurchasePriceBasis priceBasis) {
		this.mapper = mapper;
		this.orders = orders;
		this.priceBasis = priceBasis;
	}

	@Transactional
	public Map<String, Object> receive(JsonNode payload) {
		Map<String, Object> owner = new LinkedHashMap<>();
		owner.put("account_id", required(payload, "account_id"));
		owner.put("purchase_order_id", required(payload, "purchase_order_id"));
		Map<String, Object> order = orders.lockOrder(owner);
		if (order == null)
			throw new IllegalArgumentException("발주서를 찾을 수 없습니다.");
		if (!Set.of("ORDERED", "CONFIRMED", "PARTIAL_RECEIVED", "RECEIVED", "NOT_RECEIVED")
				.contains(text(order.get("status"))))
			throw new IllegalArgumentException("주문 확정 상태를 확인한 뒤 입고 처리하세요.");
		// 수동 입고는 현장 검수(공급사 발주서별 '검수완료') 뒤에만. 공급사 입고 대사(post 직접 호출)는 해당 없음
		if (order.get("inspected_at") == null)
			throw new IllegalArgumentException("검수완료 전 · 들어온 품목 확인 후 검수완료 요망");
		String key = required(payload, "receipt_key");
		if (!key.matches("[A-Za-z0-9-]{1,60}"))
			throw new IllegalArgumentException("입고 요청키 형식이 올바르지 않습니다.");
		String date = required(payload, "receipt_date");
		LocalDate.parse(date);
		JsonNode items = payload.path("items");
		if (!items.isArray() || items.isEmpty())
			throw new IllegalArgumentException("입고 품목이 필요합니다.");
		List<Map<String, Object>> lines = orders.items(owner);
		int posted = 0;
		Set<String> seen = new HashSet<>();
		for (JsonNode item : items) {
			String sequence = required(item, "client_ord_item");
			if (!seen.add(sequence))
				throw new IllegalArgumentException("같은 입고 품목이 중복되었습니다.");
			Map<String, Object> row = new LinkedHashMap<>(
					lines.stream().filter(l -> sequence.equals(text(l.get("client_ord_item")))).findFirst()
							.orElseThrow(() -> new IllegalArgumentException("주문에 없는 품목입니다.")));
			BigDecimal qty = number(required(item, "received_qty"));
			if (qty.signum() <= 0 || qty.scale() > 3)
				throw new IllegalArgumentException("이번 입고량은 양수이며 소수점 3자리 이하여야 합니다.");
			row.put("provider_receipt_key", "MANUAL|" + owner.get("purchase_order_id") + "|" + key);
			row.put("provider_line_key", row.get("provider_receipt_key") + "|" + sequence);
			row.put("received_qty", qty);
			row.put("receipt_date", date);
			row.put("order_unit", row.get("order_unit"));
			row.put("user_id", payload.path("user_id").asText(""));
			row.put("location_id", item.path("location_id").asText(text(row.get("default_location_id"))));
			row.put("unit_price", row.get("unit_price_snapshot"));
			// ASP(2026-11-23): 발주 단가·과세 구분으로 공급가·부가세를 추정해 두고, 공급사 청구 내역이 오면 공급사 금액으로 바꾼다.
			String taxType = taxType(row);
			var amounts = PurchaseAmounts.estimate(qty, number(row.get("unit_price_snapshot")), taxType,
					priceBasis.includesVat(row.get("supplier_code")));
			row.put("tax_type", taxType);
			row.put("supply_amount", amounts.supply());
			row.put("vat_amount", amounts.vat());
			row.put("total_amount", amounts.total());
			row.put("amount_source", "ORDER_ESTIMATE");
			row.put("amount_check_status", "UNCHECKED");
			row.put("provider_attributes", item.toString());
			// 상품만 발주한 줄: 입고할 때 재고에 넣을 식재료(와 필요하면 1포장당 식재료 수량)를 고른다.
			if (item.hasNonNull("ingredient_id") && !item.path("ingredient_id").asText().isBlank())
				assignIngredient(row, item.path("ingredient_id").asText().trim(), item.path("base_qty_per_order_unit").asText(""));
			if (post(row))
				posted++;
		}
		return Map.of("purchase_order_id", owner.get("purchase_order_id"), "received_item_count", posted, "status",
				orders.order(owner).get("status"));
	}

	/** 같은 외부 입고의 재조회는 무시하고, 정정·수동 선입고 충돌은 대사 대상으로 돌린다. */
	@Transactional
	public boolean post(Map<String, Object> row) {
		if (orders.lockOrder(row) == null)
			throw new IllegalArgumentException("입고 대상 주문을 찾을 수 없습니다.");
		row.put("lock_rows", true);
		Map<String, Object> prior = orders.receiptItem(row);
		if (prior != null) {
			// 공급사 청구로 금액을 바꾼 줄(SUPPLIER)은 수량만 비교한다(같은 입고 재요청이 금액 차이로 막히지 않게)
			boolean supplierAmount = "SUPPLIER".equals(text(prior.get("amount_source")))
					&& prior.get("amount_check_status") != null;
			if (number(prior.get("received_qty")).compareTo(number(row.get("received_qty"))) != 0
					|| (!supplierAmount && number(prior.get("supply_amount")).compareTo(number(row.get("supply_amount"))) != 0))
				throw new IllegalArgumentException("기존 입고와 수량·금액이 다릅니다. 입고 정정 대사가 필요합니다.");
			return false;
		}
		if (!text(row.get("provider_receipt_key")).startsWith("MANUAL|") && orders.manualReceiptCount(row) > 0)
			throw new IllegalArgumentException("수동 입고가 존재합니다. 공급사 입고와 대사 후 반영하세요.");
		Map<String, Object> current = orders.items(row).stream()
				.filter(l -> text(l.get("purchase_order_item_id")).equals(text(row.get("purchase_order_item_id"))))
				.findFirst().orElseThrow(() -> new IllegalArgumentException("입고 품목 연결이 없습니다."));
		BigDecimal qty = number(row.get("received_qty"));
		// 결품으로 닫은 수량은 더 들어올 수 없다(결품이 없으면 shortage_order_qty=0이라 기존과 같다)
		BigDecimal shortage = current.get("shortage_order_qty") == null ? BigDecimal.ZERO : number(current.get("shortage_order_qty"));
		if (qty.signum() <= 0
				|| qty.add(number(current.get("received_order_qty"))).add(shortage).compareTo(number(current.get("order_qty"))) > 0)
			throw new IllegalArgumentException(shortage.signum() > 0
					? "입고량이 결품 처리분을 뺀 주문 잔량을 초과합니다. 결품 취소 후 입고하세요: " + text(current.get("product_name"))
					: "입고량이 주문 잔량을 초과합니다. 초과입고 대사가 필요합니다.");
		BigDecimal conversion = number(current.get("base_qty_per_order_unit"));
		// 재고 식재료와 환산값은 저장된 발주 품목에서만 가져온다(공급사 응답 값은 쓰지 않음). 식재료가 없으면 입고할 수 없다.
		if (text(current.get("ingredient_id")).isBlank())
			throw new IllegalArgumentException("재고에 넣을 식재료 선택 요망: " + text(current.get("product_name")));
		for (String field : List.of("ingredient_id", "supplier_product_id", "base_unit", "order_unit", "product_name"))
			row.put(field, current.get(field));
		if (conversion.signum() <= 0)
			throw new IllegalArgumentException("입고 단위 환산값을 확인하세요.");
		BigDecimal base = qty.multiply(conversion), amount = number(row.get("supply_amount"));
		if (amount.signum() < 0)
			throw new IllegalArgumentException("입고 금액을 확인하세요.");
		row.put("base_received_qty", base);
		row.put("receipt_amount", amount);
		row.put("receipt_base_unit_cost", amount.divide(base, 6, RoundingMode.HALF_UP));
		row.put("ordered_qty", current.get("order_qty"));
		// Prefer the actual receipt origin; otherwise retain the immutable order snapshot.
		String origin = ProductOrigins.describe(row.get("provider_attributes"));
		if ("원산지 미확인".equals(origin)) {
			try {
				var snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text(current.get("product_snapshot")));
				origin = ProductOrigins.describe(snapshot);
				if ("원산지 미확인".equals(origin)) origin = ProductOrigins.describe(snapshot.path("provider_realtime_product"));
				if ("원산지 미확인".equals(origin)) origin = ProductOrigins.describe(snapshot.path("provider_attributes").isTextual() ? snapshot.path("provider_attributes").asText() : snapshot.path("provider_attributes"));
			} catch (Exception ignored) { /* Historical orders may not have a snapshot. */ }
		}
		row.put("origin_name_snapshot", origin);
		if (text(row.get("location_id")).isBlank())
			row.put("location_id", "L999");
		row.put("goods_receipt_id",
				UUID.nameUUIDFromBytes(
						(row.get("account_id") + "|" + row.get("supplier_id") + "|" + row.get("provider_receipt_key"))
								.getBytes(StandardCharsets.UTF_8))
						.toString());
		row.put("reconciliation_status", "MATCHED");
		mapper.insertGoodsReceipt(row);
		if (mapper.insertGoodsReceiptItem(row) == 0)
			throw new IllegalStateException("입고행을 저장하지 못했습니다.");
		orders.ensureBalance(row);
		Map<String, Object> before = mapper.inventoryBalanceForUpdate(row);
		row.put("quantity_before", before.get("current_base_qty"));
		row.put("average_unit_cost_before", before.get("average_unit_cost"));
		mapper.upsertInventoryAtAverageCost(row);
		Map<String, Object> after = mapper.inventoryBalanceForUpdate(row);
		row.put("quantity_after", after.get("current_base_qty"));
		row.put("average_unit_cost_after", after.get("average_unit_cost"));
		row.put("movement_id", UUID.randomUUID().toString());
		mapper.insertInventoryLot(row);
		mapper.insertCostedInventoryMovement(row);
		mapper.markReceiptItemPosted(row);
		mapper.addReceivedOrderQty(row);
		mapper.refreshPurchaseOrderReceiptStatus(row);
		orders.refreshReceipt(row);
		// 입고 머리 합계는 첫 줄 금액으로만 만들어지므로(INSERT IGNORE) 줄을 넣을 때마다 다시 합친다
		mapper.refreshReceiptTotals(row);
		return true;
	}

	/** 발주 당시 상품 조건(스냅샷)의 과세 구분, 없으면 상품 마스터 값 */
	static String taxType(Map<String, Object> line) {
		try {
			var snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text(line.get("product_snapshot")));
			String fromSnapshot = PurchaseAmounts.taxType(snapshot.path("tax_type").asText(""));
			if (fromSnapshot != null)
				return fromSnapshot;
		} catch (Exception ignored) {
			// 스냅샷이 없는 옛 발주
		}
		return PurchaseAmounts.taxType(line.get("product_tax_type"));
	}

	/**
	 * 식재료 없이 상품만 발주한 품목에 입고 때 고른 식재료를 기록한다. 환산값은 직접 입력값, 없으면 상품 규격 중
	 * 식재료 기준단위로 바꿀 수 있는 것. 이미 입고가 시작된 품목의 식재료는 바꾸지 않는다.
	 */
	private void assignIngredient(Map<String, Object> row, String ingredientId, String manualQty) {
		Map<String, Object> current = orders.items(row).stream()
				.filter(l -> text(l.get("purchase_order_item_id")).equals(text(row.get("purchase_order_item_id"))))
				.findFirst().orElseThrow(() -> new IllegalArgumentException("입고 품목 연결이 없습니다."));
		if (ingredientId.equals(text(current.get("ingredient_id"))) && manualQty.isBlank())
			return;
		if (!text(current.get("ingredient_id")).isBlank() && number(current.get("received_order_qty")).signum() > 0)
			throw new IllegalArgumentException("이미 입고가 시작된 품목은 재고 식재료를 바꿀 수 없습니다: " + text(current.get("product_name")));
		Map<String, Object> key = new LinkedHashMap<>();
		key.put("account_id", row.get("account_id"));
		key.put("source_ingredient_id", ingredientId);
		Map<String, Object> ingredient = orders.lockSourceIngredient(key);
		if (ingredient == null)
			throw new IllegalArgumentException("거래처 식재료를 찾을 수 없습니다: " + ingredientId);
		String unit = QuantityUnits.unit(ingredient.get("base_unit"));
		BigDecimal perUnit;
		if (!manualQty.isBlank()) {
			perUnit = number(manualQty);
		} else {
			var packs = new ArrayList<QuantityUnits.Pack>();
			packs.add(new QuantityUnits.Pack(number(current.get("product_base_qty")), text(current.get("product_base_unit"))));
			packs.add(new QuantityUnits.Pack(number(current.get("alt_base_qty")), text(current.get("alt_base_unit"))));
			var pack = QuantityUnits.packFor(packs, unit);
			if (pack == null)
				throw new IllegalArgumentException("상품 규격을 식재료 기준단위(" + unit + ")로 바꿀 수 없습니다 · 1포장당 수량 입력 요망: "
						+ text(current.get("product_name")));
			perUnit = pack.quantity();
			unit = pack.baseUnit();
		}
		if (perUnit.signum() <= 0)
			throw new IllegalArgumentException("1포장당 식재료 수량은 0보다 커야 합니다.");
		Map<String, Object> update = new LinkedHashMap<>();
		update.put("purchase_order_item_id", current.get("purchase_order_item_id"));
		update.put("ingredient_id", ingredientId);
		update.put("base_qty_per_order_unit", perUnit);
		update.put("base_unit", unit);
		orders.assignItemIngredient(update);
	}
}
