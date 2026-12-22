package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.example.demo.mapper.BatchRunLogMapper;
import com.example.demo.mapper.MealUsageMapper;

class MealAutoConfirmSchedulerTest {
	private final MealUsageMapper mapper = mock(MealUsageMapper.class);
	private final MealUsageService usage = mock(MealUsageService.class);
	private final WorkspaceNotificationService notifications = mock(WorkspaceNotificationService.class);
	private final BatchRunLogMapper runLog = mock(BatchRunLogMapper.class);
	private static final LocalDate TODAY = LocalDate.of(2026, 12, 25);

	private MealAutoConfirmScheduler scheduler(boolean enabled, String fromDate) {
		return new MealAutoConfirmScheduler(mapper, usage, notifications, new BatchRunLogService(runLog), enabled, fromDate);
	}

	private static Map<String, Object> meal(int id, String account, String date) {
		return new HashMap<>(Map.of("meal_service_id", id, "account_id", account, "meal_date", date, "meal_slot", "중식"));
	}

	@Test
	void confirmsFromStartDateUntilYesterdayAsSystem() {
		when(mapper.autoConfirmTargets(anyMap())).thenReturn(List.of(meal(1, "A", "2026-12-23"), meal(2, "B", "2026-12-24")));
		var result = scheduler(true, "2026-12-23").confirmPastMeals(TODAY);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, Object>> range = ArgumentCaptor.forClass(Map.class);
		verify(mapper).autoConfirmTargets(range.capture());
		assertThat(range.getValue()).containsEntry("date_from", "2026-12-23").containsEntry("date_to", "2026-12-24");
		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, Object>> input = ArgumentCaptor.forClass(Map.class);
		verify(usage, times(2)).complete(input.capture());
		// 실제 식수를 넘기지 않으면 계획 식수로 차감한다
		assertThat(input.getAllValues().get(0)).containsEntry("meal_service_id", 1).containsEntry("account_id", "A")
				.containsEntry("user_id", "SYSTEM").doesNotContainKey("actual_servings");
		assertThat(result).containsEntry("completed", 2).containsEntry("failed", 0);
		verifyNoInteractions(notifications);
	}

	@Test
	void failedMealStaysUnconfirmedWithNotificationAndOthersContinue() {
		when(mapper.autoConfirmTargets(anyMap())).thenReturn(List.of(meal(1, "A", "2026-12-23"), meal(2, "A", "2026-12-24")));
		when(usage.complete(argThat(p -> Integer.valueOf(1).equals(p.get("meal_service_id")))))
				.thenThrow(new IllegalArgumentException("재고가 부족합니다: 양파 / 2 kg"));
		var result = scheduler(true, "2026-12-23").confirmPastMeals(TODAY);

		verify(usage, times(2)).complete(anyMap());
		verify(notifications).mealAutoConfirmFailed("A", 1, "2026-12-23 중식", "재고가 부족합니다: 양파 / 2 kg");
		assertThat(result).containsEntry("completed", 1).containsEntry("failed", 1)
				.containsEntry("failures", List.of("A 2026-12-23 중식: 재고가 부족합니다: 양파 / 2 kg"));
	}

	@Test
	void disabledSchedulerWritesNoRunLog() {
		scheduler(false, "2026-12-01").run();
		verifyNoInteractions(runLog);
	}

	@Test
	void unexpectedErrorIsNotShownAsRawMessage() {
		when(mapper.autoConfirmTargets(anyMap())).thenReturn(List.of(meal(1, "A", "2026-12-23")));
		when(usage.complete(anyMap())).thenThrow(new IllegalStateException("사용 이력 복원 충돌"));
		scheduler(true, "2026-12-23").confirmPastMeals(TODAY);
		verify(notifications).mealAutoConfirmFailed("A", 1, "2026-12-23 중식", "처리 오류(서버 로그 확인)");
	}

	@Test
	void nothingBeforeStartDateOrWithoutStartDate() {
		scheduler(true, "2026-12-25").confirmPastMeals(TODAY); // 시작일이 오늘이면 어제까지 대상 없음
		scheduler(true, "").confirmPastMeals(TODAY);
		verifyNoInteractions(mapper, usage, notifications);
	}

	@Test
	void disabledSchedulerDoesNothing() {
		scheduler(false, "2026-12-01").run();
		verifyNoInteractions(mapper, usage, notifications);
	}
}
