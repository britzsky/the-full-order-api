package com.example.demo.service;

import static com.example.demo.service.ReceivingShortageService.number;
import static com.example.demo.service.ReceivingShortageService.required;
import static com.example.demo.service.ReceivingShortageService.text;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 입고 후 공급사 반품(2026-12-08). 발주서 입고 줄을 골라 반품하면:
 * <ul>
 * <li>반품 = 마이너스 입고 줄. 입고 문서(status RETURN, provider_receipt_key RETURN|발주서|반품키)에 원래 줄을 가리키는
 * (return_of_item_id) 음수 수량·금액 줄을 넣는다. 매입 합계·공급사 청구 대조는 순 수량으로 맞는다.</li>
 * <li>재고: 그 입고 줄의 LOT에서 입고 단가로 수량·금액을 뺀다(이동평균 역산). LOT 잔량보다 많이는 못 한다(이미 쓰거나 버린 것).
 * LOT가 비면 RETURNED. 이력 movement_type SUPPLIER_RETURN.</li>
 * <li>발주 품목: received_order_qty에서 빼고 returned_order_qty에 더한다 → 그 수량은 다시 입고 대기(교환품이 오면 입고, 안 오면 결품).</li>
 * <li>같은 반품키로 다시 보내면 이미 처리된 줄은 건너뛴다(재시도 안전).</li>
 * </ul>
 */
@Service
public class ReceiptReturnService {
	static final String RETURN_STATUS = "RETURN";

	private final JdbcTemplate jdbc;
	private final PurchaseLedgerService ledger;
	private final ObjectMapper json;

	public ReceiptReturnService(JdbcTemplate jdbc, PurchaseLedgerService ledger, ObjectMapper json) {
		this.jdbc = jdbc;
		this.ledger = ledger;
		this.json = json;
	}

	/** 발주서의 입고 줄(반품할 수 있는 수량 포함)과 지금까지의 반품 줄 */
	public Map<String, Object> list(String account, String orderId) {
		if (account == null || account.isBlank() || orderId == null || orderId.isBlank())
			throw new IllegalArgumentException("거래처와 발주서를 확인하세요.");
		List<Map<String, Object>> receipts = jdbc.queryForList("""
				SELECT i.goods_receipt_item_id,i.purchase_order_item_id,oi.client_ord_item,
				       COALESCE(oi.product_name_snapshot,p.product_name) product_name,oi.supplier_item_code,
				       DATE_FORMAT(r.receipt_date,'%Y-%m-%d') receipt_date,i.received_qty,i.returned_qty,
				       i.received_qty-i.returned_qty returnable_qty,i.order_unit,i.base_received_qty,i.base_unit,i.unit_price,
				       i.supply_amount,i.total_amount,l.remaining_base_qty lot_remaining_base_qty,l.status lot_status,
				       l.expiration_date,i.ingredient_id,
				       @SALE_PRICE@ with_margin_unit_price,@SALE_SUPPLY@ with_margin_supply_amount,@SALE_TOTAL@ with_margin_total_amount
				  FROM tb_goods_receipt_item i
				  JOIN tb_goods_receipt r ON r.goods_receipt_id=i.goods_receipt_id
				  JOIN tb_account_purchase_order_item oi ON oi.purchase_order_item_id=i.purchase_order_item_id
				  JOIN tb_supplier_ingredient_product p ON p.supplier_product_id=i.supplier_product_id
				  LEFT JOIN tb_account_inventory_lot l ON l.goods_receipt_item_id=i.goods_receipt_item_id
				 WHERE r.account_id=? AND r.purchase_order_id=? AND r.status<>'RETURN' AND i.return_of_item_id IS NULL
				   AND i.received_qty>0 AND i.inventory_movement_id IS NOT NULL
				 ORDER BY r.receipt_date,oi.purchase_order_item_id,i.goods_receipt_item_id
				""".replace("@SALE_PRICE@", MarginRateService.saleOfSql("i.unit_price", "i.margin_rate"))
				.replace("@SALE_SUPPLY@", MarginRateService.saleOfSql("i.supply_amount", "i.margin_rate"))
				.replace("@SALE_TOTAL@", MarginRateService.saleOfSql("i.total_amount", "i.margin_rate")), account, orderId);
		List<Map<String, Object>> returns = jdbc.queryForList("""
				SELECT i.goods_receipt_item_id,i.return_of_item_id,i.purchase_order_item_id,oi.client_ord_item,
				       COALESCE(oi.product_name_snapshot,p.product_name) product_name,DATE_FORMAT(r.receipt_date,'%Y-%m-%d') return_date,
				       -i.received_qty return_qty,i.order_unit,-i.supply_amount supply_amount,-i.total_amount total_amount,
				       -@SALE_SUPPLY@ with_margin_supply_amount,-@SALE_TOTAL@ with_margin_total_amount,
				       JSON_UNQUOTE(JSON_EXTRACT(i.provider_attributes,'$.reason')) reason,
				       JSON_UNQUOTE(JSON_EXTRACT(i.provider_attributes,'$.user_id')) user_id,
				       DATE_FORMAT(i.created_at,'%Y-%m-%d %H:%i') created_at
				  FROM tb_goods_receipt_item i
				  JOIN tb_goods_receipt r ON r.goods_receipt_id=i.goods_receipt_id
				  JOIN tb_account_purchase_order_item oi ON oi.purchase_order_item_id=i.purchase_order_item_id
				  JOIN tb_supplier_ingredient_product p ON p.supplier_product_id=i.supplier_product_id
				 WHERE r.account_id=? AND r.purchase_order_id=? AND r.status='RETURN'
				 ORDER BY i.created_at,i.goods_receipt_item_id
				""".replace("@SALE_SUPPLY@", MarginRateService.saleOfSql("i.supply_amount", "i.margin_rate"))
				.replace("@SALE_TOTAL@", MarginRateService.saleOfSql("i.total_amount", "i.margin_rate")), account, orderId);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("purchase_order_id", orderId);
		result.put("receipts", receipts);
		result.put("returns", returns);
		return result;
	}

