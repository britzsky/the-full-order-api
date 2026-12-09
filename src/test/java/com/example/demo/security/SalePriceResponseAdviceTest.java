package com.example.demo.security;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class SalePriceResponseAdviceTest {
	@Test
	@SuppressWarnings("unchecked")
	void siteViewSwapsMarginPricesAndHidesRate() {
		Map<String, Object> item = new HashMap<>(Map.of("unit_price_snapshot", 1000, "with_margin_unit_price_snapshot", 1200, "margin_rate", 20));
		Map<String, Object> order = new HashMap<>(Map.of("total_amount", 3000, "with_margin_total_amount", 3600, "items", new ArrayList<>(List.of(item))));
		Object body = Map.of("orders", List.of(order), "sale_status", "ON");
		Map<String, Object> out = (Map<String, Object>) SalePriceResponseAdvice.siteView(body, 0);
		Map<String, Object> o = ((List<Map<String, Object>>) out.get("orders")).get(0);
		assertEquals(3600, o.get("total_amount"));
		assertFalse(o.containsKey("with_margin_total_amount"));
		Map<String, Object> i = ((List<Map<String, Object>>) o.get("items")).get(0);
		assertEquals(1200, i.get("unit_price_snapshot"));
		assertFalse(i.containsKey("margin_rate"));
		assertEquals("ON", out.get("sale_status"), "다른 sale_ 칸은 그대로");
	}

	@Test
	void untouchedWithoutMarginKeys() {
		Object body = List.of(Map.of("a", 1));
		assertSame(body, SalePriceResponseAdvice.siteView(body, 0));
	}

	/** 실제 응답 경로: 본사 세션만 공급가 그대로, 현장·세션 없음·주소 상관없이 이익율 포함가로 바뀐다(실패하면 막히는 쪽). */
	@Test
	@SuppressWarnings("unchecked")
	void onlyHeadquartersSessionSeesSupplyPrices() {
		var advice = new SalePriceResponseAdvice();
		assertEquals(1000, ((Map<String, Object>) write(advice, "/v2/inventory", new WorkspaceUser("hq", "2", ""))).get("inventory_amount"));
		assertEquals(1200, ((Map<String, Object>) write(advice, "/v2/inventory", new WorkspaceUser("hq", "2", ""))).get("with_margin_inventory_amount"));
		for (WorkspaceUser user : new WorkspaceUser[] { new WorkspaceUser("site", "3", "A1"), null }) {
			for (String path : List.of("/v2/inventory", "/some/unprotected/path")) {
				Map<String, Object> out = (Map<String, Object>) write(advice, path, user);
				assertEquals(1200, out.get("inventory_amount"), path + " " + user);
				assertFalse(out.containsKey("with_margin_inventory_amount"));
				assertFalse(out.containsKey("margin_rate"));
			}
		}
	}

	private static Object write(SalePriceResponseAdvice advice, String path, WorkspaceUser user) {
		var http = new org.springframework.mock.web.MockHttpServletRequest("GET", path);
		if (user != null) http.getSession(true).setAttribute(WorkspaceUser.SESSION_KEY, user);
		Map<String, Object> body = new HashMap<>(Map.of("inventory_amount", 1000, "with_margin_inventory_amount", 1200, "margin_rate", 20));
		return advice.beforeBodyWrite(body, null, org.springframework.http.MediaType.APPLICATION_JSON, null,
				new org.springframework.http.server.ServletServerHttpRequest(http),
				new org.springframework.http.server.ServletServerHttpResponse(new org.springframework.mock.web.MockHttpServletResponse()));
	}

	/** 식단·메뉴 주소: 현장에는 원가 금액을 아예 주지 않고 초과 여부·식단가만 남긴다. 본사는 그대로. */
	@Test
	@SuppressWarnings("unchecked")
	void mealPathsHideCostsFromSite() {
		var advice = new SalePriceResponseAdvice();
		for (String path : List.of("/Menu/AccountDetailList", "/v2/meal-plans/budget-summary", "/Table/TableMealsDetailList")) {
			Map<String, Object> site = (Map<String, Object>) writeMeal(advice, path, new WorkspaceUser("site", "3", "A1"));
			assertEquals(Set.of("menu_id", "over_budget", "meal_budget_per_person", "lines"), site.keySet(), path);
			Map<String, Object> line = ((List<Map<String, Object>>) site.get("lines")).get(0);
			assertEquals(Set.of("ingredient_id"), line.keySet());
			Map<String, Object> hq = (Map<String, Object>) writeMeal(advice, path, new WorkspaceUser("hq", "2", ""));
			assertEquals(3000, hq.get("menu_cost_per_person"));
		}
		// 식단 아닌 주소(발주)는 금액 칸을 빼지 않고 이익율 포함가로 바꾼다
		Map<String, Object> order = (Map<String, Object>) writeMeal(advice, "/v2/orders", new WorkspaceUser("site", "3", "A1"));
		assertEquals(3000, order.get("menu_cost_per_person"));
		assertEquals(1200, ((List<Map<String, Object>>) order.get("lines")).get(0).get("purchase_price"));
	}

	private static Object writeMeal(SalePriceResponseAdvice advice, String path, WorkspaceUser user) {
		var http = new org.springframework.mock.web.MockHttpServletRequest("GET", path);
		http.getSession(true).setAttribute(WorkspaceUser.SESSION_KEY, user);
		Map<String, Object> line = new HashMap<>(Map.of("ingredient_id", "ONION", "purchase_price", 1000, "with_margin_purchase_price", 1200,
				"cost_unit_cost", 1.5, "cost_per_person", 300));
		Map<String, Object> body = new HashMap<>(Map.of("menu_id", "M1", "menu_cost_per_person", 3000, "difference", 200, "over_budget", true,
				"meal_budget_per_person", 2800, "lines", new ArrayList<>(List.of(line))));
		return advice.beforeBodyWrite(body, null, org.springframework.http.MediaType.APPLICATION_JSON, null,
				new org.springframework.http.server.ServletServerHttpRequest(http),
				new org.springframework.http.server.ServletServerHttpResponse(new org.springframework.mock.web.MockHttpServletResponse()));
	}
}
