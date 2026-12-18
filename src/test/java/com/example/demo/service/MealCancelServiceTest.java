package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.example.demo.mapper.MealPlanV2Mapper;

class MealCancelServiceTest {
	private MealPlanV2Mapper mapper;
	private MealUsageService usage;
	private MealPlanV2Service plans;
	private MealCancelService service;

	@BeforeEach
	void setup() {
		mapper = mock(MealPlanV2Mapper.class);
		usage = mock(MealUsageService.class);
		plans = mock(MealPlanV2Service.class);
		service = new MealCancelService(mapper, usage, plans);
	}

	private void row(String status) {
		row(status, "");
	}

	private void row(String status, String cancelKey) {
		Map<String, Object> row = new HashMap<>(Map.of("meal_service_id", 7L, "account_id", "A1", "table_id", "T1", "meal_date", "2026-12-21",
				"meal_slot", "3", "status", status, "cancel_key", cancelKey, "cancel_reason", "고객사 요청"));
		when(mapper.lockServiceRow(any())).thenReturn(row);
	}

	@Test
	void restorePutsTheMealBackInItsSlotAndRecalculates() {
		row("CANCELED", "7");
		Map<String, Object> result = service.restore(body(null));
		verify(mapper).lockSlotOccupant(argThat(p -> "T1".equals(p.get("table_id")) && "2026-12-21".equals(p.get("meal_date")) && "3".equals(p.get("meal_slot"))));
		verify(mapper).clearCanceled(argThat(p -> Long.valueOf(7).equals(p.get("meal_service_id")) && "u1".equals(p.get("user_id"))));
		verify(plans).recalculate(argThat(p -> "A1".equals(p.get("account_id"))));
		verify(mapper).insertServiceEvent(argThat(p -> "RESTORE".equals(p.get("event_type")) && "2026-12-21".equals(p.get("to_meal_date"))));
		verify(mapper, never()).parkRow(any());
		assertEquals(200, result.get("code"));
	}

	@Test
	void restoreParksAHiddenDroppedRowButNotALiveMeal() {
		row("CANCELED", "7");
		when(mapper.lockSlotOccupant(any())).thenReturn(new HashMap<>(Map.of("meal_service_id", 9L, "status", "CANCELED", "cancel_key", "")));
		service.restore(body(null));
		verify(mapper).parkRow(argThat(p -> "9".equals(p.get("cancel_key"))));

		when(mapper.lockSlotOccupant(any())).thenReturn(new HashMap<>(Map.of("meal_service_id", 10L, "status", "DRAFT", "cancel_key", "")));
		assertThrows(IllegalArgumentException.class, () -> service.restore(body(null)));
		verify(mapper, org.mockito.Mockito.times(1)).clearCanceled(any());
	}

	@Test
	void onlyUserCanceledMealsAreRestored() {
		row("DRAFT");
		assertThrows(IllegalArgumentException.class, () -> service.restore(body(null)));
		row("CANCELED", "");
		assertThrows(IllegalArgumentException.class, () -> service.restore(body(null)));
		verify(mapper, never()).clearCanceled(any());
		verify(plans, never()).recalculate(any());
	}

	private static Map<String, Object> body(String reason) {
		Map<String, Object> b = new HashMap<>(Map.of("meal_service_id", 7, "account_id", "A1", "user_id", "u1"));
		if (reason != null) b.put("reason", reason);
		return b;
	}

	@Test
	void cancelKeepsTheMealWithReasonAndRecordsHistory() {
		row("DRAFT");
		when(mapper.serviceOrderBasis(any())).thenReturn(List.of(Map.of("purchase_order_id", "P1")));
		Map<String, Object> result = service.cancel(body("  고객사 요청으로 석식 취소 "));
		verify(usage).cancel(argThat(p -> Long.valueOf(7).equals(p.get("meal_service_id"))));
		verify(mapper).markCanceled(argThat(p -> "7".equals(p.get("cancel_key")) && "고객사 요청으로 석식 취소".equals(p.get("cancel_reason"))));
		verify(mapper).insertServiceEvent(argThat(p -> "CANCEL".equals(p.get("event_type")) && "2026-12-21".equals(p.get("from_meal_date"))
				&& "u1".equals(p.get("user_id"))));
		assertEquals(1, ((List<?>) result.get("order_basis")).size());
	}

	@Test
	void reasonIsRequiredAndLimited() {
		row("DRAFT");
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body(null)));
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body("   ")));
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body("가".repeat(201))));
		verify(mapper, never()).markCanceled(any());
		verify(usage, never()).cancel(any());
	}

	@Test
	void completedOrAlreadyCanceledMealsAreNotCanceled() {
		row("COMPLETED");
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body("사유")));
		row("CANCELED");
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body("사유")));
		when(mapper.lockServiceRow(any())).thenReturn(null);
		assertThrows(IllegalArgumentException.class, () -> service.cancel(body("사유")));
		verify(mapper, never()).markCanceled(any());
	}

	@Test
	void historyNeedsAccountAndTable() {
		assertThrows(IllegalArgumentException.class, () -> service.canceled(Map.of("account_id", "A1")));
		service.canceled(Map.of("account_id", "A1", "table_id", "T1"));
		verify(mapper).canceledServices(any());
	}
}