	/**
	 * 반품 등록: {account_id, purchase_order_id, return_key, return_date, reason, user_id, supplier_incident_id?,
	 * items:[{goods_receipt_item_id, return_qty}]}. return_qty는 발주단위.
	 */
	@Transactional
	public Map<String, Object> register(JsonNode body) {
		String account = required(body, "account_id"), orderId = required(body, "purchase_order_id");
		String key = required(body, "return_key");
		if (!key.matches("[A-Za-z0-9-]{1,60}"))
			throw new IllegalArgumentException("반품 요청키 형식이 올바르지 않습니다.");
		String date = required(body, "return_date");
		LocalDate.parse(date);
		String reason = body.path("reason").asText("").trim(), user = body.path("user_id").asText("").trim();
		if (reason.isEmpty())
			throw new IllegalArgumentException("반품 사유를 적어주세요.");
		if (reason.length() > 300)
			throw new IllegalArgumentException("반품 사유는 300자 이내로 적어주세요.");
		JsonNode items = body.path("items");
		if (!items.isArray() || items.isEmpty())
			throw new IllegalArgumentException("반품할 입고 품목을 고르세요.");

		List<Map<String, Object>> orders = jdbc.queryForList(
				"SELECT purchase_order_id,account_id,supplier_id,status,confirmed_at FROM tb_account_purchase_order"
						+ " WHERE account_id=? AND purchase_order_id=? FOR UPDATE", account, orderId);
		if (orders.isEmpty())
			throw new IllegalArgumentException("발주서를 찾을 수 없습니다.");
		Map<String, Object> order = orders.get(0);
		String receiptKey = "RETURN|" + orderId + "|" + key;
		String receiptId = UUID.nameUUIDFromBytes((account + "|" + order.get("supplier_id") + "|" + receiptKey)
				.getBytes(StandardCharsets.UTF_8)).toString();

		Set<String> seen = new HashSet<>();
		List<Map<String, Object>> done = new ArrayList<>();
		Set<Long> orderItems = new LinkedHashSet<>();
		boolean headerSaved = false;
		for (JsonNode item : items) {
			String lineId = required(item, "goods_receipt_item_id");
			if (!seen.add(lineId))
				throw new IllegalArgumentException("같은 입고 품목이 중복되었습니다.");
			Map<String, Object> line = lockReceiptLine(account, orderId, lineId);
			String lineKey = receiptKey + "|" + lineId;
			BigDecimal qty = number(item.path("return_qty").asText(""));
			if (qty.signum() <= 0 || qty.scale() > 3)
				throw new IllegalArgumentException("반품 수량은 양수이며 소수점 3자리 이하여야 합니다.");
			List<Map<String, Object>> prior = jdbc.queryForList(
					"SELECT goods_receipt_item_id,received_qty FROM tb_goods_receipt_item WHERE goods_receipt_id=? AND provider_line_key=?",
					receiptId, lineKey);
			if (!prior.isEmpty()) {
				// 같은 반품키 재요청: 같은 수량이면 이미 처리된 것으로 본다
				if (number(prior.get(0).get("received_qty")).negate().compareTo(qty) != 0)
					throw new IllegalArgumentException("같은 반품 요청키로 다른 수량이 들어왔습니다: " + text(line.get("product_name")));
				continue;
			}
			BigDecimal received = number(line.get("received_qty")), returnable = received.subtract(number(line.get("returned_qty")));
			if (qty.compareTo(returnable) > 0)
				throw new IllegalArgumentException("반품 수량이 반품할 수 있는 수량(" + plain(returnable) + ")보다 많습니다: "
						+ text(line.get("product_name")));
			BigDecimal base = number(line.get("base_received_qty")).multiply(qty).divide(received, 3, RoundingMode.HALF_UP);

			// LOT: 입고 단가로 빼고, 잔량보다 많이는 못 한다
			List<Map<String, Object>> lots = jdbc.queryForList(
					"SELECT inventory_lot_id,location_id,remaining_base_qty,receipt_unit_cost FROM tb_account_inventory_lot"
							+ " WHERE goods_receipt_item_id=? FOR UPDATE", line.get("goods_receipt_item_id"));
			BigDecimal unitCost;
			String location;
			if (!lots.isEmpty()) {
				Map<String, Object> lot = lots.get(0);
				BigDecimal remaining = number(lot.get("remaining_base_qty"));
				if (base.compareTo(remaining) > 0)
					throw new IllegalArgumentException("이미 사용·폐기해서 이 입고분은 " + plain(remaining) + text(line.get("base_unit"))
							+ "만 남았습니다(반품하려는 양 " + plain(base) + text(line.get("base_unit")) + "): " + text(line.get("product_name")));
				unitCost = number(lot.get("receipt_unit_cost"));
				location = text(lot.get("location_id"));
				jdbc.update("UPDATE tb_account_inventory_lot SET remaining_base_qty=remaining_base_qty-?,"
						+ "status=CASE WHEN remaining_base_qty-?<=0 THEN 'RETURNED' ELSE status END WHERE inventory_lot_id=?",
						base, base, lot.get("inventory_lot_id"));
			} else {
				BigDecimal baseReceived = number(line.get("base_received_qty"));
				unitCost = baseReceived.signum() == 0 ? BigDecimal.ZERO
						: number(line.get("supply_amount")).divide(baseReceived, 6, RoundingMode.HALF_UP);
				location = "L999";
			}

			// 재고 잔액(이동평균 역산)
			List<Map<String, Object>> balances = jdbc.queryForList(
					"SELECT inventory_balance_id,current_base_qty,average_unit_cost,inventory_amount FROM tb_account_inventory_balance"
							+ " WHERE account_id=? AND ingredient_id=? AND location_id=? FOR UPDATE",
					account, line.get("ingredient_id"), location.isBlank() ? "L999" : location);
			if (balances.isEmpty())
				throw new IllegalArgumentException("재고를 찾을 수 없습니다: " + text(line.get("product_name")));
			Map<String, Object> balance = balances.get(0);
			BigDecimal qtyBefore = number(balance.get("current_base_qty")), qtyAfter = qtyBefore.subtract(base);
			if (qtyAfter.signum() < 0)
				throw new IllegalArgumentException("현재 재고(" + plain(qtyBefore) + text(line.get("base_unit")) + ")보다 많이 반품할 수 없습니다: "
						+ text(line.get("product_name")));
			BigDecimal amount = base.multiply(unitCost).setScale(2, RoundingMode.HALF_UP);
			BigDecimal amountBefore = number(balance.get("inventory_amount")), avgBefore = number(balance.get("average_unit_cost"));
			BigDecimal amountAfter = qtyAfter.signum() == 0 ? BigDecimal.ZERO : amountBefore.subtract(amount).max(BigDecimal.ZERO);
			BigDecimal avgAfter = qtyAfter.signum() == 0 ? avgBefore : amountAfter.divide(qtyAfter, 6, RoundingMode.HALF_UP);
			jdbc.update("UPDATE tb_account_inventory_balance SET current_base_qty=?,inventory_amount=?,average_unit_cost=?,"
					+ "last_movement_at=NOW(),user_id=NULLIF(?,'') WHERE inventory_balance_id=?",
					qtyAfter, amountAfter, avgAfter, user, balance.get("inventory_balance_id"));

			// 반품 입고 문서·음수 줄(금액은 원래 줄 금액의 수량 비율)
			if (!headerSaved) {
				ObjectNode head = json.createObjectNode().put("reason", reason).put("user_id", user)
						.put("registered_at", LocalDateTime.now(ReceivingShortageService.SEOUL).toString());
				jdbc.update("""
						INSERT IGNORE INTO tb_goods_receipt(goods_receipt_id,account_id,supplier_id,supplier_account_site_id,purchase_order_id,
						  provider_receipt_key,receipt_date,status,reconciliation_status,provider_attributes,inventory_posted_at)
						VALUES(?,?,?,?,?,?,?,'RETURN','MATCHED',?,NOW())
						""", receiptId, account, order.get("supplier_id"), line.get("supplier_account_site_id"), orderId, receiptKey, date,
						head.toString());
				headerSaved = true;
			}
			BigDecimal supply = share(line.get("supply_amount"), qty, received), vat = share(line.get("vat_amount"), qty, received),
					total = share(line.get("total_amount"), qty, received);
			String movementId = UUID.randomUUID().toString();
			ObjectNode attributes = json.createObjectNode().put("reason", reason).put("user_id", user)
					.put("return_of_item_id", text(line.get("goods_receipt_item_id")));
			if (body.hasNonNull("supplier_incident_id") && !body.path("supplier_incident_id").asText().isBlank())
				attributes.put("supplier_incident_id", body.path("supplier_incident_id").asText());
			var keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
			Object[] values = { receiptId, line.get("purchase_order_item_id"), line.get("goods_receipt_item_id"), line.get("supplier_product_id"),
					lineKey, qty.negate(), line.get("order_unit"), base.negate(), line.get("base_unit"), line.get("unit_price"), supply.negate(),
					vat.negate(), total.negate(), line.get("tax_type"), text(line.get("amount_source")).isBlank() ? "SUPPLIER" : line.get("amount_source"),
					line.get("amount_check_status") == null ? null : "UNCHECKED", line.get("ingredient_id"), movementId, attributes.toString(),
					line.get("margin_rate") == null ? BigDecimal.ZERO : line.get("margin_rate") };
			jdbc.update(c -> {
				var ps = c.prepareStatement("""
						INSERT INTO tb_goods_receipt_item(goods_receipt_id,purchase_order_item_id,return_of_item_id,supplier_product_id,provider_line_key,
						  ordered_qty,received_qty,order_unit,base_received_qty,base_unit,unit_price,supply_amount,vat_amount,total_amount,
						  tax_type,amount_source,amount_check_status,ingredient_id,reconciliation_status,inventory_movement_id,provider_attributes,margin_rate)
						VALUES(?,?,?,?,?,0,?,?,?,?,?,?,?,?,?,?,?,?,'MATCHED',?,?,?)
						""", java.sql.Statement.RETURN_GENERATED_KEYS);
				for (int n = 0; n < values.length; n++)
					ps.setObject(n + 1, values[n]);
				return ps;
			}, keyHolder);
			Number returnLineId = keyHolder.getKey();
			jdbc.update("UPDATE tb_goods_receipt_item SET returned_qty=returned_qty+? WHERE goods_receipt_item_id=?", qty,
					line.get("goods_receipt_item_id"));
			jdbc.update("""
					INSERT INTO tb_account_inventory_movement(movement_id,account_id,ingredient_id,supplier_product_id,product_name_snapshot,location_id,
					  movement_type,quantity_delta,quantity_before,quantity_after,base_unit,unit_cost_snapshot,amount_delta,
					  average_unit_cost_before,average_unit_cost_after,reference_type,reference_id,movement_at,user_id)
					VALUES(?,?,?,?,?,?,'SUPPLIER_RETURN',?,?,?,?,?,?,?,?,'GOODS_RETURN',?,NOW(),NULLIF(?,''))
					""", movementId, account, line.get("ingredient_id"), line.get("supplier_product_id"), line.get("product_name"),
					location.isBlank() ? "L999" : location, base.negate(), qtyBefore, qtyAfter, line.get("base_unit"), unitCost,
					amountAfter.subtract(amountBefore), avgBefore, avgAfter, String.valueOf(returnLineId), user);

			// 발주 품목: 순 입고 수량에서 빼고 반품 누적에 더한다 → 다시 입고 대기
			jdbc.update("""
					UPDATE tb_account_purchase_order_item
					   SET received_order_qty=received_order_qty-?,returned_order_qty=returned_order_qty+?,
					       item_status=CASE WHEN received_order_qty+shortage_order_qty>=order_qty THEN 'RECEIVED'
					                        WHEN received_order_qty>0 THEN 'PARTIAL_RECEIVED'
					                        WHEN ? IS NOT NULL THEN 'CONFIRMED' ELSE 'ORDERED' END,
					       mod_at=NOW()
					 WHERE purchase_order_item_id=?
					""", qty, qty, order.get("confirmed_at"), line.get("purchase_order_item_id"));
			orderItems.add(((Number) line.get("purchase_order_item_id")).longValue());

			Map<String, Object> result = new LinkedHashMap<>();
			result.put("goods_receipt_item_id", line.get("goods_receipt_item_id"));
			result.put("return_line_id", returnLineId);
			result.put("product_name", line.get("product_name"));
			result.put("return_qty", qty);
			result.put("order_unit", line.get("order_unit"));
			result.put("base_return_qty", base);
			result.put("base_unit", line.get("base_unit"));
			result.put("inventory_amount_delta", amountAfter.subtract(amountBefore));
			result.put("supply_amount", supply.negate());
			done.add(result);
		}
		if (headerSaved)
			jdbc.update("""
					UPDATE tb_goods_receipt r
					   SET total_supply_amount=(SELECT COALESCE(SUM(i.supply_amount),0) FROM tb_goods_receipt_item i WHERE i.goods_receipt_id=r.goods_receipt_id),
					       total_vat=(SELECT COALESCE(SUM(i.vat_amount),0) FROM tb_goods_receipt_item i WHERE i.goods_receipt_id=r.goods_receipt_id),
					       total_amount=(SELECT COALESCE(SUM(i.total_amount),0) FROM tb_goods_receipt_item i WHERE i.goods_receipt_id=r.goods_receipt_id)
					 WHERE r.goods_receipt_id=?
					""", receiptId);
		String status = refreshOrder(order);
		if (body.hasNonNull("supplier_incident_id") && !body.path("supplier_incident_id").asText().isBlank() && !done.isEmpty())
			jdbc.update("UPDATE tb_supplier_incident SET status='APPLIED' WHERE supplier_incident_id=? AND account_id=? AND status='OPEN'",
					body.path("supplier_incident_id").asText(), account);
		// 공급사 청구가 이미 있으면 순 수량으로 다시 대조(반품 청구가 아직 없으면 QTY_DIFF로 보인다)
		if (!orderItems.isEmpty())
			ledger.reconcile(orderItems);
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("purchase_order_id", orderId);
		out.put("status", status);
		out.put("items", done);
		return out;
	}

