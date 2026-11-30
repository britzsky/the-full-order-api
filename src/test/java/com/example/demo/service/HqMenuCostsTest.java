package com.example.demo.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.*;

import org.junit.jupiter.api.Test;

import com.example.demo.mapper.MenuMapper;

/**
 * 본사 메뉴 1인 원가(HqMenuCosts): 2026-11-30 한 쿼리(운영 MariaDB 60초 초과)를 단가 두 조회 + 레시피 줄로 나눠 Java에서 합친다.
 * 로컬 DB 거래처 4곳·메뉴 약 4만 건에서 예전 쿼리와 원가·완료 여부·사유 문구가 모두 같음을 확인했다(임시 비교, 커밋 안 함).
 */
class HqMenuCostsTest {
	static Map<String, Object> row(Object... kv) {
		Map<String, Object> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2)
			if (kv[i + 1] != null) m.put((String) kv[i], kv[i + 1]);
		return m;
	}

	/** ingredients 행의 price_unit·supplier_cost는 판가 사업장 1곳·상품(식재료 ID + "-P") 판가로 나눠 넣는다(매퍼 단계와 같은 모양) */
	static List<Map<String, Object>> costs(List<Map<String, Object>> account, List<Map<String, Object>> ingredients, List<Map<String, Object>> lines) {
		List<Map<String, Object>> standard = new ArrayList<>(), products = new ArrayList<>(), productCosts = new ArrayList<>();
		for (Map<String, Object> i : ingredients) {
			standard.add(row("ingredient_id", i.get("ingredient_id"), "base_unit", i.get("base_unit"), "standard_unit_cost", i.get("standard_unit_cost")));
			if (i.containsKey("price_unit") || i.containsKey("supplier_cost")) {
				String product = i.get("ingredient_id") + "-P";
				products.add(row("ingredient_id", i.get("ingredient_id"), "price_product_id", product));
				productCosts.add(row("supplier_product_id", product, "price_unit", i.get("price_unit"), "supplier_cost", i.get("supplier_cost")));
			}
		}
		Map<String, Object> data = Map.of("hqAccountUnitCosts", account, "hqIngredientStandardCosts", standard, "hqAccountPriceSiteIds", List.of(1L),
				"hqIngredientPriceProducts", products, "hqProductSupplierCosts", productCosts, "hqMenuRecipeLines", lines);
		MenuMapper mapper = (MenuMapper) Proxy.newProxyInstance(MenuMapper.class.getClassLoader(), new Class<?>[] { MenuMapper.class },
				(proxy, method, args) -> data.get(method.getName()));
		return new MenuService(mapper, null, null).HqMenuCosts(new HashMap<>(Map.of("account_id", "A1")));
	}

	static Map<String, Object> line(String menu, String ingredient, String name, int flag, String qty, String unit) {
		return row("menu_id", menu, "ingredient_id", ingredient, "ingredient_name", name, "review_flag", flag,
				"qty_per_person", qty == null ? null : new BigDecimal(qty), "base_unit", unit);
	}

	@Test void accountCostThenSupplierPriceThenStandardWithUnitConversion() {
		var account = List.of(
				row("ingredient_id", "ONION", "base_unit", "kg", "unit_cost", new BigDecimal("3000")), // kg 단가 → g 레시피: ×0.001
				row("ingredient_id", "SALT", "base_unit", "EA", "unit_cost", new BigDecimal("500"))); // EA → g 환산 불가 → 다음 단가
		var ingredients = List.of(
				row("ingredient_id", "SALT", "base_unit", "g", "standard_unit_cost", new BigDecimal("9"), "price_unit", "g", "supplier_cost", new BigDecimal("2.5")),
				row("ingredient_id", "OIL", "base_unit", "l", "standard_unit_cost", new BigDecimal("4000"))); // 판가 없음 → 표준 l → ml ×0.001
		var result = costs(account, ingredients, List.of(
				line("M1", "ONION", "양파", 0, "100", "g"),
				line("M1", "SALT", "소금", 0, "2", "g"),
				line("M1", "OIL", "식용유", 0, "10", "ml")));
		assertThat(result).hasSize(1);
		// 100g×3원 + 2g×2.5원 + 10ml×4원 = 345
		assertThat(result.get(0)).containsEntry("menu_id", "M1").containsEntry("menu_cost_complete", 1).doesNotContainKey("menu_cost_reason");
		assertThat(result.get(0).get("menu_cost_per_person")).isEqualTo(new BigDecimal("345.0000"));
	}

	@Test void missingPriceReviewFlagAndNoRecipe() {
		var ingredients = List.of(
				row("ingredient_id", "RICE", "base_unit", "g", "standard_unit_cost", BigDecimal.ZERO), // 0원 표준 단가는 없는 것
				row("ingredient_id", "EGG", "base_unit", "EA", "standard_unit_cost", new BigDecimal("300")));
		var result = costs(List.of(), ingredients, List.of(
				line("M2", "RICE", "쌀", 0, "80", "g"),
				line("M2", "EGG", "달걀", 1, "1", "EA"), // 검토 필요 줄은 단가가 있어도 원가 없음
				line("M2", "EGG", "달걀", 0, "1", "EA"),
				row("menu_id", "M3"))); // 레시피 없는 메뉴
		assertThat(result).extracting(r -> r.get("menu_id")).containsExactly("M2", "M3");
		assertThat(result.get(0)).containsEntry("menu_cost_complete", 0).doesNotContainKey("menu_cost_per_person")
				.containsEntry("menu_cost_reason", "쌀: 단가 미등록, 달걀: 단가 미등록");
		assertThat(result.get(1)).containsEntry("menu_cost_complete", 0).containsEntry("menu_cost_reason", "레시피 없음");
	}

	@Test void roundsToFourPlaces() {
		var result = costs(List.of(row("ingredient_id", "SUGAR", "base_unit", "g", "unit_cost", new BigDecimal("1.23456789"))), List.of(),
				List.of(line("M4", "SUGAR", "설탕", 0, "1", "g")));
		assertThat(result.get(0).get("menu_cost_per_person")).isEqualTo(new BigDecimal("1.2346"));
	}
}
