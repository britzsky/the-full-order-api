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
		var r = new MarginRateService.Rates("A1", "4", rates("7|01", 30, "0|", 22), rates("0|", 20));
		assertEquals(0, r.rate(7, "01").compareTo(new BigDecimal("30")), "거래처+대분류 우선");
		assertEquals(0, r.rate(7, "02").compareTo(new BigDecimal("22")), "거래처 전체가 유형보다 우선");
		// 2026-12-10: 거래처 '전체'를 넣으면 따로 넣지 않은 대분류는 모두 그 값, 몇 개만 따로
		var all35 = new MarginRateService.Rates("A3", "2", rates("0|", 35, "7|01", 20), Map.of());
		assertEquals(0, all35.rate(7, "01").compareTo(new BigDecimal("20")), "따로 넣은 대분류");
		assertEquals(0, all35.rate(7, "02").compareTo(new BigDecimal("35")), "나머지는 거래처 전체");
		// 요양원(1) 유형 기본값은 전체 한 값만 쓴다(유형의 대분류·공급사 줄은 무시)
		var nursing = new MarginRateService.Rates("A2", "1", Map.of(), rates("7|01", 40, "7|", 35, "0|", 20));
		assertEquals(0, nursing.rate(7, "01").compareTo(new BigDecimal("20")), "유형 기본값");
		assertEquals(0, nursing.rate(8, "01").compareTo(new BigDecimal("20")));
		// 도소매(2)·프랜차이즈(3)는 유형 기본값 없음 — 거래처에 넣지 않으면 공급가
		var wholesale = new MarginRateService.Rates("A5", "2", Map.of(), rates("7|01", 40, "0|", 20));
		assertEquals(0, wholesale.rate(7, "01").signum(), "도소매 유형 값은 안 씀");
		assertTrue(wholesale.empty());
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