	private Map<String, Object> lockReceiptLine(String account, String orderId, String lineId) {
		List<Map<String, Object>> found = jdbc.queryForList("""
				SELECT i.goods_receipt_item_id,i.purchase_order_item_id,i.supplier_product_id,i.received_qty,i.returned_qty,
				       i.base_received_qty,i.base_unit,i.order_unit,i.unit_price,i.supply_amount,i.vat_amount,i.total_amount,i.tax_type,
				       i.amount_source,i.amount_check_status,i.ingredient_id,i.inventory_movement_id,i.return_of_item_id,i.margin_rate,
				       r.supplier_account_site_id,r.status receipt_status,
				       COALESCE(oi.product_name_snapshot,oi.supplier_item_code) product_name
				  FROM tb_goods_receipt_item i
				  JOIN tb_goods_receipt r ON r.goods_receipt_id=i.goods_receipt_id
				  JOIN tb_account_purchase_order_item oi ON oi.purchase_order_item_id=i.purchase_order_item_id
				 WHERE r.account_id=? AND r.purchase_order_id=? AND i.goods_receipt_item_id=? FOR UPDATE
				""", account, orderId, lineId);
		if (found.isEmpty())
			throw new IllegalArgumentException("이 발주서의 입고 품목이 아닙니다.");
		Map<String, Object> line = found.get(0);
		if (RETURN_STATUS.equals(text(line.get("receipt_status"))) || line.get("return_of_item_id") != null
				|| number(line.get("received_qty")).signum() <= 0)
			throw new IllegalArgumentException("반품 줄은 다시 반품할 수 없습니다.");
		if (line.get("inventory_movement_id") == null || text(line.get("ingredient_id")).isBlank())
			throw new IllegalArgumentException("재고에 들어가지 않은 입고 줄은 반품할 수 없습니다: " + text(line.get("product_name")));
		return line;
	}

