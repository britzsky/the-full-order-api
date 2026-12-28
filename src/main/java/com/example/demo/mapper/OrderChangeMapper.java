package com.example.demo.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;

/** 주문내역관리(2026-12-18): 보낸 주문의 수량 변경·품목 취소를 공급사에 보내고 결과·이력을 남긴다. */
@Mapper
public interface OrderChangeMapper {
	/** 변경할 발주서 잠금(공급사·사업장 포함) */
	Map<String, Object> lockOrder(Map<String, Object> p);

	/** 발주서 품목 잠금(상품 스냅샷 포함) */
	List<Map<String, Object>> lockItems(Map<String, Object> p);

	/** 공급사가 받아들인 수량 변경·취소를 품목에 반영 */
	int applyItemChange(Map<String, Object> p);

	/** 품목 금액 합으로 발주서 합계를 다시 쓰고, 살아 있는 품목이 없으면 발주서도 취소 */
	int refreshOrder(Map<String, Object> p);

	int insertExchange(Map<String, Object> p);

	int finishExchange(Map<String, Object> p);

	/** 변경 이력을 남기고 p에 change_id를 채운다 */
	int insertItemChange(Map<String, Object> p);

	/** 보내기 전에 남긴 이력에 공급사 결과를 채운다 */
	int finishItemChange(Map<String, Object> p);

	/** 결과를 아직 모르는 변경이 있는 품목 순번 */
	List<String> unresolvedItems(Map<String, Object> p);

	/** 발주서들의 품목 변경 이력(최근 것 먼저) */
	List<Map<String, Object>> itemChanges(Map<String, Object> p);
}
