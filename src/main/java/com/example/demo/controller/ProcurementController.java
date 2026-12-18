package com.example.demo.controller;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.service.ProcurementService;
import com.example.demo.service.OrderWorkflowService;
import com.example.demo.service.OrderChangeService;
import com.example.demo.service.PurchaseOrderInspectionService;
import com.example.demo.service.ReceiptPostingService;
import com.example.demo.service.SupplierOrderMonitorService;
import com.fasterxml.jackson.databind.JsonNode;

@RestController
@RequestMapping("/Procurement")
public class ProcurementController {

	private final ProcurementService service;
	private final OrderWorkflowService workflow;
	private final ReceiptPostingService receipts;
	private final SupplierOrderMonitorService monitor;
	private final PurchaseOrderInspectionService inspections;
	private final OrderChangeService changes;

	public ProcurementController(ProcurementService service, OrderWorkflowService workflow,
			ReceiptPostingService receipts, SupplierOrderMonitorService monitor, PurchaseOrderInspectionService inspections,
			OrderChangeService changes) {
		this.changes = changes;
		this.service = service;
		this.workflow = workflow;
		this.receipts = receipts;
		this.monitor = monitor;
		this.inspections = inspections;
	}

	/*
	 * part : 발주관리 method : supplierShipment comment : 아워홈 발주서의 품목별 출고 상태 실시간 조회(재고 반영 없음)
	 */
	@GetMapping("/SupplierShipment")
	public ResponseEntity<?> supplierShipment(@RequestParam(name = "account_id") String accountId,
			@RequestParam(name = "purchase_order_id") String purchaseOrderId) {
		return execute(() -> monitor.ourhomeShipment(accountId, purchaseOrderId));
	}

	/*
	 * part : 발주관리 method : mealPlanAnalysis comment : 식단 기준 식자재 필요량·재고 상태(🔴🟠🟡🟢)·예상 원가 분석
	 */
	@GetMapping("/MealPlanAnalysis")
	public ResponseEntity<?> mealPlanAnalysis(@RequestParam Map<String, Object> params) {
		return execute(() -> service.analyze(params));
	}

	/*
	 * part : 발주관리 method : orders comment : 발주서 목록 조회
	 */
	@GetMapping("/Orders")
	public ResponseEntity<?> orders(@RequestParam Map<String, Object> params, jakarta.servlet.http.HttpServletRequest request) {
		// 품목마다 나만의 식재료(하트) 여부를 함께 준다(입고 화면에서 바로 지정)
		return execute(() -> workflow.list(com.example.demo.security.FavoriteOwner.of(request, params).applyTo(params)));
	}

	/*
	 * part : 발주관리 method : orderHistory comment : 주문내역관리(2026-12-18) — 납품일 기간(delivery_from~delivery_to) 발주서·품목·품목 변경 이력, 바꿀 수 있는지
	 */
	@GetMapping("/OrderHistory")
	public ResponseEntity<?> orderHistory(@RequestParam Map<String, Object> params, jakarta.servlet.http.HttpServletRequest request) {
		return execute(() -> changes.history(com.example.demo.security.FavoriteOwner.of(request, params).applyTo(params)));
	}

	/*
	 * part : 발주관리 method : orderChange comment : 주문내역관리 — 보낸 주문의 수량 변경·품목 취소(order_qty 0)를 공급사에 바로 반영(웰스토리 ordStatus U, 아워홈 crud U/D)
	 * body: account_id, purchase_order_id, changes:[{client_ord_item, order_qty}]
	 */
	@PostMapping("/OrderChange")
	public ResponseEntity<?> orderChange(@RequestBody JsonNode payload) {
		return execute(() -> changes.change(payload));
	}

	/*
	 * part : 발주관리 method : order comment : 발주서 생성 및 공급사 주문 전송 (동일 요청번호 재요청 시 기존 결과 반환)
	 */
	@PostMapping("/Order")
	public ResponseEntity<?> order(@RequestBody JsonNode payload) {
		return execute(() -> workflow.order(payload));
	}

	/*
	 * part : 발주관리 method : reconcile comment : 웰스토리 주문 조회 결과로 발주서 상태 대사
	 */
	@PostMapping("/Reconcile")
	public ResponseEntity<?> reconcile(@RequestBody Map<String, Object> params) {
		return execute(() -> workflow.reconcile(params));
	}

	/*
	 * part : 발주관리 method : receive comment : 발주서 입고 처리 (재고·LOT 반영, 원산지 보존)
	 */
	@PostMapping("/Receive")
	public ResponseEntity<?> receive(@RequestBody JsonNode payload) {
		return execute(() -> receipts.receive(payload));
	}

	/*
	 * part : 발주관리 method : inspect comment : 발주서(공급사별) 검수완료·검수 취소. 검수완료 뒤에만 입고 처리 가능
	 */
	@PostMapping("/Inspect")
	public ResponseEntity<?> inspect(@RequestBody Map<String, Object> params) {
		return execute(() -> inspections.inspect(text(params.get("account_id")), text(params.get("purchase_order_id")),
				text(params.get("user_id")), !Boolean.FALSE.equals(params.get("done"))));
	}

	private static String text(Object value) {
		return value == null ? "" : String.valueOf(value).trim();
	}

	/*
	 * part : 발주관리 method : notReceived comment : 발주서 미입고 처리
	 */
	@PostMapping("/NotReceived")
	public ResponseEntity<?> notReceived(@RequestBody Map<String, Object> params) {
		return execute(() -> service.markNotReceived(params));
	}

	private ResponseEntity<?> execute(Action action) {
		try {
			return ResponseEntity.ok(action.run());
		} catch (IllegalArgumentException exception) {
			return ResponseEntity.badRequest().body(Map.of("code", 400, "message", exception.getMessage()));
		} catch (IllegalStateException exception) {
			return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
					.body(Map.of("code", 502, "message", exception.getMessage()));
		}
	}

	@FunctionalInterface
	private interface Action {
		Map<String, Object> run();
	}
}
