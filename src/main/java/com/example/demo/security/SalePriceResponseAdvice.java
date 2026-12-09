package com.example.demo.security;

import java.util.*;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 고객사 이익율(2026-12-08): 현장 사용자에게는 공급가 대신 이익율 포함가를 보인다(공급가는 본사만).
 * 응답의 Map에 {@code with_margin_X} 칸이 있으면 현장(본사 아닌) 사용자 응답에서는 X 자리에 그 값을 넣고 with_margin_X·margin_rate를 뺀다.
 * 본사 응답은 그대로(공급가 X와 판매가 with_margin_X 둘 다). with_margin_X를 붙이는 것은 각 조회(SQL·MarginRateService.addSalePrices)가 한다.
 * 주의: 현장 화면이 받은 금액을 다시 서버로 보내 공급가와 비교하는 흐름(발주 expected_price 등)은 서버에서 판매가도 받아들이게 해야 한다.
 */
@RestControllerAdvice
public class SalePriceResponseAdvice implements ResponseBodyAdvice<Object> {
	static final String PREFIX = "with_margin_";

	/**
	 * 식단·메뉴 화면(2026-12-09 사용자 결정 A): 식단가 초과 판단은 공급가로 하고, 현장에는 원가 금액을 아예 주지 않는다(초과/이내만).
	 * 이 주소들의 현장 응답에서 아래 칸을 뺀다. 식단가(예산)·초과 여부·원가 완성 여부·미등록 건수는 남긴다.
	 */
	static final List<String> MEAL_PATHS = List.of("/Menu/", "/v2/menu-management", "/v2/meal-plans", "/v2/meal-plan-templates", "/Table/",
			"/v2/discovery", "/Procurement/MealPlanAnalysis");
	static final Set<String> MEAL_COST_KEYS = Set.of("cost", "cost_total", "total_cost", "calculated_cost", "menu_cost", "menu_cost_per_person",
			"meal_cost_per_person", "special_cost_per_person", "cost_per_person", "cost_unit_cost", "unit_cost", "unit_cost_snapshot",
			"purchase_price", "current_price", "average_cost", "average_unit_cost", "average_unit_cost_before", "average_unit_cost_after",
			"auto_unit_cost", "manual_cost", "receipt_cost", "receipt_unit_cost", "site_cost", "common_cost", "standard_cost", "standard_unit_cost",
			"supplier_cost", "amount_delta", "inventory_amount", "difference", "balance", "special_over_total", "price", "amount",
			"weighted_unit_cost", "min_unit_cost", "max_unit_cost", "line_amount", "item_amount", "planned_cost", "total_ingredient_cost");

	@Override
	public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
		return true;
	}

	@Override
	public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
			Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
		if (body == null) return body;
		// 공급가를 그대로 주는 것은 로그인 세션이 '본사'로 확인된 경우뿐(2026-12-09 사용자: 공급가 분리는 철저히).
		// 주소·세션 상태와 상관없이 그 밖에는 모두 현장 보기로 바꾼다(실패하면 막히는 쪽으로).
		if (request instanceof ServletServerHttpRequest servlet && headquarters(servlet.getServletRequest())) return body;
		String path = request instanceof ServletServerHttpRequest servlet ? WorkspaceAccess.path(servlet.getServletRequest()) : "";
		return siteView(body, 0, mealPath(path) ? MEAL_COST_KEYS : Set.of());
	}

	static boolean mealPath(String path) {
		return path != null && MEAL_PATHS.stream().anyMatch(path::startsWith);
	}

	static boolean headquarters(jakarta.servlet.http.HttpServletRequest http) {
		try {
			WorkspaceUser user = WorkspaceAccess.optionalUser(http);
			return user != null && user.headquarters();
		} catch (RuntimeException e) {
			return false;
		}
	}

	/** 지금 요청이 본사 세션이 아닌지(현장·손님). 현장이 이익율 포함가로 입력한 금액을 공급가로 되돌릴 때 쓴다. */
	public static boolean siteRequest() {
		var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
		if (!(attrs instanceof org.springframework.web.context.request.ServletRequestAttributes servlet)) return false;
		return !headquarters(servlet.getRequest());
	}

	/** 현장 보기: with_margin_X → X, margin_rate 제거. 바꿀 수 없는 Map(Map.of 등)은 복사해서 돌려준다. */
	static Object siteView(Object value, int depth) {
		return siteView(value, depth, Set.of());
	}

	/** drop: 현장에 주지 않을 칸(식단·메뉴 주소의 원가). with_margin_X 바꿔치기 뒤 X가 drop에 있으면 그것도 뺀다. */
	@SuppressWarnings("unchecked")
	static Object siteView(Object value, int depth, Set<String> drop) {
		if (depth > 12 || value == null) return value;
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> changes = new LinkedHashMap<>();
			Set<String> removals = new HashSet<>();
			for (var e : map.entrySet()) {
				String k = String.valueOf(e.getKey());
				Object v = e.getValue();
				if (k.startsWith(PREFIX) && k.length() > PREFIX.length()) {
					changes.put(k.substring(PREFIX.length()), v);
					removals.add(k);
				} else if (k.equals("margin_rate") || drop.contains(k)) removals.add(k);
				else if (v instanceof Map<?, ?> || v instanceof Collection<?>) {
					Object nv = siteView(v, depth + 1, drop);
					if (nv != v) changes.putIfAbsent(k, nv);
				}
			}
			for (String k : drop) changes.remove(k);
			if (changes.isEmpty() && removals.isEmpty()) return value;
			Map<String, Object> target;
			try {
				target = (Map<String, Object>) map;
				for (String k : removals) target.remove(k);
				target.putAll(changes);
			} catch (UnsupportedOperationException | ClassCastException e) {
				target = new LinkedHashMap<>();
				for (var e2 : map.entrySet()) target.put(String.valueOf(e2.getKey()), e2.getValue());
				for (String k : removals) target.remove(k);
				target.putAll(changes);
			}
			return target;
		}
		if (value instanceof List<?> list) {
			List<Object> l = (List<Object>) list;
			for (int i = 0; i < l.size(); i++) {
				Object v = l.get(i);
				if (v instanceof Map<?, ?> || v instanceof Collection<?>) {
					Object nv = siteView(v, depth + 1, drop);
					if (nv != v) {
						try {
							l.set(i, nv);
						} catch (UnsupportedOperationException e) {
							List<Object> copy = new ArrayList<>(l);
							copy.set(i, nv);
							for (int j = i + 1; j < copy.size(); j++) copy.set(j, siteView(copy.get(j), depth + 1, drop));
							return copy;
						}
					}
				}
			}
			return l;
		}
		return value;
	}
}
