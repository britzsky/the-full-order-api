package com.example.demo.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import com.example.demo.mapper.MealUsageMapper;

/**
 * 운영: 날짜가 지난 식사를 자동으로 사용 확정(재고 차감)한다(2026-12-22 사용자 결정). 테스트 서버는 사람이 확정하므로 끈다.
 * 차감은 화면 확정과 같은 MealUsageService.complete(계획 식수·유통기한·오래된 재고 먼저·부족하면 막음)를 식사마다 따로 부른다.
 * 실패(재고 부족·필요량 미계산 등)한 식사는 미확정으로 두고 업무 알림으로 알린다 — 억지로 빼면 입고 누락 같은 원인이 묻힌다.
 * from-date 이전 식사는 건드리지 않는다(처음 켤 때 쌓여 있던 미확정 식사가 한꺼번에 빠지지 않게). 비어 있으면 아무것도 안 한다.
 */
@Component
@EnableScheduling
public class MealAutoConfirmScheduler {
	private static final Logger log = LoggerFactory.getLogger(MealAutoConfirmScheduler.class);
	private final MealUsageMapper mapper;
	private final MealUsageService usage;
	private final WorkspaceNotificationService notifications;
	private final BatchRunLogService runs;
	private final boolean enabled;
	private final LocalDate fromDate;

	public MealAutoConfirmScheduler(MealUsageMapper mapper, MealUsageService usage, WorkspaceNotificationService notifications,
			BatchRunLogService runs,
			@Value("${meal.usage.auto-confirm.enabled:false}") boolean enabled,
			@Value("${meal.usage.auto-confirm.from-date:}") String fromDate) {
		this.mapper = mapper;
		this.usage = usage;
		this.notifications = notifications;
		this.runs = runs;
		this.enabled = enabled;
		this.fromDate = fromDate == null || fromDate.isBlank() ? null : LocalDate.parse(fromDate.trim());
	}

	@Scheduled(cron = "${meal.usage.auto-confirm.cron:0 0 1 * * *}", zone = "Asia/Seoul")
	public void run() {
		if (!enabled)
			return;
		if (fromDate == null) {
			log.warn("식사 자동 사용 확정: meal.usage.auto-confirm.from-date가 없어 실행하지 않습니다.");
			return;
		}
		var result = runs.run("MEAL_AUTO_CONFIRM", () -> confirmPastMeals(MealUsageService.today()),
				r -> BatchRunLogService.Counts.of(r.get("completed"), r.get("failed")));
		log.info("식사 자동 사용 확정 결과: {}", result);
	}

	/** from-date ~ 어제 미확정 식사를 하나씩 확정한다. 한 식사가 실패해도 그 식사만 되돌리고 나머지는 계속한다. */
	Map<String, Object> confirmPastMeals(LocalDate today) {
		LocalDate to = today.minusDays(1);
		Map<String, Object> result = new LinkedHashMap<>();
		int completed = 0, failed = 0;
		// 실행 기록 요약에 보일 실패 사유(앞 20건)
		List<String> failures = new ArrayList<>();
		if (fromDate != null && !fromDate.isAfter(to)) {
			Map<String, Object> range = new HashMap<>();
			range.put("date_from", fromDate.toString());
			range.put("date_to", to.toString());
			for (var meal : mapper.autoConfirmTargets(range)) {
				String account = Objects.toString(meal.get("account_id"), "");
				Map<String, Object> input = new HashMap<>();
				input.put("meal_service_id", meal.get("meal_service_id"));
				input.put("account_id", account);
				input.put("user_id", "SYSTEM");
				try {
					usage.complete(input);
					completed++;
				} catch (RuntimeException e) {
					failed++;
					String label = meal.get("meal_date") + " " + Objects.toString(meal.get("meal_slot"), "");
					String reason = e instanceof IllegalArgumentException && e.getMessage() != null ? e.getMessage() : "처리 오류(서버 로그 확인)";
					log.warn("식사 자동 사용 확정 실패 account={} meal={} {}: {}", account, meal.get("meal_service_id"), label, e.toString());
					if (failures.size() < 20)
						failures.add(account + " " + label + ": " + reason);
					try {
						notifications.mealAutoConfirmFailed(account, meal.get("meal_service_id"), label, reason);
					} catch (RuntimeException notifyError) {
						log.warn("자동 확정 실패 알림 저장 실패 account={}: {}", account, notifyError.getMessage());
					}
				}
			}
		}
		result.put("date_from", fromDate == null ? null : fromDate.toString());
		result.put("date_to", to.toString());
		result.put("completed", completed);
		result.put("failed", failed);
		if (!failures.isEmpty())
			result.put("failures", failures);
		return result;
	}
}
