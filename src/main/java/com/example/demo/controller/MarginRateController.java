package com.example.demo.controller;

import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.example.demo.service.MarginRateService;

/** 본사 전용(WorkspaceAccess): 고객사 이익율 설정(2026-12-08) — 유형 기본값·거래처 개별·공급사 대분류별, 변경 이력 */
@RestController
@RequestMapping("/v2/margin-rates")
public class MarginRateController {
	private final MarginRateService service;

	public MarginRateController(MarginRateService service) {
		this.service = service;
	}

	/*
	 * part : 고객사 이익율 method : overview comment : 현재 설정(유형 기본값·거래처 개별·대분류별), 공급사 대분류 목록(상품 수), 거래처 목록
	 */
	@GetMapping
	public ResponseEntity<?> overview() {
		return execute(service::overview);
	}

	/*
	 * part : 고객사 이익율 method : history comment : 변경 이력(최근 500). 조건: scope_type, account_type, account_id
	 */
	@GetMapping("/history")
	public ResponseEntity<?> history(@RequestParam Map<String, Object> params) {
		return execute(() -> service.history(params));
	}

	/*
	 * part : 고객사 이익율 method : effective comment : 거래처 하나에 지금 적용되는 이익율(전체·공급사 대분류별)
	 */
	@GetMapping("/effective")
	public ResponseEntity<?> effective(@RequestParam(name = "account_id") String accountId) {
		return execute(() -> service.effective(accountId));
	}

	/*
	 * part : 고객사 이익율 method : save comment : 이익율 저장(새 줄 = 이력, 같은 값이면 건너뜀). margin_rate 빈 값 = 해제. items 배열로 여러 줄
	 */
	@PostMapping
	public ResponseEntity<?> save(@RequestBody Map<String, Object> body) {
		return execute(() -> service.save(body));
	}

	private ResponseEntity<?> execute(Supplier<?> action) {
		try {
			return ResponseEntity.ok(action.get());
		} catch (IllegalArgumentException e) {
			return ResponseEntity.badRequest().body(Map.of("code", 400, "message", e.getMessage()));
		}
	}
}
