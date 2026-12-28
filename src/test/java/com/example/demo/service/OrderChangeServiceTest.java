package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import com.example.demo.mapper.OrderChangeMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class OrderChangeServiceTest {
	private final ObjectMapper json = new ObjectMapper();
	private OrderChangeMapper mapper;
	private WelstoryItemLookupService welstory;
	private OurhomeSiteService ourhome;
	private OrderChangeService service;
	private final List<Map<String, Object>> changes = new ArrayList<>();

	@BeforeEach
	void setup() {
		mapper = mock(OrderChangeMapper.class);
		welstory = mock(WelstoryItemLookupService.class);
		ourhome = mock(OurhomeSiteService.class);
		PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
		when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
		service = new OrderChangeService(mapper, mock(OrderWorkflowService.class), welstory, ourhome, json, manager, () -> LocalDate.of(2026, 12, 18));
		when(mapper.insertItemChange(any())).thenAnswer(call -> {
			Map<String, Object> p = call.getArgument(0);
			p.put("change_id", (long) changes.size() + 1);
			changes.add(new HashMap<>(p));
			return 1;
		});
		when(mapper.finishItemChange(any())).thenAnswer(call -> {
			Map<String, Object> p = call.getArgument(0);
			changes.get(((Long) p.get("change_id")).intValue() - 1).putAll(p);
			return 1;
		});
		when(mapper.applyItemChange(any())).thenReturn(1);
	}

	private void order(String supplier, String delivery) {
		Map<String, Object> order = new HashMap<>(Map.of("purchase_order_id", "PO1", "account_id", "A1", "supplier_id", 1, "supplier_code", supplier,
				"sold_to", "WELSITE1", "client_ord", "7261219WELSITE101", "requested_delivery_date", delivery, "status", "ORDERED"));
		when(mapper.lockOrder(any())).thenReturn(order);
	}

	private Map<String, Object> item(String no, String qty, String status, String received) {
		return new HashMap<>(Map.of("client_ord_item", no, "supplier_item_code", "I" + no, "product_name_snapshot", "상품" + no, "order_qty", new BigDecimal(qty),
				"order_unit", "KG", "unit_price_snapshot", new BigDecimal("1000"), "item_status", status, "received_order_qty", new BigDecimal(received),
				"shortage_order_qty", BigDecimal.ZERO, "product_snapshot", "{\"minimum_order_qty\":1,\"order_increment_qty\":1,\"decimal_order_allowed\":\"N\"}"));
	}

	private JsonNode body(String... pairs) throws Exception {
		StringBuilder list = new StringBuilder();
		for (int i = 0; i < pairs.length; i += 2)
			list.append(i == 0 ? "" : ",").append("{\"client_ord_item\":\"").append(pairs[i]).append("\",\"order_qty\":\"").append(pairs[i + 1]).append("\"}");
		return json.readTree("{\"account_id\":\"A1\",\"purchase_order_id\":\"PO1\",\"user_id\":\"u1\",\"changes\":[" + list + "]}");
	}

	private JsonNode welstoryList(String confirmYn) throws Exception {
		return json.readTree("{\"dataBody\":{\"resCd\":\"S0000\",\"data\":[{\"clientOrd\":\"7261219WELSITE101\",\"clientOrdItem\":\"1\",\"confirmYn\":\"" + confirmYn + "\"}]}}");
	}

	@Test
	void welstoryQuantityChangeAndDeleteGoAsOneUpdateAndApply() throws Exception {
		order("WELSTORY", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "0"), item("2", "3", "CONFIRMED", "0")));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER_LIST), any())).thenReturn(welstoryList("N"));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER), any())).thenReturn(json.readTree(
				"{\"dataBody\":{\"resCd\":\"S0000\",\"resMsg\":\"정상\",\"data\":[{\"clientOrdItem\":\"01\",\"resCd\":\"S0000\"},{\"clientOrdItem\":\"02\",\"resCd\":\"S0000\"}]}}"));

		Map<String, Object> result = service.change(body("1", "2", "2", "0"));

		ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);
		verify(welstory).call(eq(OrderChangeService.WELSTORY_ORDER), sent.capture());
		JsonNode request = sent.getValue();
		assertEquals("U", request.path("dataHeader").path("ordStatus").asText());
		assertEquals("20261219", request.path("dataHeader").path("reqDeliveryDate").asText());
		JsonNode details = request.path("dataBody").path("ordDetail");
		assertEquals("U", details.get(0).path("ordItemStatus").asText());
		assertEquals("2", details.get(0).path("ordQty").asText());
		assertEquals("D", details.get(1).path("ordItemStatus").asText());
		assertEquals("3", details.get(1).path("ordQty").asText(), "삭제도 수량 칸은 지금 수량");
		verify(mapper).applyItemChange(argThat(p -> "1".equals(p.get("client_ord_item")) && "QTY".equals(p.get("change_type"))));
		verify(mapper).applyItemChange(argThat(p -> "2".equals(p.get("client_ord_item")) && "CANCEL".equals(p.get("change_type"))));
		verify(mapper).refreshOrder(any());
		assertEquals(2, result.get("applied"));
		assertTrue(changes.stream().allMatch(c -> "APPLIED".equals(c.get("change_status"))));
	}

	@Test
	void welstoryConfirmedOrderIsNotSent() throws Exception {
		order("WELSTORY", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "0")));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER_LIST), any())).thenReturn(welstoryList("Y"));
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.change(body("1", "2")));
		assertTrue(e.getMessage().contains("마감"));
		verify(welstory, never()).call(eq(OrderChangeService.WELSTORY_ORDER), any());
		verify(mapper, never()).insertExchange(any());
	}

	@Test
	void ourhomeDeleteUsesItsOrderKeyAndRejectionKeepsOurQuantity() throws Exception {
		order("OURHOME", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "0"), item("2", "4", "ORDERED", "0")));
		when(ourhome.requireSite("WELSITE1")).thenReturn(new OurhomeSiteService.Site("S1", "사업장", "H1", "본부", "", "", "", "", List.of()));
		when(ourhome.orders("S1", "2026-12-19")).thenReturn(new OurhomeSiteService.OrderResult("", "S1", "2026-12-19", List.of(
				Map.of("extnOrderKey", "7261219WELSITE101", "extnOrderNo", "1", "ordKeyVal", "K1", "ordSeq", "11", "delYn", "N"),
				Map.of("extnOrderKey", "7261219WELSITE101", "extnOrderNo", "2", "ordKeyVal", "K1", "ordSeq", "12", "delYn", "N"))));
		when(ourhome.submitOrder(any())).thenReturn(json.readTree(
				"{\"rtnCd\":0,\"rtnMsg\":\"\",\"result\":{\"data\":[{\"extnOrderNo\":\"1\",\"rtnCd\":0},{\"extnOrderNo\":\"2\",\"rtnCd\":-1,\"rtnMsg\":\"마감\"}]}}"));

		Map<String, Object> result = service.change(body("1", "0", "2", "6"));

		ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);
		verify(ourhome).submitOrder(sent.capture());
		JsonNode first = sent.getValue().path("ordList").get(0);
		assertEquals("D", first.path("crud").asText());
		assertEquals("0", first.path("ordQty").asText());
		assertEquals("", first.path("reqSalsUcost").asText());
		assertEquals("K1", first.path("ordKeyVal").asText());
		assertEquals("11", first.path("ordSeq").asText());
		assertEquals("U", sent.getValue().path("ordList").get(1).path("crud").asText());
		verify(mapper).applyItemChange(argThat(p -> "1".equals(p.get("client_ord_item"))));
		verify(mapper, never()).applyItemChange(argThat(p -> "2".equals(p.get("client_ord_item"))));
		assertEquals(1, result.get("applied"));
		assertEquals(1, result.get("rejected"));
		assertTrue(changes.stream().anyMatch(c -> "2".equals(c.get("client_ord_item")) && "REJECTED".equals(c.get("change_status"))));
	}

	@Test
	void noResponseKeepsQuantitiesAndRecordsUnknown() throws Exception {
		order("WELSTORY", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "0")));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER_LIST), any())).thenReturn(welstoryList("N"));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER), any())).thenThrow(new IllegalStateException("timeout"));
		Map<String, Object> result = service.change(body("1", "3"));
		verify(mapper, never()).applyItemChange(any());
		verify(mapper).finishExchange(argThat(p -> "UNKNOWN".equals(p.get("exchange_status"))));
		assertEquals(1, result.get("unknown"));
		assertEquals("UNKNOWN", changes.get(0).get("change_status"));
	}

	@Test
	void blocksReceivedItemsPastDaysBadQuantitiesAndNoChange() throws Exception {
		order("WELSTORY", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "1"), item("2", "5", "ORDERED", "0")));
		assertThrows(IllegalArgumentException.class, () -> service.change(body("1", "3")), "입고한 품목");
		assertThrows(IllegalArgumentException.class, () -> service.change(body("2", "1.5")), "소수 불가");
		assertThrows(IllegalArgumentException.class, () -> service.change(body("2", "5")), "바뀐 수량 없음");
		assertThrows(IllegalArgumentException.class, () -> service.change(body("9", "1")), "없는 품목");
		order("WELSTORY", "2026-12-17");
		assertThrows(IllegalArgumentException.class, () -> service.change(body("2", "3")), "지난 납품일");
		verify(mapper, never()).insertExchange(any());
	}

	private void welstoryReady() throws Exception {
		order("WELSTORY", "2026-12-19");
		when(mapper.lockItems(any())).thenReturn(List.of(item("1", "5", "ORDERED", "0")));
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER_LIST), any())).thenReturn(welstoryList("N"));
	}

	private JsonNode accepted() throws Exception {
		return json.readTree("{\"dataBody\":{\"resCd\":\"S0000\",\"data\":[{\"clientOrdItem\":\"1\",\"resCd\":\"S0000\"}]}}");
	}

	/** 공급사가 받은 뒤 우리 저장이 실패해도 보내기 전에 남긴 UNKNOWN 이력이 있어 주문 대사가 풀 수 있다 */
	@Test
	void unknownHistoryExistsBeforeSendingAndSurvivesSaveFailure() throws Exception {
		welstoryReady();
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER), any())).thenAnswer(call -> {
			assertEquals("UNKNOWN", changes.get(0).get("change_status"), "보내기 전에 이력이 있어야 한다");
			return accepted();
		});
		when(mapper.applyItemChange(any())).thenThrow(new IllegalStateException("db down"));
		Map<String, Object> result = service.change(body("1", "3"));
		assertEquals(1, result.get("unknown"));
		assertTrue(result.get("message").toString().contains("주문 대사"));
		assertEquals("UNKNOWN", changes.get(0).get("change_status"));
		assertEquals(1, ((List<?>) result.get("lines")).size());
	}

	@Test
	void itemWithUnresolvedChangeIsNotSentAgain() throws Exception {
		welstoryReady();
		when(mapper.unresolvedItems(any())).thenReturn(List.of("1"));
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.change(body("1", "3")));
		assertTrue(e.getMessage().contains("주문 대사"));
		verify(welstory, never()).call(any(), any());
	}

	/** 이중 클릭: 둘 다 첫 검증을 지나도 두 번째는 보내기 직전에 막힌다 */
	@Test
	void doubleClickIsStoppedRightBeforeSending() throws Exception {
		welstoryReady();
		when(mapper.unresolvedItems(any())).thenReturn(List.of(), List.of("1"));
		assertThrows(IllegalArgumentException.class, () -> service.change(body("1", "3")));
		verify(welstory, never()).call(eq(OrderChangeService.WELSTORY_ORDER), any());
		verify(mapper, never()).insertExchange(any());
		assertTrue(changes.isEmpty());
	}

	@Test
	void acceptedChangeThatCannotBeAppliedStaysUnknown() throws Exception {
		welstoryReady();
		when(welstory.call(eq(OrderChangeService.WELSTORY_ORDER), any())).thenReturn(accepted());
		when(mapper.applyItemChange(any())).thenReturn(0);
		Map<String, Object> result = service.change(body("1", "3"));
		assertEquals(0, result.get("applied"));
		assertEquals(1, result.get("unknown"));
		assertEquals("UNKNOWN", changes.get(0).get("change_status"));
	}

	@Test
	void changeBlockExplainsWhy() {
		LocalDate now = LocalDate.of(2026, 12, 18);
		assertEquals(null, OrderChangeService.changeBlock(Map.of("supplier_code", "OURHOME", "status", "CONFIRMED", "requested_delivery_date", "2026-12-18"), now));
		assertTrue(OrderChangeService.changeBlock(Map.of("supplier_code", "WELSTORY", "status", "UNKNOWN", "requested_delivery_date", "2026-12-19"), now).contains("대사"));
		assertTrue(OrderChangeService.changeBlock(Map.of("supplier_code", "WELSTORY", "status", "ORDERED", "requested_delivery_date", "2026-12-19", "inspected_at", "x"), now).contains("검수"));
		assertTrue(OrderChangeService.changeBlock(Map.of("supplier_code", "ETC", "status", "ORDERED"), now).contains("연동"));
	}
}
