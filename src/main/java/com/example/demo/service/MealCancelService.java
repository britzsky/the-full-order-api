package com.example.demo.service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.demo.mapper.MealPlanV2Mapper;

/**
 * 저장된 식단표의 끼니(조·중·석식 등) 취소·되살리기와 이력(2026-12-18 사용자 결정 — 옮기기·바꾸기는 하지 않음, 되살리기는 '혹시 모르니까' 남김).
 * <ul>
 * <li>취소: 사유 필수(200자). 지우지 않고 CANCELED + cancel_key=자기 ID로 남긴다. 재고 사용은 되돌린다.</li>
 * <li>이력: tb_account_meal_service_event에 CANCEL(사유·사용자·일시)을 남기고, 식단표마다 취소한 끼니 목록을 보여 준다.</li>
 * <li>되살리기: 취소한 그 날·끼니 자리로만 되돌린다(옮기지 않음). 그 자리에 다른 식단이 있으면 막는다. 필요량·원가를 다시 만들고 상태는 DRAFT. 이력에 RESTORE.</li>
 * <li>이 끼니를 근거로 한 발주는 취소하지 않는다(취소 창에서 보여만 준다). 주문 수정·취소는 주문내역관리에서 한다.</li>
 * </ul>
 * 사용 확정(COMPLETED)한 끼니는 취소하지 않는다. cancel_key 덕분에 취소한 끼니가 있어도 그 자리에 식단을 다시 저장할 수 있다.
 */
@Service
public class MealCancelService {
	private static final int REASON_MAX = 200;
	private final MealPlanV2Mapper mapper;
	private final MealUsageService usage;
	private final MealPlanV2Service plans;

	public MealCancelService(MealPlanV2Mapper mapper, MealUsageService usage, MealPlanV2Service plans) {
		this.mapper = mapper;
		this.usage = usage;
		this.plans = plans;
	}

	/** 사유를 받아 취소한다. 지우지 않고 '취소한 끼니' 이력에 남긴다. */
	@Transactional
	public Map<String, Object> cancel(Map<String, Object> b) {
		if (text(b.get("meal_service_id")).isBlank())
			throw new IllegalArgumentException("취소할 끼니를 골라 주세요.");
		Map<String, Object> found = mapper.lockServiceRow(b);
		if (found == null)
			throw new IllegalArgumentException("끼니를 찾을 수 없습니다.");
		Map<String, Object> row = new HashMap<>(found);
		if ("CANCELED".equals(row.get("status")))
			throw new IllegalArgumentException("이미 취소한 끼니입니다.");
		if ("COMPLETED".equals(row.get("status")))
			throw new IllegalArgumentException("사용 확정한 끼니는 취소할 수 없습니다. 사용 확정을 먼저 풀어 주세요.");
		String reason = reason(b.get("reason"));
		String user = text(b.get("user_id"));

		Map<String, Object> p = new HashMap<>();
		p.put("meal_service_id", row.get("meal_service_id"));
		p.put("account_id", row.get("account_id"));
		p.put("user_id", user);
		usage.cancel(p); // 재고 사용을 되돌리고 CANCELED
		p.put("cancel_key", text(row.get("meal_service_id")));
		p.put("cancel_reason", reason);
		mapper.markCanceled(p);

		Map<String, Object> event = new HashMap<>();
		event.put("meal_service_id", row.get("meal_service_id"));
		event.put("account_id", row.get("account_id"));
		event.put("event_type", "CANCEL");
		event.put("meal_slot", row.get("meal_slot"));
		event.put("from_table_id", row.get("table_id"));
		event.put("from_meal_date", row.get("meal_date"));
		event.put("reason", reason);
		event.put("user_id", user);
		mapper.insertServiceEvent(event);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("code", 200);
		result.put("message", "끼니를 취소했습니다. 취소 이력에 남습니다.");
		result.put("meal_service_id", row.get("meal_service_id"));
		result.put("order_basis", mapper.serviceOrderBasis(Map.of("meal_service_id", row.get("meal_service_id"))));
		return result;
	}

