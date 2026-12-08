package com.example.demo.service;

import java.math.BigDecimal;

/**
 * 끼니당 양념 단가(1인, 2026-12-08 사용자 결정). 레시피에 넣지 않는 소금·기름·양념 몫으로 끼니 단가에서 떼어 둔다.
 * 본식(slot_kind MAIN)만: 요양원(account_type 1) 150원, 산업체(4)·학교(5) 300원. 간식·후식과 그 밖의 유형은 0원. 업장별로 바꾸지 않는다.
 * 쓰는 곳: 끼니 설정(메뉴에 쓸 수 있는 금액 = 끼니 단가 − 양념, 자동 구성·편집 화면 초과 표시), 주간 식단가 정산(끼니 원가 = 메뉴 원가 + 양념).
 */
public final class SeasoningCost {
	static final BigDecimal NURSING_HOME = new BigDecimal("150");
	static final BigDecimal INDUSTRY_SCHOOL = new BigDecimal("300");

	private SeasoningCost() {
	}

	public static BigDecimal perMeal(Object accountType, Object slotKind) {
		if (!"MAIN".equals(slotKind == null ? null : String.valueOf(slotKind).trim()))
			return BigDecimal.ZERO;
		String type = accountType == null ? "" : String.valueOf(accountType).trim();
		return switch (type) {
		case "1" -> NURSING_HOME;
		case "4", "5" -> INDUSTRY_SCHOOL;
		default -> BigDecimal.ZERO;
		};
	}
}
