package com.example.demo.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;

/** 발주 전송 전 저장, 결과 대사와 입고 잠금에 사용하는 현재 스키마 매퍼. 재고는 거래처 식재료 단위(상품 연결 없음). */
@Mapper
public interface OrderWorkflowMapper {
	Map<String, Object> lockSourceIngredient(Map<String, Object> params);

	Map<String, Object> order(Map<String, Object> params);

	Map<String, Object> lockOrder(Map<String, Object> params);

	List<Map<String, Object>> orders(Map<String, Object> params);

	List<Map<String, Object>> items(Map<String, Object> params);

	int insertOrder(Map<String, Object> params);

	int insertItem(Map<String, Object> params);

	/** 발주 품목의 근거 끼니(2026-12-18) */
	int insertMealBasis(Map<String, Object> params);

	int updateOrder(Map<String, Object> params);

	int updateItem(Map<String, Object> params);

	int insertExchange(Map<String, Object> params);

	int finishExchange(Map<String, Object> params);

	int insertReconciliation(Map<String, Object> params);

	/** 주문 대사(2026-12-21): 품목별 가장 최근 주문 변경이 응답 유실(UNKNOWN)인 것 */
	List<Map<String, Object>> pendingItemChanges(Map<String, Object> params);

	/** 지금 공급사에 보내는 중인 주문 변경 수 */
	int sendingItemChanges(Map<String, Object> params);

	int applyConfirmedItemChange(Map<String, Object> params);

	int resolveItemChange(Map<String, Object> params);

	int refreshOrderTotal(Map<String, Object> params);

	int ensureBalance(Map<String, Object> params);

	// 상품만 발주한 품목에 입고할 때 고른 식재료·환산값을 기록
	int assignItemIngredient(Map<String, Object> params);

	Map<String, Object> receiptItem(Map<String, Object> params);

	int refreshReceipt(Map<String, Object> params);

	int manualReceiptCount(Map<String, Object> params);

	Long lockSupplier(Map<String, Object> params);

	List<String> clientOrderKeys(Map<String, Object> params);
}
