package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * 로컬 MySQL 임시 스키마(tfo_oc_verify)를 운영 DDL로 만들어 주문 변경 이력·주문 대사 대상·사용량 0 검사 SQL을 실제로 돌리고 지운다.
 * 로컬 the_full_order·개발·운영 DB는 건드리지 않고 공급사도 부르지 않는다. 실행: RUN_ORDER_CHANGE_DB=true
 */
@EnabledIfEnvironmentVariable(named = "RUN_ORDER_CHANGE_DB", matches = "true")
class LocalOrderChangeDatabaseTest {
	static final String SCHEMA = "tfo_oc_verify";
	static final String OC = "com.example.demo.mapper.OrderChangeMapper.";
	static final String OW = "com.example.demo.mapper.OrderWorkflowMapper.";

	@Test
	void changeHistoryReconcileTargetsAndZeroUsageOnRealSchema() throws Exception {
		var root = Path.of("src/main/resources");
		var props = new Properties();
		try (var r = Files.newBufferedReader(root.resolve("application.properties_local"))) { props.load(r); }
		try (var r = Files.newBufferedReader(root.resolve("application-secret.properties"))) { props.load(r); }
		String url = props.getProperty("spring.datasource.url");
		assertThat(url).startsWith("jdbc:mysql://localhost:3306/the_full_order?");
		String user = props.getProperty("spring.datasource.username"), pw = props.getProperty("spring.datasource.password");
		String ddl = Files.readString(Path.of("ddl-source/real_the_full_order_ddl.sql")).replace("the_full_order_real", SCHEMA);
		try (var admin = DriverManager.getConnection(url.replace("/the_full_order?", "/?allowMultiQueries=true&"), user, pw);
				var st = admin.createStatement()) {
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
		var ds = new SingleConnectionDataSource(c, true);
		var jdbc = new JdbcTemplate(ds);
		var cfg = new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment("oc",
				new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), ds));
		cfg.setLocalCacheScope(org.apache.ibatis.session.LocalCacheScope.STATEMENT);
		for (String file : List.of("OrderChangeMapper.xml", "OrderWorkflowMapper.xml", "MenuMapper.xml", "MealPlanV2Mapper.xml"))
			try (var in = Files.newInputStream(root.resolve("mybatis-mapper/" + file))) {
				new org.apache.ibatis.builder.xml.XMLMapperBuilder(in, cfg, "mybatis-mapper/" + file, cfg.getSqlFragments()).parse();
			}
		SqlSession s = new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(cfg).openSession(c);
		jdbc.execute("SET FOREIGN_KEY_CHECKS=0");
		orderChange(jdbc, s);
		zeroUsage(jdbc, s);
	}

	private void orderChange(JdbcTemplate jdbc, SqlSession s) {
		jdbc.update("INSERT INTO tb_supplier(supplier_code,supplier_name) VALUES('WELSTORY','삼성웰스토리')");
		long supplier = jdbc.queryForObject("SELECT supplier_id FROM tb_supplier", Long.class);
		// 한 달 전에 보낸 주문이라도 변경 결과를 모르면 대사 대상
		jdbc.update("""
				INSERT INTO tb_account_purchase_order(purchase_order_id,account_id,supplier_id,client_ord,requested_delivery_date,status,ordered_at,created_at)
				VALUES('PO1','A1',?,'C1',CURRENT_DATE,'ORDERED',DATE_SUB(NOW(),INTERVAL 30 DAY),DATE_SUB(NOW(),INTERVAL 30 DAY))""", supplier);
		jdbc.update("""
				INSERT INTO tb_account_purchase_order_item(purchase_order_id,client_ord_item,supplier_product_id,supplier_item_code,order_qty,order_unit,
				  base_qty_per_order_unit,base_unit,unit_price_snapshot,line_amount,item_status)
				VALUES('PO1','1',1,'P1',5,'EA',1,'EA',100,500,'ORDERED')""");
		var key = Map.<String, Object>of("account_id", "A1", "purchase_order_id", "PO1");
		var exchange = new HashMap<String, Object>(Map.of("supplier_id", supplier, "correlation_id", "corr-1", "request_payload", "{}"));
		s.insert(OC + "insertExchange", exchange);
		var change = new HashMap<String, Object>(key);
		change.putAll(Map.of("client_ord_item", "1", "change_type", "QTY", "before_qty", new BigDecimal(5), "after_qty", new BigDecimal(3),
				"order_unit", "EA", "change_status", "UNKNOWN", "correlation_id", "corr-1", "user_id", ""));
		change.put("supplier_result_code", null);
		change.put("supplier_message", "확인 전");
		s.insert(OC + "insertItemChange", change);
		assertThat(change.get("change_id")).as("만든 번호가 채워져야 결과를 그 줄에 쓴다").isNotNull();

		assertThat(s.<String>selectList(OC + "unresolvedItems", key)).containsExactly("1");
		assertThat((Integer) s.selectOne(OW + "sendingItemChanges", key)).as("보내는 중").isEqualTo(1);
		assertThat(monitored(jdbc)).as("막 보낸 변경은 자동 대사하지 않는다").isZero();

		jdbc.update("UPDATE tb_account_purchase_order_item_change SET created_at=DATE_SUB(NOW(),INTERVAL 10 MINUTE)");
		assertThat((Integer) s.selectOne(OW + "sendingItemChanges", key)).as("서버가 꺼져 남은 것은 풀 수 있다").isZero();
		assertThat(monitored(jdbc)).isEqualTo(1);

		// 대사가 먼저 APPLIED로 확정했으면 늦게 온 UNKNOWN이 덮지 않는다
		change.put("change_status", "APPLIED");
		assertThat(s.update(OC + "finishItemChange", change)).isEqualTo(1);
		change.put("change_status", "UNKNOWN");
		assertThat(s.update(OC + "finishItemChange", change)).isZero();
		assertThat(jdbc.queryForObject("SELECT change_status FROM tb_account_purchase_order_item_change", String.class)).isEqualTo("APPLIED");
		assertThat(s.<String>selectList(OC + "unresolvedItems", key)).isEmpty();
		assertThat(monitored(jdbc)).isZero();
	}

	/** 20분 자동 대사가 고른 주문 수 */
	private int monitored(JdbcTemplate jdbc) {
		var workflow = mock(OrderWorkflowService.class);
		when(workflow.reconcile(any())).thenReturn(new HashMap<>());
		new SupplierOrderMonitorService(jdbc, workflow, mock(OurhomeSiteService.class), mock(WorkspaceNotificationService.class)).reconcileUnresolved();
		return mockingDetails(workflow).getInvocations().size();
	}

	private void zeroUsage(JdbcTemplate jdbc, SqlSession s) {
		jdbc.update("INSERT INTO tb_account_menu_master(account_id,menu_id,menu_name) VALUES('A1','M1','김치찌개')");
		jdbc.update("""
				INSERT INTO tb_account_meal_service(meal_service_id,table_id,account_id,meal_date,meal_slot,meal_slot_code,meal_budget_per_person)
				VALUES(1,'T1','A1',CURRENT_DATE,'LUNCH',2,5000)""");
		jdbc.update("INSERT INTO tb_account_table_meals_detail(meal_service_id,table_id,account_id,sort_order,menu_id,menu_name) VALUES(1,'T1','A1',1,'M1','김치찌개')");
		for (Object[] r : new Object[][] { { "I1", "김치", "80", 1 }, { "I2", "고춧가루", "0", 2 } }) {
			jdbc.update("INSERT INTO tb_account_ingredient_master(account_id,ingredient_id,ingredient_name_std,base_unit) VALUES('A1',?,?,'g')", r[0], r[1]);
			jdbc.update("""
					INSERT INTO tb_account_recipe_detail(account_id,recipe_id,menu_id,ingredient_id,ingredient_seq,ingredient_name_raw,qty_num,qty_unit,qty_base,base_unit,qty_per_person,review_flag)
					VALUES('A1',1,'M1',?,?,?,?,'g',?,'g',?,0)""", r[0], r[3], r[1], r[2], r[2], r[2]);
		}
		var p = new HashMap<String, Object>(Map.of("meal_service_id", 1, "account_id", "A1"));
		Map<String, Object> v = s.selectOne("com.example.demo.mapper.MealPlanV2Mapper.selectServiceCostValidation", p);
		assertThat(((Number) v.get("zero_usage_count")).intValue()).isEqualTo(1);
		assertThat(v.get("zero_usage_names")).isEqualTo("고춧가루");
		jdbc.update("UPDATE tb_account_recipe_detail SET qty_per_person=0.4 WHERE ingredient_id='I2'");
		v = s.selectOne("com.example.demo.mapper.MealPlanV2Mapper.selectServiceCostValidation", p);
		assertThat(((Number) v.get("zero_usage_count")).intValue()).isZero();
	}
}
