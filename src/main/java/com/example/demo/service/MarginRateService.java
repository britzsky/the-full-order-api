package com.example.demo.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 고객사 이익율(2026-12-08 사용자 결정, 본사만 설정). 표 tb_account_margin_rate는 INSERT만 한다(같은 범위의 최신 줄이 현재 값 = 이력).
 * <ul>
 * <li>범위(2026-12-10 사용자 결정): 거래처 유형 기본값(ACCOUNT_TYPE)은 요양원 1·산업체 4·학교 5의 '전체' 한 값만(도소매·프랜차이즈는 유형 기본값 없음) /
 * 거래처 개별(ACCOUNT, 모든 유형): '이 거래처 전체' + 필요하면 공급사 상품 대분류(supplier_category_code) 몇 개만 따로.</li>
 * <li>분류: supplier_id 0·category_code '' = 전체.</li>
 * <li>찾는 순서: 거래처+대분류 → 거래처+공급사 전체 → 거래처 전체 → 유형 기본값(1·4·5만) → 0%(공급가 그대로).
 * 거래처 '전체'를 넣으면 따로 넣지 않은 대분류는 모두 그 값을 따른다. 예전에 저장된 유형의 대분류·공급사 줄, 도소매·프랜차이즈 유형 기본값은 쓰지 않는다.
 * margin_rate NULL 줄 = 그 범위 설정 해제(다음 순서로 넘어감).</li>
 * <li>판매 단가 = 공급가 × (1 + 이익율/100), 1원 반올림. 과세 부가세는 그 금액의 10%.</li>
 * <li>발주서를 만들 때 품목에 margin_rate를 스냅샷(이미 만든 발주서는 이익율이 바뀌어도 그대로). 공급사 전송·내부 매입은 공급가.</li>
 * </ul>
 */
@Service
public class MarginRateService {
	public static final String ACCOUNT_TYPE = "ACCOUNT_TYPE", ACCOUNT = "ACCOUNT";
	/** 유형 기본값을 두는 거래처 유형: 요양원 1·산업체 4·학교 5(2026-12-10 사용자 결정). 도소매 2·프랜차이즈 3은 거래처마다 정한다. */
	public static final List<String> DEFAULT_TYPES = List.of("1", "4", "5");
	private final JdbcTemplate jdbc;

	public MarginRateService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 한 거래처에 적용되는 현재 이익율 묶음(거래처 개별 + 그 유형 기본값). */
	public record Rates(String accountId, String accountType, Map<String, BigDecimal> account, Map<String, BigDecimal> type) {
		public static final Rates NONE = new Rates("", "", Map.of(), Map.of());

		/** 공급사 상품 대분류의 이익율(%). 설정이 없으면 0. */
		public BigDecimal rate(Object supplierId, Object categoryCode) {
			String supplier = supplierId == null ? "0" : String.valueOf(supplierId).trim();
			String category = categoryCode == null ? "" : String.valueOf(categoryCode).trim();
			for (String k : List.of(key(supplier, category), key(supplier, ""), key("0", ""))) {
				BigDecimal v = account.get(k);
				if (v != null) return v;
			}
			BigDecimal v = DEFAULT_TYPES.contains(accountType) ? type.get(key("0", "")) : null;
			return v == null ? BigDecimal.ZERO : v;
		}

		public boolean empty() {
			return account.values().stream().allMatch(Objects::isNull) && (!DEFAULT_TYPES.contains(accountType) || type.get(key("0", "")) == null);
		}
	}

	static String key(Object supplierId, Object categoryCode) {
		String supplier = supplierId == null || String.valueOf(supplierId).isBlank() ? "0" : String.valueOf(supplierId).trim();
		return supplier + "|" + (categoryCode == null ? "" : String.valueOf(categoryCode).trim());
	}

	/** SQL 조각: 발주 품목(별칭 alias)의 스냅샷 이익율 포함 단가. 이익율 0이면 공급가 그대로. */
	public static String saleUnitSql(String alias) {
		return "(CASE WHEN " + alias + ".margin_rate=0 THEN " + alias + ".unit_price_snapshot ELSE ROUND(" + alias
				+ ".unit_price_snapshot*(1+" + alias + ".margin_rate/100)) END)";
	}

