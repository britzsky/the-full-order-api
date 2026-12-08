package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.sql.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import com.example.demo.mapper.OrderWorkflowMapper;
import com.example.demo.mapper.PurchaseLedgerMapper;
import com.example.demo.mapper.SupplierIntegrationMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 입고 후 공급사 반품(2026-12-08)을 로컬 MySQL 임시 스키마(tfo_return_verify, 운영 DDL)에서 실제로 돌린 뒤 지운다:
 * 입고 → 일부 사용 → 반품(재고·LOT·금액·발주 품목·발주서 상태·음수 입고 줄·이력) → 거절 조건 → 같은 키 재요청 → 교환품 재입고.
 * 로컬 the_full_order·운영 RDS는 건드리지 않는다. 실행: RUN_PURCHASE_HISTORY_DB=true
 */
@EnabledIfEnvironmentVariable(named = "RUN_PURCHASE_HISTORY_DB", matches = "true")
class LocalReceiptReturnDatabaseTest {
	static final String SCHEMA = "tfo_return_verify";
	final ObjectMapper json = new ObjectMapper();

	@Test
	void returnLifecycleOnRealSchema() throws Exception {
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
					run(c, root);
				}
			} finally {
				st.execute("DROP DATABASE IF EXISTS " + SCHEMA);
			}
		}
	}

	void run(Connection c, Path root) throws Exception {
		c.setAutoCommit(true);
		var jdbc = new JdbcTemplate(new SingleConnectionDataSource(c, true));
		var cfg = new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment("ret",
				new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), new SingleConnectionDataSource(c, true)));
		for (String file : List.of("PurchaseHistoryMapper.xml", "SupplierIntegrationMapper.xml", "PurchaseLedgerMapper.xml", "OrderWorkflowMapper.xml",
				"MenuMapper.xml", "InventoryMapper.xml"))
			try (var in = Files.newInputStream(root.resolve("mybatis-mapper/" + file))) {
				new org.apache.ibatis.builder.xml.XMLMapperBuilder(in, cfg, "mybatis-mapper/" + file, cfg.getSqlFragments()).parse();
			}
		SqlSession s = new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(cfg).openSession(true);
		var ledger = new PurchaseLedgerService(s.getMapper(PurchaseLedgerMapper.class), PurchasePriceBasis.excludingVat());
		var receipts = new ReceiptPostingService(s.getMapper(SupplierIntegrationMapper.class), s.getMapper(OrderWorkflowMapper.class));
		var returns = new ReceiptReturnService(jdbc, ledger, json);
		String today = LocalDate.now(ZoneId.of("Asia/Seoul")).toString();

		// 준비: 웰스토리·사업장·양파(기준단위 g), 상품 1박스 = 1,000g, 박스당 10,000원(면세), 발주서 P1 양파 10박스(접수·검수완료)
		jdbc.update("INSERT INTO tb_supplier(supplier_code,supplier_name) VALUES('WELSTORY','삼성웰스토리')");
		long supplier = jdbc.queryForObject("SELECT supplier_id FROM tb_supplier", Long.class);
		jdbc.update("INSERT INTO tb_supplier_site(supplier_id,external_site_code) VALUES(?,'1000123')", supplier);
		long siteMaster = jdbc.queryForObject("SELECT supplier_site_id FROM tb_supplier_site", Long.class);
		jdbc.update("INSERT INTO tb_supplier_account_site(account_id,supplier_id,supplier_site_id,external_site_code,active_yn) VALUES('A1',?,?,'1000123','Y')",
				supplier, siteMaster);
		jdbc.update("INSERT INTO tb_account_ingredient_master(account_id,ingredient_id,ingredient_name_std,base_unit) VALUES('A1','ONION','양파','g')");
		var product = new HashMap<String, Object>(Map.of("supplier_id", supplier, "supplier_item_code", "111", "product_name", "양파 1kg",
				"order_unit", "BOX", "base_qty", new BigDecimal("1000"), "base_unit", "g", "user_id", "T"));
		product.put("alt_base_qty", null); product.put("alt_base_unit", null); product.put("tax_type", "TAX_FREE");
		s.insert("com.example.demo.mapper.PurchaseHistoryMapper.insertHistoryProduct", product);
		long productId = jdbc.queryForObject("SELECT supplier_product_id FROM tb_supplier_ingredient_product WHERE supplier_item_code='111'", Long.class);
		jdbc.update("INSERT INTO tb_account_purchase_order(purchase_order_id,account_id,supplier_id,sold_to,client_ord,requested_delivery_date,status,confirmed_at,inspected_at)"
				+ " VALUES('P1','A1',?,'1000123','7261208100012301',?,'CONFIRMED',NOW(),NOW())", supplier, today);
		jdbc.update("INSERT INTO tb_account_purchase_order_item(purchase_order_id,client_ord_item,supplier_product_id,source_ingredient_id,"
				+ "supplier_item_code,product_name_snapshot,order_qty,order_unit,base_qty_per_order_unit,base_unit,unit_price_snapshot,line_amount,item_status)"
				+ " VALUES('P1','1',?,'ONION','111','양파 1kg',10,'BOX',1000,'g',10000,100000,'CONFIRMED')", productId);
		long orderItem = jdbc.queryForObject("SELECT purchase_order_item_id FROM tb_account_purchase_order_item", Long.class);

		// 1) 10박스 입고 → 재고 10,000g / 100,000원
		receipts.receive(body("{\"account_id\":\"A1\",\"purchase_order_id\":\"P1\",\"receipt_key\":\"R1\",\"receipt_date\":\"" + today
				+ "\",\"user_id\":\"u1\",\"items\":[{\"client_ord_item\":\"1\",\"received_qty\":\"10\"}]}"));
		assertThat(balance(jdbc)).containsExactly(new BigDecimal("10000.000"), new BigDecimal("100000.00"));
		long line = jdbc.queryForObject("SELECT goods_receipt_item_id FROM tb_goods_receipt_item", Long.class);
		assertThat(orderStatus(jdbc)).isEqualTo("RECEIVED");

		// 2) 3kg 사용(사용 확정 대신 LOT·잔액을 직접 줄임) → 7,000g / 70,000원, LOT 잔량 7,000g
		jdbc.update("UPDATE tb_account_inventory_lot SET remaining_base_qty=remaining_base_qty-3000");
		jdbc.update("UPDATE tb_account_inventory_balance SET current_base_qty=current_base_qty-3000,inventory_amount=inventory_amount-30000");

		// 3) 반품할 수 있는 수량·LOT 잔량 조회
		var listed = returns.list("A1", "P1");
		assertThat(rows(listed, "receipts")).singleElement().satisfies(r -> {
			assertThat((BigDecimal) r.get("returnable_qty")).isEqualByComparingTo("10");
			assertThat((BigDecimal) r.get("lot_remaining_base_qty")).isEqualByComparingTo("7000");
		});

		// 4) 2박스 반품 → 재고 5,000g / 50,000원(입고 단가 10원/g), LOT 5,000g, 발주 품목 순입고 8·반품 2, 발주서 부분 입고
		var result = returns.register(body(returnBody("K1", line, "2")));
		assertThat(result.get("status")).isEqualTo("PARTIAL_RECEIVED");
		assertThat(balance(jdbc)).containsExactly(new BigDecimal("5000.000"), new BigDecimal("50000.00"));
		assertThat(jdbc.queryForObject("SELECT remaining_base_qty FROM tb_account_inventory_lot WHERE goods_receipt_item_id=?", BigDecimal.class, line))
				.isEqualByComparingTo("5000");
		assertThat(jdbc.queryForMap("SELECT received_order_qty,returned_order_qty,item_status FROM tb_account_purchase_order_item")).satisfies(r -> {
			assertThat((BigDecimal) r.get("received_order_qty")).isEqualByComparingTo("8");
			assertThat((BigDecimal) r.get("returned_order_qty")).isEqualByComparingTo("2");
			assertThat(r.get("item_status")).isEqualTo("PARTIAL_RECEIVED");
		});
		assertThat(jdbc.queryForObject("SELECT returned_qty FROM tb_goods_receipt_item WHERE goods_receipt_item_id=?", BigDecimal.class, line))
				.isEqualByComparingTo("2");
		Map<String, Object> negative = jdbc.queryForMap("SELECT i.received_qty,i.base_received_qty,i.supply_amount,i.return_of_item_id,r.status"
				+ " FROM tb_goods_receipt_item i JOIN tb_goods_receipt r ON r.goods_receipt_id=i.goods_receipt_id WHERE i.return_of_item_id IS NOT NULL");
		assertThat((BigDecimal) negative.get("received_qty")).isEqualByComparingTo("-2");
		assertThat((BigDecimal) negative.get("base_received_qty")).isEqualByComparingTo("-2000");
		assertThat((BigDecimal) negative.get("supply_amount")).isEqualByComparingTo("-20000");
		assertThat(((Number) negative.get("return_of_item_id")).longValue()).isEqualTo(line);
		assertThat(negative.get("status")).isEqualTo("RETURN");
		assertThat(jdbc.queryForMap("SELECT quantity_delta,amount_delta,reference_type FROM tb_account_inventory_movement WHERE movement_type='SUPPLIER_RETURN'"))
				.satisfies(m -> {
					assertThat((BigDecimal) m.get("quantity_delta")).isEqualByComparingTo("-2000");
					assertThat((BigDecimal) m.get("amount_delta")).isEqualByComparingTo("-20000");
					assertThat(m.get("reference_type")).isEqualTo("GOODS_RETURN");
				});
		// 매입 합계는 순액(100,000 - 20,000)
		assertThat(jdbc.queryForObject("SELECT SUM(supply_amount) FROM tb_goods_receipt_item", BigDecimal.class)).isEqualByComparingTo("80000");

		// 5) 같은 반품키 재요청은 건너뜀(변화 없음), 같은 키에 다른 수량은 거절
		returns.register(body(returnBody("K1", line, "2")));
		assertThat(balance(jdbc).get(0)).isEqualByComparingTo("5000");
		assertThatThrownBy(() -> returns.register(body(returnBody("K1", line, "3")))).hasMessageContaining("다른 수량");

		// 6) 거절: 반품 가능 수량(8) 초과, LOT 잔량(5,000g = 5박스) 초과, 반품 줄을 다시 반품, 사유 없음
		assertThatThrownBy(() -> returns.register(body(returnBody("K2", line, "9")))).hasMessageContaining("반품할 수 있는 수량");
		assertThatThrownBy(() -> returns.register(body(returnBody("K3", line, "6")))).hasMessageContaining("이미 사용·폐기");
		long negativeId = jdbc.queryForObject("SELECT goods_receipt_item_id FROM tb_goods_receipt_item WHERE return_of_item_id IS NOT NULL", Long.class);
		assertThatThrownBy(() -> returns.register(body(returnBody("K4", negativeId, "1")))).hasMessageContaining("반품 줄은");
		assertThatThrownBy(() -> returns.register(body("{\"account_id\":\"A1\",\"purchase_order_id\":\"P1\",\"return_key\":\"K5\",\"return_date\":\""
				+ today + "\",\"items\":[{\"goods_receipt_item_id\":\"" + line + "\",\"return_qty\":\"1\"}]}"))).hasMessageContaining("사유");
		assertThat(balance(jdbc).get(0)).isEqualByComparingTo("5000");

		// 7) 교환품 2박스 재입고(검수완료 그대로) → 발주 품목 순입고 10, 발주서 입고 완료, 재고 7,000g
		receipts.receive(body("{\"account_id\":\"A1\",\"purchase_order_id\":\"P1\",\"receipt_key\":\"R2\",\"receipt_date\":\"" + today
				+ "\",\"user_id\":\"u1\",\"items\":[{\"client_ord_item\":\"1\",\"received_qty\":\"2\"}]}"));
		assertThat(orderStatus(jdbc)).isEqualTo("RECEIVED");
		assertThat(jdbc.queryForObject("SELECT received_order_qty FROM tb_account_purchase_order_item WHERE purchase_order_item_id=?", BigDecimal.class, orderItem))
				.isEqualByComparingTo("10");
		assertThat(balance(jdbc).get(0)).isEqualByComparingTo("7000");
		// 더 받는 건 여전히 막힌다(주문 10 = 순입고 10)
		assertThatThrownBy(() -> receipts.receive(body("{\"account_id\":\"A1\",\"purchase_order_id\":\"P1\",\"receipt_key\":\"R3\",\"receipt_date\":\"" + today
				+ "\",\"items\":[{\"client_ord_item\":\"1\",\"received_qty\":\"1\"}]}"))).hasMessageContaining("잔량");

		listed = returns.list("A1", "P1");
		assertThat(rows(listed, "receipts")).hasSize(2);
		assertThat(rows(listed, "returns")).singleElement().satisfies(r -> {
			assertThat((BigDecimal) r.get("return_qty")).isEqualByComparingTo("2");
			assertThat(r.get("reason")).isEqualTo("포장 파손");
		});
		// 재고 이력 화면 SQL이 반품 이력을 발주서와 함께 읽는다
		List<Map<String, Object>> history = s.selectList("com.example.demo.mapper.InventoryMapper.movements",
				new HashMap<>(Map.of("account_id", "A1", "movement_types", List.of("SUPPLIER_RETURN"), "limit", 50, "offset", 0)));
		assertThat(history).singleElement().satisfies(h -> assertThat(String.valueOf(h.get("purchase_order_id"))).isEqualTo("P1"));
	}

	String returnBody(String key, long line, String qty) {
		return "{\"account_id\":\"A1\",\"purchase_order_id\":\"P1\",\"return_key\":\"" + key + "\",\"return_date\":\""
				+ LocalDate.now(ZoneId.of("Asia/Seoul")) + "\",\"reason\":\"포장 파손\",\"user_id\":\"u1\",\"items\":[{\"goods_receipt_item_id\":\""
				+ line + "\",\"return_qty\":\"" + qty + "\"}]}";
	}

	static List<BigDecimal> balance(JdbcTemplate jdbc) {
		Map<String, Object> b = jdbc.queryForMap("SELECT current_base_qty,inventory_amount FROM tb_account_inventory_balance WHERE ingredient_id='ONION'");
		return List.of((BigDecimal) b.get("current_base_qty"), (BigDecimal) b.get("inventory_amount"));
	}

	static String orderStatus(JdbcTemplate jdbc) {
		return jdbc.queryForObject("SELECT status FROM tb_account_purchase_order WHERE purchase_order_id='P1'", String.class);
	}

	@SuppressWarnings("unchecked")
	static List<Map<String, Object>> rows(Map<String, Object> result, String key) {
		return (List<Map<String, Object>>) result.get(key);
	}

	JsonNode body(String text) throws Exception {
		return json.readTree(text);
	}
}
