package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * 고객사 이익율(2026-12-08)을 운영 DDL로 만든 임시 스키마에서 확인한다: 설정 저장(이력·같은 값 건너뜀·해제),
 * 찾는 순서(거래처 대분류 → 유형 대분류 → 거래처 → 유형, 12-10), 발주 품목 스냅샷 SQL 조각, 식재료별 이익율, 본사 설정 화면 조회.
 * the_full.tb_account(로컬 ERP 거래처)는 읽기만 한다. RUN_PURCHASE_HISTORY_DB=true.
 */
@EnabledIfEnvironmentVariable(named = "RUN_PURCHASE_HISTORY_DB", matches = "true")
class LocalMarginRateDatabaseTest {
	static final String SCHEMA = "tfo_margin_verify";

	@Test
	void marginRateLifecycleOnRealSchema() throws Exception {
		var root = Path.of("src/main/resources");
		var props = new Properties();
		try (var r = Files.newBufferedReader(root.resolve("application.properties_local"))) { props.load(r); }
		try (var r = Files.newBufferedReader(root.resolve("application-secret.properties"))) { props.load(r); }
		String url = props.getProperty("spring.datasource.url");
		assertThat(url).startsWith("jdbc:mysql://localhost:3306/the_full_order?");
		String server = url.replace("/the_full_order?", "/?allowMultiQueries=true&");
		String user = props.getProperty("spring.datasource.username"), pw = props.getProperty("spring.datasource.password");
		String ddl = Files.readString(Path.of("ddl-source/real_the_full_order_ddl.sql")).replace("the_full_order_real", SCHEMA);
		try (var admin = DriverManager.getConnection(server, user, pw); var st = admin.createStatement()) {
			st.execute("DROP DATABASE IF EXISTS " + SCHEMA);
			st.execute("CREATE DATABASE " + SCHEMA + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
			try {
				st.execute(ddl);
				while (st.getMoreResults() || st.getUpdateCount() != -1) { /* 다중 문장 결과 소비 */ }
				try (var c = DriverManager.getConnection(url.replace("/the_full_order?", "/" + SCHEMA + "?"), user, pw)) {
					run(new JdbcTemplate(new SingleConnectionDataSource(c, true)));
				}
			} finally {
				st.execute("DROP DATABASE IF EXISTS " + SCHEMA);
			}
		}
	}

	void run(JdbcTemplate jdbc) {
		var accounts = jdbc.queryForList("SELECT account_id,account_type FROM the_full.tb_account WHERE account_type IN (1,4,5) LIMIT 1");
		assumeHasAccount(accounts);
		String account = String.valueOf(accounts.get(0).get("account_id"));
		String type = String.valueOf(accounts.get(0).get("account_type"));
		var svc = new MarginRateService(jdbc);

		jdbc.update("INSERT INTO tb_supplier(supplier_code,supplier_name) VALUES('OURHOME','아워홈')");
		long supplier = jdbc.queryForObject("SELECT supplier_id FROM tb_supplier", Long.class);
		jdbc.update("INSERT INTO tb_supplier_ingredient_product(supplier_id,supplier_item_code,product_name,order_unit,package_unit,base_qty,base_unit,"
				+ "supplier_category_code,supplier_category_name,active_yn) VALUES(?,'A1','양파','BOX','g',1000,'g','01','농산류','Y'),"
				+ "(?,'A2','식용유','EA','ml',1800,'ml','05','가공류','Y')", supplier, supplier);
		long onion = jdbc.queryForObject("SELECT supplier_product_id FROM tb_supplier_ingredient_product WHERE supplier_item_code='A1'", Long.class);
		long oil = jdbc.queryForObject("SELECT supplier_product_id FROM tb_supplier_ingredient_product WHERE supplier_item_code='A2'", Long.class);

		// 설정 전 = 0%
		assertThat(svc.forAccount(account).empty()).isTrue();
		assertThat(svc.rateForProduct(svc.forAccount(account), supplier, onion)).isEqualByComparingTo("0");

		// 유형 기본값 20 + 거래처 대분류(01) 30
		svc.save(Map.of("items", List.of(
				Map.of("scope_type", "ACCOUNT_TYPE", "account_type", type, "margin_rate", "20"),
				Map.of("scope_type", "ACCOUNT", "account_id", account, "supplier_id", supplier, "category_code", "01", "category_name", "농산류", "margin_rate", "30")),
				"user_id", "HQ"));
		var rates = svc.forAccount(account);
		assertThat(svc.rateForProduct(rates, supplier, onion)).isEqualByComparingTo("30");
		assertThat(svc.rateForProduct(rates, supplier, oil)).isEqualByComparingTo("20");
		// 같은 값 다시 저장 = 새 줄 없음, 바꾸면 새 줄(이력)
		assertThat(svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", type, "margin_rate", "20.00", "user_id", "HQ")).get("saved")).isEqualTo(0);
		svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", type, "margin_rate", "25", "user_id", "HQ"));
		assertThat(svc.rateForProduct(svc.forAccount(account), supplier, oil)).isEqualByComparingTo("25");
		assertThat(svc.history(Map.of("scope_type", "ACCOUNT_TYPE"))).hasSize(2);
		// 거래처 대분류 해제 → 유형 기본값
		var clear = new HashMap<String, Object>(Map.of("scope_type", "ACCOUNT", "account_id", account, "supplier_id", supplier, "category_code", "01"));
		clear.put("margin_rate", "");
		svc.save(clear);
		assertThat(svc.rateForProduct(svc.forAccount(account), supplier, onion)).isEqualByComparingTo("25");
		assertThatThrownBy(() -> svc.save(Map.of("scope_type", "ACCOUNT", "account_id", account, "category_code", "01", "margin_rate", "10")))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", "1", "margin_rate", "-1")))
				.isInstanceOf(IllegalArgumentException.class);
		// 2026-12-10: 도소매·프랜차이즈 유형 기본값, 유형의 대분류 값은 받지 않는다
		assertThatThrownBy(() -> svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", "2", "margin_rate", "10")))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", "1", "supplier_id", supplier, "category_code", "01", "margin_rate", "10")))
				.isInstanceOf(IllegalArgumentException.class);

		// 발주 품목 스냅샷과 판매 단가 SQL 조각
		jdbc.update("INSERT INTO tb_account_purchase_order(purchase_order_id,account_id,supplier_id,client_ord,requested_delivery_date,status)"
				+ " VALUES('P1',?,?,'C1',CURDATE(),'ORDERED')", account, supplier);
		jdbc.update("INSERT INTO tb_account_purchase_order_item(purchase_order_id,client_ord_item,supplier_product_id,source_ingredient_id,supplier_item_code,"
				+ "order_qty,order_unit,base_qty_per_order_unit,base_unit,unit_price_snapshot,line_amount,item_status,margin_rate)"
				+ " VALUES('P1','1',?,'ONION','A1',3,'BOX',1000,'g',1029,3087,'ORDERED',?)", onion, svc.rateForOrder("P1", onion));
		var sale = jdbc.queryForMap("SELECT oi.margin_rate," + MarginRateService.saleUnitSql("oi") + " unit,"
				+ MarginRateService.saleOfSql("oi.line_amount", "oi.margin_rate") + " amount FROM tb_account_purchase_order_item oi");
		assertThat((BigDecimal) sale.get("margin_rate")).isEqualByComparingTo("25");
		assertThat(new BigDecimal(sale.get("unit").toString())).isEqualByComparingTo("1286"); // 1029 × 1.25 = 1286.25 → 1286
		assertThat(new BigDecimal(sale.get("amount").toString())).isEqualByComparingTo("3859");

		// 식재료별 이익율 = 마지막 발주 상품의 대분류 이익율
		assertThat(svc.ingredientRates(svc.forAccount(account), account)).containsEntry("ONION", new BigDecimal("25.00"));
		List<Map<String, Object>> stock = new ArrayList<>(List.of(new HashMap<>(Map.of("ingredient_id", "ONION", "inventory_amount", new BigDecimal("1000"))),
				new HashMap<>(Map.of("ingredient_id", "OTHER", "inventory_amount", new BigDecimal("1000")))));
		svc.addIngredientSalePrices(stock, account, "inventory_amount");
		assertThat((BigDecimal) stock.get(0).get("with_margin_inventory_amount")).isEqualByComparingTo("1250");
		assertThat((BigDecimal) stock.get(1).get("with_margin_inventory_amount")).isEqualByComparingTo("1250"); // 발주 이력 없음 = 거래처 전체

		// 재고 금액(2026-12-09): 남은 LOT는 입고 당시 이익율, LOT 없는 금액은 지금 이익율(25)
		jdbc.update("INSERT INTO tb_account_ingredient_master(account_id,ingredient_id,base_unit) VALUES(?,'ONION','g')", account);
		jdbc.update("INSERT INTO tb_goods_receipt(goods_receipt_id,account_id,supplier_id,provider_receipt_key,receipt_date) VALUES('R1',?,?,'K1',CURDATE())", account, supplier);
		jdbc.update("INSERT INTO tb_goods_receipt_item(goods_receipt_id,supplier_product_id,provider_line_key,received_qty,order_unit,base_received_qty,base_unit,margin_rate)"
				+ " VALUES('R1',?,'L20',1,'BOX',1000,'g',20),('R1',?,'L30',1,'BOX',1000,'g',30)", onion, onion);
		jdbc.update("""
				INSERT INTO tb_account_inventory_lot(account_id,ingredient_id,goods_receipt_item_id,received_date,received_base_qty,remaining_base_qty,base_unit,receipt_unit_cost)
				SELECT ?,'ONION',goods_receipt_item_id,CURDATE(),1000,500,'g',CASE provider_line_key WHEN 'L20' THEN 1 ELSE 2 END FROM tb_goods_receipt_item
				""", account);
		List<Map<String, Object>> inv = new ArrayList<>(List.of(new HashMap<>(Map.of("ingredient_id", "ONION", "inventory_amount", new BigDecimal("1800"),
				"current_base_qty", new BigDecimal("1000"), "average_unit_cost", new BigDecimal("1.8")))));
		svc.addInventorySalePrices(inv, account);
		// 1800 + 500×1×20% + 500×2×30% + (1800−1500)×25% = 2275
		assertThat((BigDecimal) inv.get(0).get("with_margin_inventory_amount")).isEqualByComparingTo("2275");
		assertThat((BigDecimal) inv.get(0).get("with_margin_average_unit_cost")).isEqualByComparingTo("2.275");
		assertThat((BigDecimal) inv.get(0).get("inventory_amount")).as("공급가 칸은 그대로(본사용)").isEqualByComparingTo("1800");
		// 장부 금액이 LOT 원가 합보다 작으면 LOT 이익 비율만 줄인다: 1000 + 400×(1000/1500)
		inv = new ArrayList<>(List.of(new HashMap<>(Map.of("ingredient_id", "ONION", "inventory_amount", new BigDecimal("1000"), "current_base_qty", new BigDecimal("1000")))));
		svc.addInventorySalePrices(inv, account);
		assertThat((BigDecimal) inv.get(0).get("with_margin_inventory_amount")).isEqualByComparingTo("1266.67");
		// 이익율을 바꿔도 이미 입고된 LOT 부분은 그대로, LOT 없는 부분만 새 이익율
		svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", type, "margin_rate", "50", "user_id", "HQ"));
		inv = new ArrayList<>(List.of(new HashMap<>(Map.of("ingredient_id", "ONION", "inventory_amount", new BigDecimal("1800"), "current_base_qty", new BigDecimal("1000")))));
		svc.addInventorySalePrices(inv, account);
		assertThat((BigDecimal) inv.get(0).get("with_margin_inventory_amount")).isEqualByComparingTo("2350"); // 1800+100+300+300×50%
		svc.save(Map.of("scope_type", "ACCOUNT_TYPE", "account_type", type, "margin_rate", "25", "user_id", "HQ"));
		assertThat(MarginRateService.supplyOf(new BigDecimal("2.5"), new BigDecimal("25"))).isEqualByComparingTo("2");

		// 본사 화면 조회
		var overview = svc.overview();
		assertThat((List<?>) overview.get("current")).isNotEmpty();
		assertThat((List<?>) overview.get("categories")).hasSize(2);
		var effective = svc.effective(account);
		assertThat((BigDecimal) effective.get("default_rate")).isEqualByComparingTo("25");
	}

	static void assumeHasAccount(List<Map<String, Object>> accounts) {
		org.junit.jupiter.api.Assumptions.assumeFalse(accounts.isEmpty(), "로컬 the_full.tb_account에 요양원·도소매·산업체 거래처가 없음");
	}
}
