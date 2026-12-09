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
}