	/** SQL 조각: 금액 식 expr을 이익율 식 rate(%)만큼 올린 값(원 미만 반올림). 이익율 0이면 그대로. */
	public static String saleOfSql(String expr, String rate) {
		return "(CASE WHEN COALESCE(" + rate + ",0)=0 THEN " + expr + " ELSE ROUND((" + expr + ")*(1+" + rate + "/100)) END)";
	}

	/** 판매 단가 = 공급가 × (1+이익율/100), 1원 반올림. 이익율 0이면 공급가 그대로(소수 유지). */
	public static BigDecimal salePrice(BigDecimal price, BigDecimal rate) {
		if (price == null) return null;
		if (rate == null || rate.signum() == 0) return price;
		return price.multiply(BigDecimal.ONE.add(rate.movePointLeft(2))).setScale(0, RoundingMode.HALF_UP);
	}

	public static BigDecimal salePrice(Object price, Object rate) {
		return salePrice(decimal(price), decimal(rate));
	}

	/** 판매 금액 = 판매 단가 × 수량(원 미만 반올림). */
	public static BigDecimal saleAmount(Object price, Object qty, Object rate) {
		BigDecimal unit = salePrice(price, rate), q = decimal(qty);
		if (unit == null || q == null) return null;
		return unit.multiply(q).setScale(0, RoundingMode.HALF_UP);
	}

	/** 공급가 금액을 이익율만큼 올린 금액(단가를 모를 때: 재고·식단 원가 합계 등). 원 미만 반올림. */
	public static BigDecimal saleOfAmount(Object amount, Object rate) {
		BigDecimal a = decimal(amount), r = decimal(rate);
		if (a == null) return null;
		if (r == null || r.signum() == 0) return a;
		return a.multiply(BigDecimal.ONE.add(r.movePointLeft(2))).setScale(0, RoundingMode.HALF_UP);
	}

