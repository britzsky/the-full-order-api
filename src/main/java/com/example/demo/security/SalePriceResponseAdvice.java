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

	@Override
	public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
		return true;
	}

	@Override
	public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
			Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
		if (body == null || !(request instanceof ServletServerHttpRequest servlet)) return body;
		var http = servlet.getServletRequest();
		if (!WorkspaceAccess.protectedPath(WorkspaceAccess.path(http))) return body;
		WorkspaceUser user;
		try {
			user = WorkspaceAccess.optionalUser(http);
		} catch (RuntimeException e) {
			return body;
		}
		if (user == null || user.headquarters()) return body;
		return siteView(body, 0);
	}

	/** 현장 보기: with_margin_X → X, margin_rate 제거. 바꿀 수 없는 Map(Map.of 등)은 복사해서 돌려준다. */
	@SuppressWarnings("unchecked")
	static Object siteView(Object value, int depth) {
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
				} else if (k.equals("margin_rate")) removals.add(k);
				else if (v instanceof Map<?, ?> || v instanceof Collection<?>) {
					Object nv = siteView(v, depth + 1);
					if (nv != v) changes.putIfAbsent(k, nv);
				}
			}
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
					Object nv = siteView(v, depth + 1);
					if (nv != v) {
						try {
							l.set(i, nv);
						} catch (UnsupportedOperationException e) {
							List<Object> copy = new ArrayList<>(l);
							copy.set(i, nv);
							for (int j = i + 1; j < copy.size(); j++) copy.set(j, siteView(copy.get(j), depth + 1));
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
