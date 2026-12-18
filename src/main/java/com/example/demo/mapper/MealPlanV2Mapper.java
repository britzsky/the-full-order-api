package com.example.demo.mapper;

import java.util.List;
import java.util.Map;

import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MealPlanV2Mapper {
	List<Map<String, Object>> plans(Map<String, Object> p);

	int insertPlan(Map<String, Object> p);

	int updatePlan(Map<String, Object> p);

	int deletePlan(Map<String, Object> p);

	List<Map<String, Object>> services(Map<String, Object> p);

	Map<String, Object> selectMealBudget(Map<String, Object> p);

	int insertService(Map<String, Object> p);

	int updateService(Map<String, Object> p);

	int deleteService(Map<String, Object> p);

	List<Map<String, Object>> details(Map<String, Object> p);

	int accountMenuExists(Map<String, Object> p);

	int countCompatibleMenu(Map<String, Object> p);

	Map<String, Object> selectServiceCostValidation(Map<String, Object> p);

	int insertDetail(Map<String, Object> p);

	int updateDetail(Map<String, Object> p);

	int deleteDetail(Map<String, Object> p);

	int deleteDetailsByService(Map<String, Object> p);

	List<Map<String, Object>> costs(Map<String, Object> p);

	List<Map<String, Object>> requirements(Map<String, Object> p);

	int deleteCosts(Map<String, Object> p);

	int deleteRequirements(Map<String, Object> p);

	int insertCosts(Map<String, Object> p);

	int insertRequirements(Map<String, Object> p);

	// 주간 식단가 정산: 식사별 식단가·원가·단가 미등록 수·특식
	List<Map<String, Object>> budgetRows(Map<String, Object> p);

	// 끼니 취소·취소 이력(2026-12-18)
	Map<String, Object> lockServiceRow(Map<String, Object> p);

	int markCanceled(Map<String, Object> p);

	Map<String, Object> lockSlotOccupant(Map<String, Object> p);

	int parkRow(Map<String, Object> p);

	int clearCanceled(Map<String, Object> p);

	int insertServiceEvent(Map<String, Object> p);

	List<Map<String, Object>> canceledServices(Map<String, Object> p);

	List<Map<String, Object>> serviceOrderBasis(Map<String, Object> p);
}
