package com.example.demo.security;

import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import com.example.demo.controller.WorkspaceController;
import com.example.demo.mapper.InventoryMapper;
import static org.assertj.core.api.Assertions.*;

/** Explicit opt-in; validates new SELECT statements against localhost without writing data. */
@EnabledIfEnvironmentVariable(named="RUN_WORKSPACE_READ_ONLY", matches="true")
class LocalWorkspaceReadOnlyTest {
    @Test void workspaceHistoryAndOwnershipQueriesMatchLocalSchema() throws Exception {
        Path resources=Path.of("src/main/resources");
        Properties props=new Properties();
        for(String file:List.of("application.properties","application.properties_local","application-secret.properties","application-local.properties")) {
            try(var reader=Files.newBufferedReader(resources.resolve(file))){props.load(reader);}
        }
        String url=props.getProperty("spring.datasource.url");
        assertThat(url).startsWith("jdbc:mysql://localhost:3306/the_full_order?");
        try(var connection=DriverManager.getConnection(url,props.getProperty("spring.datasource.username"),props.getProperty("spring.datasource.password"))) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            var ds=new SingleConnectionDataSource(connection,true);
            var jdbc=new JdbcTemplate(ds);
            var access=new WorkspaceAccess(jdbc);
            var request=new MockHttpServletRequest();
            var session=new MockHttpSession();
            session.setAttribute(WorkspaceUser.SESSION_KEY,new WorkspaceUser("readonly-test","2",""));
            request.setSession(session);
            var tasks=new WorkspaceController(jdbc,access,new com.example.demo.service.MealPlanAlertService(jdbc)).tasks("__READONLY_NONEXISTENT__",request);
            assertThat(tasks).containsEntry("role","HEADQUARTERS");
            assertThat((List<?>)tasks.get("accounts")).isEmpty();
            // 다음 주 식단표 미작성 SQL: 목요일 기준 실제 거래처 전체(본사) 조회가 스키마와 맞는지(읽기 전용)
            var mealAlerts=new com.example.demo.service.MealPlanAlertService(jdbc);
            var thursday=java.time.Clock.fixed(java.time.Instant.parse("2026-10-08T00:00:00Z"),java.time.ZoneOffset.UTC);
            var all=mealAlerts.alertsAt("",thursday);
            System.out.println("MEAL_NEXT_WEEK alerts(all accounts, 2026-10-08) = "+all.size()+" "+all.stream().map(a->a.get("account_name")).toList());
            assertThat(mealAlerts.alertsAt("__READONLY_NONEXISTENT__",thursday)).isEmpty();
            var site=new WorkspaceUser("readonly-test","3","__READONLY_NONEXISTENT__");
            for(String key:List.of("inventory_balance_id","account_recipe_detail_id","meal_service_id","purchase_order_id","table_id","supplier_account_site_id","procurement_cart_id","meal_detail_id","supplier_offer_id","procurement_cart_item_id","purchase_order_item_id"))
                access.checkResource(site,key,"0");
            var cfg=new Configuration(new Environment("workspace-read-only",new JdbcTransactionFactory(),ds));
            // InventoryMapper가 MenuMapper.accountProductPlanningPrices 조각을 include하므로 함께 읽는다
            for(String resource:List.of("mybatis-mapper/MenuMapper.xml","mybatis-mapper/InventoryMapper.xml"))
                try(var stream=Files.newInputStream(resources.resolve(resource))){new XMLMapperBuilder(stream,cfg,resource,cfg.getSqlFragments()).parse();}
            try(var sql=new SqlSessionFactoryBuilder().build(cfg).openSession(connection)) {
                assertThat(sql.getMapper(InventoryMapper.class).movements(Map.of("account_id","__READONLY_NONEXISTENT__","date_from","2026-10-01","date_to","2026-10-01","limit",50,"offset",0))).isEmpty();
                var filtered=Map.<String,Object>of("account_id","__READONLY_NONEXISTENT__","keyword","양파","movement_types",java.util.List.of("IN","OUT"),"ingredient_id","X","limit",50,"offset",0);
                assertThat(sql.getMapper(InventoryMapper.class).movements(filtered)).isEmpty();
                assertThat(sql.getMapper(InventoryMapper.class).movementSummary(filtered)).isEmpty();
                assertThat(sql.getMapper(InventoryMapper.class).movementUnknownMarginAmounts(filtered)).isEmpty();
                // 이익율 근거 칸(입고·반품·식단 사용 LOT)이 붙은 이력·합계 SQL을 이력이 가장 많은 실제 거래처로 돌려 본다(읽기 전용)
                var busy=jdbc.queryForList("SELECT account_id FROM tb_account_inventory_movement GROUP BY account_id ORDER BY COUNT(*) DESC LIMIT 1",String.class);
                if(!busy.isEmpty()) {
                    var real=new java.util.HashMap<String,Object>(Map.of("account_id",busy.get(0),"limit",200,"offset",0));
                    var rows=sql.getMapper(InventoryMapper.class).movements(real);
                    var summary=sql.getMapper(InventoryMapper.class).movementSummary(real);
                    var unknown=sql.getMapper(InventoryMapper.class).movementUnknownMarginAmounts(real);
                    System.out.println("MARGIN movements="+rows.size()+" rated="+rows.stream().filter(r->r.get("margin_rate")!=null).count()
                        +" summary="+summary+" unknown="+unknown.size());
                    assertThat(rows).isNotEmpty();
                    assertThat(summary).allSatisfy(r->assertThat(r).containsKey("known_margin_sum"));
                }
                sql.rollback();
            }
        }
    }
}