	static BigDecimal decimal(Object v) {
		if (v == null) return null;
		if (v instanceof BigDecimal b) return b;
		String s = String.valueOf(v).trim().replace(",", "");
		if (s.isEmpty()) return null;
		try {
			return new BigDecimal(s);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/** 거래처 유형(the_full.tb_account.account_type). 발주 앱 전용 거래처(tb_order_account)는 유형이 없어 빈 값. */
	public String accountType(String accountId) {
		if (accountId == null || accountId.isBlank()) return "";
		var rows = jdbc.queryForList("SELECT account_type FROM the_full.tb_account WHERE account_id=? LIMIT 1", accountId);
		Object v = rows.isEmpty() ? null : rows.get(0).get("account_type");
		return v == null ? "" : String.valueOf(v).trim();
	}

	/** 거래처의 현재 이익율 묶음. 설정 표가 아직 없는 DB(반영 SQL 전)에서는 0%로 동작한다. */
	public Rates forAccount(String accountId) {
		if (accountId == null || accountId.isBlank()) return Rates.NONE;
		String type = accountType(accountId);
		Map<String, BigDecimal> account = new HashMap<>(), typeRates = new HashMap<>();
		List<Map<String, Object>> rows;
		try {
			rows = jdbc.queryForList("""
					SELECT r.scope_type,r.supplier_id,r.category_code,r.margin_rate
					  FROM tb_account_margin_rate r
					  JOIN (SELECT MAX(margin_rate_id) id FROM tb_account_margin_rate
					         WHERE (scope_type='ACCOUNT' AND account_id=?) OR (scope_type='ACCOUNT_TYPE' AND account_type=?)
					         GROUP BY scope_type,supplier_id,category_code) m ON m.id=r.margin_rate_id
					""", accountId, type.isEmpty() ? -1 : Integer.parseInt(type));
		} catch (org.springframework.jdbc.BadSqlGrammarException e) {
			return Rates.NONE;
		}
		for (var r : rows) {
			var target = ACCOUNT.equals(r.get("scope_type")) ? account : typeRates;
			target.put(key(r.get("supplier_id"), r.get("category_code")), decimal(r.get("margin_rate")));
		}
		return new Rates(accountId, type, account, typeRates);
	}

	/** 공급사 상품 하나의 (supplier_id, 대분류). */
	public Map<String, Object> productCategory(Object supplierProductId) {
		if (supplierProductId == null || String.valueOf(supplierProductId).isBlank()) return Map.of();
		try {
			var rows = jdbc.queryForList("SELECT supplier_id,supplier_category_code FROM tb_supplier_ingredient_product WHERE supplier_product_id=?",
					String.valueOf(supplierProductId));
			return rows.isEmpty() ? Map.of() : rows.get(0);
		} catch (org.springframework.jdbc.BadSqlGrammarException e) {
			return Map.of();
		}
	}

	/** 상품 하나에 적용할 이익율(%). */
	public BigDecimal rateForProduct(Rates rates, Object supplierId, Object supplierProductId) {
		if (rates == null || rates.empty()) return BigDecimal.ZERO;
		var category = productCategory(supplierProductId);
		Object supplier = category.getOrDefault("supplier_id", supplierId);
		return rates.rate(supplier, category.get("supplier_category_code"));
	}

	/** 발주서(purchase_order_id)의 거래처 기준으로 상품 하나의 이익율(%). */
	public BigDecimal rateForOrder(Object purchaseOrderId, Object supplierProductId) {
		var rows = jdbc.queryForList("SELECT account_id,supplier_id FROM tb_account_purchase_order WHERE purchase_order_id=?", text(purchaseOrderId));
		if (rows.isEmpty()) return BigDecimal.ZERO;
		return rateForProduct(forAccount(text(rows.get(0).get("account_id"))), rows.get(0).get("supplier_id"), supplierProductId);
	}

	/**
	 * 행 목록에 판매가 칸을 붙인다(현장 화면 표시용). priceKeys의 각 칸 X에 대해 with_margin_X를 추가하고 margin_rate를 넣는다.
	 * 행에 margin_rate가 이미 있으면(발주서 스냅샷) 그 값을 쓰고, 없으면 supplier_id·supplier_category_code로 현재 이익율을 찾는다.
	 */
	public void addSalePrices(List<Map<String, Object>> rows, Rates rates, String... priceKeys) {
		if (rows == null) return;
		for (var row : rows) {
			BigDecimal rate = decimal(row.get("margin_rate"));
			if (rate == null) rate = rates == null ? BigDecimal.ZERO : rates.rate(row.get("supplier_id"), row.get("supplier_category_code"));
			row.put("margin_rate", rate);
			for (String k : priceKeys)
				if (row.containsKey(k)) row.put("with_margin_" + k, salePrice(row.get(k), rate));
		}
	}

	/**
	 * 식재료별 현재 이익율(재고 금액·식단 원가처럼 상품이 아니라 식재료 단위 금액용). 그 식재료로 가장 최근 발주한 상품의 대분류 이익율,
	 * 발주한 적 없으면 거래처 전체 이익율. 이익율 설정이 없는 거래처는 조회하지 않고 빈 Map(전부 0%).
	 */
	public Map<String, BigDecimal> ingredientRates(Rates rates, String accountId) {
		if (rates == null || rates.empty()) return Map.of();
		Map<String, BigDecimal> out = new HashMap<>();
		for (var r : jdbc.queryForList("""
				SELECT oi.source_ingredient_id ingredient_id,p.supplier_id,p.supplier_category_code
				  FROM (SELECT oi2.source_ingredient_id,MAX(oi2.purchase_order_item_id) item_id
				          FROM tb_account_purchase_order po JOIN tb_account_purchase_order_item oi2 ON oi2.purchase_order_id=po.purchase_order_id
				         WHERE po.account_id=? AND oi2.source_ingredient_id IS NOT NULL AND oi2.source_ingredient_id<>''
				         GROUP BY oi2.source_ingredient_id) last
				  STRAIGHT_JOIN tb_account_purchase_order_item oi ON oi.purchase_order_item_id=last.item_id
				  JOIN tb_supplier_ingredient_product p ON p.supplier_product_id=oi.supplier_product_id
				""", accountId))
			out.put(text(r.get("ingredient_id")), rates.rate(r.get("supplier_id"), r.get("supplier_category_code")));
		return out;
	}

	/** 식재료 단위 행(ingredient_id)에 이익율 포함 금액 with_margin_X를 붙인다. 설정 없는 거래처는 아무것도 하지 않는다. */
	public void addIngredientSalePrices(List<Map<String, Object>> rows, String accountId, String... keys) {
		if (rows == null || rows.isEmpty()) return;
		Rates rates = forAccount(accountId);
		if (rates.empty()) return;
		Map<String, BigDecimal> byIngredient = ingredientRates(rates, accountId);
		BigDecimal fallback = rates.rate(0, "");
		for (var row : rows) {
			BigDecimal rate = byIngredient.getOrDefault(text(row.get("ingredient_id")), fallback);
			for (String k : keys)
				if (row.containsKey(k) && row.get(k) != null) row.put("with_margin_" + k, saleOfExact(row.get(k), rate));
		}
	}

	/**
	 * 재고 목록(식재료당 한 줄)의 이익율 포함 재고 금액·평균 단가(2026-12-09 사용자 결정: 입고 당시 이익율 그대로).
	 * 남은 LOT마다 "남은 수량 × LOT 입고 단가 × (1 + 그 입고 줄 margin_rate)"를 더한다. 직접 구매 LOT(입고 줄 없음)는 0%(현장이 직접 산 값).
	 * LOT로 설명되지 않는 나머지(기초재고·이동평균 차이)는 그 식재료의 지금 이익율. 결과는 with_margin_inventory_amount·with_margin_average_unit_cost.
	 * 이익율 설정이 지금 없어도 예전 발주로 고정된 이익율이 있을 수 있어 항상 계산한다. DB 저장값은 바꾸지 않는다(공급가 그대로).
	 */
	public void addInventorySalePrices(List<Map<String, Object>> rows, String accountId) {
		if (rows == null || rows.isEmpty() || accountId == null || accountId.isBlank()) return;
		Map<String, BigDecimal[]> lots = new HashMap<>();
		for (var r : jdbc.queryForList("""
				SELECT l.ingredient_id,
				       SUM(l.remaining_base_qty*l.receipt_unit_cost) lot_value,
				       SUM(l.remaining_base_qty*l.receipt_unit_cost*COALESCE(gri.margin_rate,0)/100) lot_margin
				  FROM tb_account_inventory_lot l
				  LEFT JOIN tb_goods_receipt_item gri ON gri.goods_receipt_item_id=l.goods_receipt_item_id
				 WHERE l.account_id=? AND l.remaining_base_qty>0 AND l.status NOT IN ('CONSUMED','RETURNED','DISCARDED')
				 GROUP BY l.ingredient_id
				""", accountId))
			lots.put(text(r.get("ingredient_id")), new BigDecimal[] { decimal(r.get("lot_value")), decimal(r.get("lot_margin")) });
		Rates rates = forAccount(accountId);
		Map<String, BigDecimal> current = rates.empty() ? Map.of() : ingredientRates(rates, accountId);
		BigDecimal fallback = rates.rate(0, "");
		for (var row : rows) {
			String ingredient = text(row.get("ingredient_id"));
			BigDecimal amount = decimal(row.get("inventory_amount"));
			if (amount == null) amount = BigDecimal.ZERO;
			BigDecimal[] lot = lots.getOrDefault(ingredient, new BigDecimal[] { BigDecimal.ZERO, BigDecimal.ZERO });
			BigDecimal lotValue = lot[0] == null ? BigDecimal.ZERO : lot[0], lotMargin = lot[1] == null ? BigDecimal.ZERO : lot[1];
			BigDecimal rest = amount.subtract(lotValue);
			// 평균단가 장부 금액이 LOT 원가 합보다 작으면(조정·폐기 등) LOT 이익율 비율만 남기고 줄인다
			if (rest.signum() < 0) {
				lotMargin = lotValue.signum() > 0 && amount.signum() > 0
						? lotMargin.multiply(amount).divide(lotValue, 6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
				rest = BigDecimal.ZERO;
			}
			BigDecimal restRate = current.getOrDefault(ingredient, fallback);
			BigDecimal sale = amount.add(lotMargin).add(rest.multiply(restRate.movePointLeft(2))).setScale(2, RoundingMode.HALF_UP);
			row.put("with_margin_inventory_amount", sale);
			BigDecimal qty = decimal(row.get("current_base_qty"));
			if (row.containsKey("average_unit_cost"))
				row.put("with_margin_average_unit_cost", qty == null || qty.signum() == 0
						? saleOfExact(row.get("average_unit_cost"), restRate)
						: sale.divide(qty, 6, RoundingMode.HALF_UP).max(BigDecimal.ZERO));
			// 기초재고 입력용 추정 단가도 현장에는 이익율 포함으로(지금 이익율 — 아직 고정된 발주가 없는 값)
			if (row.get("estimated_unit_cost") != null) row.put("with_margin_estimated_unit_cost", saleOfExact(row.get("estimated_unit_cost"), restRate));
		}
	}

	/**
	 * 재고 이력 줄: 줄의 margin_rate(SQL이 근거로 찾은 입고 당시 이익율, 못 찾으면 NULL)를 쓰고, NULL이면 그 식재료의 지금 이익율.
	 * keys마다 with_margin_X를 붙인다. margin_rate는 현장 응답에서 빠진다(SalePriceResponseAdvice).
	 */
	public void addSnapshotSalePrices(List<Map<String, Object>> rows, String accountId, String... keys) {
		if (rows == null || rows.isEmpty()) return;
		Rates rates = forAccount(accountId);
		Map<String, BigDecimal> current = null;
		BigDecimal fallback = rates.rate(0, "");
		for (var row : rows) {
			BigDecimal rate = decimal(row.get("margin_rate"));
			if (rate == null) {
				if (current == null) current = rates.empty() ? Map.of() : ingredientRates(rates, accountId);
				rate = current.getOrDefault(text(row.get("ingredient_id")), fallback);
			}
			row.put("margin_rate", rate);
			for (String k : keys)
				if (row.get(k) != null) row.put("with_margin_" + k, saleOfExact(row.get(k), rate));
		}
	}

	/** 현장이 이익율 포함가로 입력한 단가를 공급가로 되돌린다(기초재고 단가 등). 1원 미만 소수 6자리. */
	public static BigDecimal supplyOf(BigDecimal saleValue, BigDecimal rate) {
		if (saleValue == null || rate == null || rate.signum() == 0) return saleValue;
		return saleValue.divide(BigDecimal.ONE.add(rate.movePointLeft(2)), 6, RoundingMode.HALF_UP);
	}

	/** 식재료별 지금 이익율 찾기(여러 식재료를 한 번에). 이익율이 없으면 0. */
	public java.util.function.Function<Object, BigDecimal> currentIngredientRates(String accountId) {
		Rates rates = forAccount(accountId);
		if (rates.empty()) return id -> BigDecimal.ZERO;
		Map<String, BigDecimal> current = ingredientRates(rates, accountId);
		BigDecimal fallback = rates.rate(0, "");
		return id -> current.getOrDefault(text(id), fallback);
	}

	/** 한 식재료의 지금 이익율(식재료 마지막 발주 상품 대분류 → 거래처 전체). */
	public BigDecimal currentIngredientRate(String accountId, String ingredientId) {
		Rates rates = forAccount(accountId);
		if (rates.empty()) return BigDecimal.ZERO;
		return ingredientRates(rates, accountId).getOrDefault(text(ingredientId), rates.rate(0, ""));
	}

	/** 단가(원/g 같은 작은 단위 포함)는 반올림하지 않고 비율만 곱한다(소수 6자리). 금액 합계 화면용. */
	public static BigDecimal saleOfExact(Object amount, BigDecimal rate) {
		BigDecimal a = decimal(amount);
		if (a == null || rate == null || rate.signum() == 0) return a;
		BigDecimal v = a.multiply(BigDecimal.ONE.add(rate.movePointLeft(2))).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros();
		return v.scale() < 0 ? v.setScale(0) : v; // 1.2E+3 같은 표기가 JSON에 나가지 않게
	}

	// ---------- 본사 설정 화면 ----------

	/** 설정 화면: 유형 기본값·거래처 개별의 현재 값, 공급사 대분류 목록(상품 수), 거래처 목록. */
	public Map<String, Object> overview() {
		var current = jdbc.queryForList("""
				SELECT r.margin_rate_id,r.scope_type,r.account_type,r.account_id,r.supplier_id,r.category_code,r.category_name,r.margin_rate,r.user_id,
				       DATE_FORMAT(r.created_at,'%Y-%m-%d %H:%i') created_at,
				       COALESCE((SELECT a.account_name FROM the_full.tb_account a WHERE a.account_id=r.account_id LIMIT 1),
				                (SELECT oa.account_name FROM tb_order_account oa WHERE oa.account_id=r.account_id LIMIT 1)) account_name,
				       (SELECT a.account_type FROM the_full.tb_account a WHERE a.account_id=r.account_id LIMIT 1) account_type_of_account,
				       s.supplier_name
				  FROM tb_account_margin_rate r
				  JOIN (SELECT MAX(margin_rate_id) id FROM tb_account_margin_rate
				         GROUP BY scope_type,account_type,account_id,supplier_id,category_code) m ON m.id=r.margin_rate_id
				  LEFT JOIN tb_supplier s ON s.supplier_id=r.supplier_id
				 WHERE r.margin_rate IS NOT NULL
				 ORDER BY r.scope_type DESC,r.account_type,account_name,r.supplier_id,r.category_code
				""");
		var categories = jdbc.queryForList("""
				SELECT p.supplier_id,s.supplier_code,s.supplier_name,p.supplier_category_code category_code,
				       MAX(p.supplier_category_name) category_name,COUNT(*) product_count
				  FROM tb_supplier_ingredient_product p JOIN tb_supplier s ON s.supplier_id=p.supplier_id
				 WHERE p.supplier_category_code IS NOT NULL AND p.active_yn='Y'
				 GROUP BY p.supplier_id,s.supplier_code,s.supplier_name,p.supplier_category_code
				 ORDER BY p.supplier_id,p.supplier_category_code
				""");
		var accounts = jdbc.queryForList("""
				SELECT a.account_id,a.account_name,a.account_type FROM the_full.tb_account a
				 WHERE a.account_type IN (1,2,3,4,5) AND COALESCE(a.del_yn,'N')<>'Y'
				 ORDER BY a.account_type,a.account_name
				""");
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("current", current);
		out.put("categories", categories);
		out.put("accounts", accounts);
		out.put("account_types", List.of(Map.of("account_type", 1, "name", "요양원"), Map.of("account_type", 2, "name", "도소매"),
				Map.of("account_type", 3, "name", "프랜차이즈"), Map.of("account_type", 4, "name", "산업체"),
				Map.of("account_type", 5, "name", "학교")));
		return out;
	}

	/** 변경 이력(최근 순 최대 500). scope_type·account_type·account_id로 좁힐 수 있다. */
	public List<Map<String, Object>> history(Map<String, Object> p) {
		StringBuilder sql = new StringBuilder("""
				SELECT r.margin_rate_id,r.scope_type,r.account_type,r.account_id,r.supplier_id,s.supplier_name,r.category_code,r.category_name,
				       r.margin_rate,r.user_id,DATE_FORMAT(r.created_at,'%Y-%m-%d %H:%i:%s') created_at,
				       COALESCE((SELECT a.account_name FROM the_full.tb_account a WHERE a.account_id=r.account_id LIMIT 1),
				                (SELECT oa.account_name FROM tb_order_account oa WHERE oa.account_id=r.account_id LIMIT 1)) account_name
				  FROM tb_account_margin_rate r LEFT JOIN tb_supplier s ON s.supplier_id=r.supplier_id WHERE 1=1
				""");
		List<Object> args = new ArrayList<>();
		for (String k : List.of("scope_type", "account_type", "account_id")) {
			String v = text(p.get(k));
			if (!v.isEmpty()) {
				sql.append(" AND r.").append(k).append("=?");
				args.add(v);
			}
		}
		sql.append(" ORDER BY r.margin_rate_id DESC LIMIT 500");
		return jdbc.queryForList(sql.toString(), args.toArray());
	}

	/**
	 * 설정 저장(새 줄 = 이력). body: scope_type(ACCOUNT_TYPE|ACCOUNT), account_type 또는 account_id, supplier_id(0=전체),
	 * category_code(''=전체), category_name, margin_rate(빈 값/null = 해제), user_id. 여러 줄은 items 배열로.
	 */
	@Transactional
	public Map<String, Object> save(Map<String, Object> body) {
		List<Map<String, Object>> items = new ArrayList<>();
		if (body.get("items") instanceof List<?> list) {
			for (Object o : list)
				if (o instanceof Map<?, ?> m) {
					Map<String, Object> row = new LinkedHashMap<>();
					m.forEach((k, v) -> row.put(String.valueOf(k), v));
					row.putIfAbsent("user_id", body.get("user_id"));
					items.add(row);
				}
		} else items.add(body);
		if (items.isEmpty()) throw new IllegalArgumentException("저장할 이익율이 없습니다.");
		int saved = 0;
		for (var item : items) {
			String scope = text(item.get("scope_type"));
			String accountType = text(item.get("account_type")), accountId = text(item.get("account_id"));
			if (ACCOUNT_TYPE.equals(scope)) {
				if (!DEFAULT_TYPES.contains(accountType)) throw new IllegalArgumentException("유형 기본값은 요양원·산업체·학교만 정합니다. 도소매·프랜차이즈는 거래처를 골라 넣어 주세요.");
				if (!text(item.get("category_code")).isEmpty() || !List.of("", "0").contains(text(item.get("supplier_id"))))
					throw new IllegalArgumentException("유형 기본값은 전체 한 값만 정합니다. 대분류는 거래처를 골라 넣어 주세요.");
				accountId = "";
			} else if (ACCOUNT.equals(scope)) {
				if (accountId.isEmpty()) throw new IllegalArgumentException("거래처를 선택해 주세요.");
				accountType = "";
			} else throw new IllegalArgumentException("이익율 범위(scope_type)를 확인해 주세요.");
			String supplierId = text(item.get("supplier_id"));
			if (supplierId.isEmpty()) supplierId = "0";
			String category = text(item.get("category_code"));
			if (!category.isEmpty() && "0".equals(supplierId)) throw new IllegalArgumentException("대분류는 공급사와 함께 지정해 주세요.");
			String rateText = text(item.get("margin_rate"));
			BigDecimal rate = rateText.isEmpty() ? null : decimal(rateText);
			if (!rateText.isEmpty() && rate == null) throw new IllegalArgumentException("이익율은 숫자로 입력해 주세요.");
			if (rate != null && (rate.signum() < 0 || rate.compareTo(new BigDecimal("1000")) >= 0 || rate.scale() > 2 && rate.stripTrailingZeros().scale() > 2))
				throw new IllegalArgumentException("이익율은 0 이상 1000 미만, 소수 둘째 자리까지 입력해 주세요.");
			// 같은 값이면 새 줄을 만들지 않는다(이력이 불필요하게 늘지 않게)
			var latest = jdbc.queryForList("""
					SELECT margin_rate FROM tb_account_margin_rate
					 WHERE scope_type=? AND COALESCE(account_type,-1)=? AND COALESCE(account_id,'')=? AND supplier_id=? AND category_code=?
					 ORDER BY margin_rate_id DESC LIMIT 1
					""", scope, accountType.isEmpty() ? -1 : Integer.parseInt(accountType), accountId, Long.parseLong(supplierId), category);
			if (!latest.isEmpty()) {
				BigDecimal before = decimal(latest.get(0).get("margin_rate"));
				if (before == null ? rate == null : rate != null && before.compareTo(rate) == 0) continue;
			} else if (rate == null) continue;
			jdbc.update("""
					INSERT INTO tb_account_margin_rate(scope_type,account_type,account_id,supplier_id,category_code,category_name,margin_rate,user_id)
					VALUES(?,?,?,?,?,?,?,?)
					""", scope, accountType.isEmpty() ? null : Integer.parseInt(accountType), accountId.isEmpty() ? null : accountId,
					Long.parseLong(supplierId), category, emptyToNull(text(item.get("category_name"))), rate,
					emptyToNull(text(item.get("user_id"))));
			saved++;
		}
		return Map.of("code", 200, "saved", saved);
	}

	/** 한 거래처에 지금 적용되는 이익율(본사 확인용): 전체·공급사 대분류별. */
	public Map<String, Object> effective(String accountId) {
		if (accountId == null || accountId.isBlank()) throw new IllegalArgumentException("account_id가 필요합니다.");
		Rates rates = forAccount(accountId);
		var categories = jdbc.queryForList("""
				SELECT p.supplier_id,s.supplier_name,p.supplier_category_code category_code,MAX(p.supplier_category_name) category_name
				  FROM tb_supplier_ingredient_product p JOIN tb_supplier s ON s.supplier_id=p.supplier_id
				 WHERE p.supplier_category_code IS NOT NULL AND p.active_yn='Y'
				 GROUP BY p.supplier_id,s.supplier_name,p.supplier_category_code ORDER BY p.supplier_id,p.supplier_category_code
				""");
		for (var c : categories) c.put("margin_rate", rates.rate(c.get("supplier_id"), c.get("category_code")));
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("account_id", accountId);
		out.put("account_type", rates.accountType());
		out.put("default_rate", rates.rate(0, ""));
		out.put("categories", categories);
		return out;
	}

	static String text(Object v) {
		return v == null ? "" : String.valueOf(v).trim();
	}

	static String emptyToNull(String v) {
		return v == null || v.isEmpty() ? null : v;
	}
}
