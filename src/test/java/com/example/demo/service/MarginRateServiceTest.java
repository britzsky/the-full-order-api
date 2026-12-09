package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class MarginRateServiceTest {
	private static Map<String, BigDecimal> rates(Object... kv) {
		Map<String, BigDecimal> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1] == null ? null : new BigDecimal(kv[i + 1].toString()));
		return m;
	}

	@Test
	void lookupOrderAccountCategoryThenAccountThenTypeCategoryThenType() {
		var r = new MarginRateService.Rates("A1", "2", rates("7|01", 30, "0|", 22), rates("7|01", 40, "7|", 35, "0|", 20));
		assertEquals(0, r.rate(7, "01").compareTo(new BigDecimal("30")), "거래처+대분류 우선");
		assertEquals(0, r.rate(7, "02").compareTo(new BigDecimal("22")), "거래처 전체가 유형보다 우선");
		var typeOnly = new MarginRateService.Rates("A2", "2", Map.of(), rates("7|01", 40, "7|", 35, "0|", 20));
		assertEquals(0, typeOnly.rate(7, "01").compareTo(new BigDecimal("40")));
		assertEquals(0, typeOnly.rate(7, "09").compareTo(new BigDecimal("35")), "공급사 전체");
		assertEquals(0, typeOnly.rate(8, "01").compareTo(new BigDecimal("20")), "유형 전체");
		assertEquals(0, MarginRateService.Rates.NONE.rate(7, "01").signum(), "설정 없음 = 0%");
	}

	@Test
	void clearedRowFallsThrough() {
		var r = new MarginRateService.Rates("A1", "1", rates("0|", null), rates("0|", 20));
		assertEquals(0, r.rate(7, "01").compareTo(new BigDecimal("20")), "개별 해제(NULL)면 유형 기본값");
	}

	@Test
	void salePriceRoundsToWon() {
		assertEquals(new BigDecimal("1235"), MarginRateService.salePrice(new BigDecimal("1029"), new BigDecimal("20")));
		assertEquals(new BigDecimal("1029.50"), MarginRateService.salePrice(new BigDecimal("1029.50"), BigDecimal.ZERO), "0%는 그대로");
		assertEquals(new BigDecimal("3705"), MarginRateService.saleAmount("1029", "3", "20"));
	}

	@Test
	void addSalePricesUsesSnapshotWhenPresent() {
		var r = new MarginRateService.Rates("A1", "1", Map.of(), rates("0|", 20));
		List<Map<String, Object>> rows = new ArrayList<>();
		rows.add(new HashMap<>(Map.of("purchase_price", 1000, "supplier_id", 7)));
		rows.add(new HashMap<>(Map.of("purchase_price", 1000, "supplier_id", 7, "margin_rate", 25)));
		new MarginRateService(null).addSalePrices(rows, r, "purchase_price");
		assertEquals(new BigDecimal("1200"), rows.get(0).get("with_margin_purchase_price"));
		assertEquals(new BigDecimal("1250"), rows.get(1).get("with_margin_purchase_price"));
	}
}