	/** 잘못 취소한 끼니를 그 자리(같은 날·끼니)로 되살린다. 필요량·원가를 다시 만들고 상태는 DRAFT(저장된 식단과 같음). */
	@Transactional
	public Map<String, Object> restore(Map<String, Object> b) {
		if (text(b.get("meal_service_id")).isBlank())
			throw new IllegalArgumentException("되살릴 끼니를 골라 주세요.");
		Map<String, Object> found = mapper.lockServiceRow(b);
		if (found == null)
			throw new IllegalArgumentException("끼니를 찾을 수 없습니다.");
		Map<String, Object> row = new HashMap<>(found);
		if (!"CANCELED".equals(row.get("status")) || text(row.get("cancel_key")).isEmpty())
			throw new IllegalArgumentException("사용자가 취소한 끼니만 되살릴 수 있습니다.");
		String user = text(b.get("user_id"));

		Map<String, Object> slot = new HashMap<>();
		slot.put("meal_service_id", row.get("meal_service_id"));
		slot.put("table_id", row.get("table_id"));
		slot.put("meal_date", row.get("meal_date"));
		slot.put("meal_slot", row.get("meal_slot"));
		Map<String, Object> occupant = mapper.lockSlotOccupant(slot);
		if (occupant != null && !occupant.isEmpty()) {
			if (!"CANCELED".equals(occupant.get("status")))
				throw new IllegalArgumentException("그 날 같은 끼니에 다른 식단이 있습니다. 그 식단을 먼저 취소한 뒤 되살려 주세요.");
			// 식단 저장 때 빠진 끼니(취소, 사유 없음)는 화면에 안 보이는 줄 — 자리만 비운다
			mapper.parkRow(Map.of("meal_service_id", occupant.get("meal_service_id"), "cancel_key", text(occupant.get("meal_service_id"))));
		}

		Map<String, Object> p = new HashMap<>();
		p.put("meal_service_id", row.get("meal_service_id"));
		p.put("account_id", row.get("account_id"));
		p.put("user_id", user);
		mapper.clearCanceled(p);
		plans.recalculate(p); // 상태 DRAFT + 필요량·원가 다시 만들기

		Map<String, Object> event = new HashMap<>();
		event.put("meal_service_id", row.get("meal_service_id"));
		event.put("account_id", row.get("account_id"));
		event.put("event_type", "RESTORE");
		event.put("meal_slot", row.get("meal_slot"));
		event.put("from_table_id", row.get("table_id"));
		event.put("from_meal_date", row.get("meal_date"));
		event.put("to_table_id", row.get("table_id"));
		event.put("to_meal_date", row.get("meal_date"));
		event.put("reason", text(row.get("cancel_reason")).isEmpty() ? null : "취소 사유: " + row.get("cancel_reason"));
		event.put("user_id", user);
		mapper.insertServiceEvent(event);

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("code", 200);
		result.put("message", "끼니를 되살렸습니다. 필요량을 다시 계산했습니다.");
		result.put("meal_service_id", row.get("meal_service_id"));
		return result;
	}

	/** 이 식단표에서 사용자가 취소한 끼니(사유·일시·메뉴·이 끼니 기준 발주 품목 수) */
	public List<Map<String, Object>> canceled(Map<String, Object> p) {
		if (text(p.get("account_id")).isBlank() || text(p.get("table_id")).isBlank())
			throw new IllegalArgumentException("거래처와 식단표가 필요합니다.");
		return mapper.canceledServices(p);
	}

	/** 이 끼니를 근거로 발주한 품목(취소 창에서 보여 준다) */
	public List<Map<String, Object>> orderBasis(Map<String, Object> p) {
		if (text(p.get("meal_service_id")).isBlank())
			throw new IllegalArgumentException("끼니를 골라 주세요.");
		return mapper.serviceOrderBasis(p);
	}

	private static String reason(Object value) {
		String reason = text(value).trim();
		if (reason.isEmpty())
			throw new IllegalArgumentException("취소 사유를 적어 주세요.");
		if (reason.length() > REASON_MAX)
			throw new IllegalArgumentException("취소 사유는 " + REASON_MAX + "자까지 적을 수 있습니다.");
		return reason;
	}

	private static String text(Object value) {
		return value == null ? "" : value.toString();
	}
}