	/** 반품 뒤 발주서 상태: 남은 것이 없으면 RECEIVED, 입고된 게 있으면 PARTIAL_RECEIVED, 하나도 없으면 접수 상태로 */
	private String refreshOrder(Map<String, Object> order) {
		Object id = order.get("purchase_order_id");
		Map<String, Object> sums = jdbc.queryForMap("""
				SELECT SUM(CASE WHEN received_order_qty+shortage_order_qty<order_qty THEN 1 ELSE 0 END) open_count,
				       SUM(CASE WHEN received_order_qty>0 THEN 1 ELSE 0 END) received_count
				  FROM tb_account_purchase_order_item WHERE purchase_order_id=?
				""", id);
		boolean open = number(sums.get("open_count")).signum() > 0, received = number(sums.get("received_count")).signum() > 0;
		String next = !open ? (received ? "RECEIVED" : "NOT_RECEIVED")
				: received ? "PARTIAL_RECEIVED" : order.get("confirmed_at") != null ? "CONFIRMED" : "ORDERED";
		if (!next.equals(text(order.get("status"))))
			jdbc.update("UPDATE tb_account_purchase_order SET status=?,mod_at=NOW() WHERE purchase_order_id=?", next, id);
		return next;
	}

	private static BigDecimal share(Object amount, BigDecimal qty, BigDecimal received) {
		return number(amount).multiply(qty).divide(received, 2, RoundingMode.HALF_UP);
	}

	private static String plain(BigDecimal value) {
		return value.stripTrailingZeros().toPlainString();
	}
}
