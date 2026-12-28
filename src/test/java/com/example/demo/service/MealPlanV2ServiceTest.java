package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.anyMap;
import java.util.*;
import org.junit.jupiter.api.Test;
import com.example.demo.mapper.MealPlanV2Mapper;

class MealPlanV2ServiceTest {
    private final MealPlanV2Mapper mapper=mock(MealPlanV2Mapper.class);
    private final MealUsageService usage=mock(MealUsageService.class);
    private final MealPlanV2Service service=new MealPlanV2Service(mapper,usage);
    private Map<String,Object> payload() {
        return new HashMap<>(Map.of("table_id","PLAN","account_id","ACCOUNT","table_year",2026,"table_month",9,"table_week",2,
            "planned_servings",30,"meals",List.of(Map.of("meal_date","2026-09-15","meal_slot","lunch","meal_slot_code",2,
                "menus",List.of(Map.of("menu_id","RICE","menu_name","쌀밥"))))));
    }
    private void setup() {
        when(mapper.selectMealBudget(anyMap())).thenReturn(Map.of("budget_per_person",10000,"budget_source","DIET_PRICE"));
        doAnswer(invocation->{Map<String,Object> p=invocation.getArgument(0);p.put("meal_service_id",1);return 1;}).when(mapper).insertService(anyMap());
        doAnswer(invocation->{Map<String,Object> p=invocation.getArgument(0);p.put("meal_detail_id",1);return 1;}).when(mapper).insertDetail(anyMap());
        when(mapper.countCompatibleMenu(anyMap())).thenReturn(1);
        when(mapper.selectServiceCostValidation(anyMap())).thenReturn(Map.of("menu_count",1,"recipe_menu_count",1,"ingredient_count",1,"priced_ingredient_count",1,"meal_cost_per_person",1000,"meal_budget_per_person",10000));
    }
    @Test void savesCompletePlanWithSelectedServingsAndRecalculatesRequirements() {
        setup();assertThat(service.saveCompletePlan(payload()).get("id")).isEqualTo("PLAN");
        verify(mapper).insertService(argThat(p->servings(p)==30&&p.get("account_id").equals("ACCOUNT")));
        verify(mapper).insertRequirements(anyMap());verify(mapper).insertCosts(anyMap());
    }
    private static int servings(Map<String,Object> p) { return new java.math.BigDecimal(p.get("planned_servings").toString()).intValueExact(); }
    private static Map<String,Object> meal(String date,String slot,int code,Object servings) {
        Map<String,Object> m=new HashMap<>(Map.of("meal_date",date,"meal_slot",slot,"meal_slot_code",code,"menus",List.of(Map.of("menu_id","RICE","menu_name","쌀밥"))));
        if(servings!=null) m.put("planned_servings",servings);
        return m;
    }
    /** 2026-12-18: 식수는 끼니마다. 끼니 값이 있으면 그것, 없으면 주 기본값 */
    @Test void eachMealKeepsItsOwnServingsAndFallsBackToTheWeekDefault() {
        setup();var p=payload();
        p.put("meals",List.of(meal("2026-09-15","lunch",2,45),meal("2026-09-15","dinner",5,null),meal("2026-09-16","dinner",5,"")));
        service.saveCompletePlan(p);
        verify(mapper).insertService(argThat(s->"lunch".equals(s.get("meal_slot"))&&servings(s)==45));
        verify(mapper,times(2)).insertService(argThat(s->"dinner".equals(s.get("meal_slot"))&&servings(s)==30));
    }
    @Test void weekDefaultIsOptionalWhenEveryMealHasServings() {
        setup();var p=payload();p.remove("planned_servings");
        p.put("meals",List.of(meal("2026-09-15","lunch",2,12)));
        assertThat(service.saveCompletePlan(p).get("id")).isEqualTo("PLAN");
        verify(mapper).insertService(argThat(s->servings(s)==12));
    }
    @Test void badMealServingsNamesTheMealAndSavesNothing() {
        var p=payload();p.put("meals",List.of(meal("2026-09-15","lunch",2,30),meal("2026-09-16","dinner",5,0)));
        assertThatThrownBy(()->service.saveCompletePlan(p)).hasMessageContaining("2026-09-16").hasMessageContaining("dinner").hasMessageContaining("예정 식수");
        verify(mapper,never()).insertPlan(anyMap());
    }
    @Test void failurePropagatesWithDateAndMenuInsteadOfReportingSuccess() {
        setup();when(mapper.countCompatibleMenu(anyMap())).thenReturn(0);
        assertThatThrownBy(()->service.saveCompletePlan(payload())).hasMessageContaining("2026-09-15").hasMessageContaining("쌀밥");
        verify(mapper,never()).insertRequirements(anyMap());
    }
    /** 2026-11-23: 레시피 없는 메뉴는 이름을 알려 주며 막는다('레시피 없음 허용' 메뉴는 쿼리에서 빠져 missing_menu_count에 안 셈) */
    @Test void menuWithoutRecipeIsNamedAndBlocked() {
        setup();
        when(mapper.selectServiceCostValidation(anyMap())).thenReturn(Map.of("menu_count",1,"recipe_menu_count",0,"ingredient_count",0,"missing_menu_count",1,"missing_menu_names","요구르트"));
        assertThatThrownBy(()->service.saveCompletePlan(payload())).hasMessageContaining("요구르트").hasMessageContaining("완제품");
        verify(mapper,never()).insertRequirements(anyMap());
    }
    /** 2026-12-28: 사용량 0은 사용 확정에서 끼니 전체를 막으므로 저장할 때 이름을 알려 주며 막는다 */
    @Test void zeroUsageIngredientIsNamedAndBlocked() {
        setup();
        when(mapper.selectServiceCostValidation(anyMap())).thenReturn(Map.of("menu_count",1,"recipe_menu_count",1,"ingredient_count",2,"zero_usage_count",1,"zero_usage_names","고춧가루"));
        assertThatThrownBy(()->service.saveCompletePlan(payload())).hasMessageContaining("고춧가루").hasMessageContaining("0보다 크게");
        verify(mapper,never()).insertRequirements(anyMap());
    }
    @Test void flaggedMenuWithoutRecipeIsSaved() {
        setup();
        when(mapper.selectServiceCostValidation(anyMap())).thenReturn(Map.of("menu_count",1,"recipe_menu_count",0,"ingredient_count",0,"missing_menu_count",0));
        assertThat(service.saveCompletePlan(payload()).get("id")).isEqualTo("PLAN");
    }
    /**
     * 2026-12-19 버그: 사용자가 취소한 끼니(cancel_key=자기 ID)가 식단을 다시 저장할 때 reopen으로 DRAFT가 되어 되살아나고,
     * 같은 자리에 새 줄도 생겨 필요량이 두 번 잡혔다. 저장은 취소한 끼니를 건드리지 않는다(같은 자리의 일반 줄은 그대로 되살림).
     */
    @Test void savingPlanDoesNotReviveUserCanceledMeal() {
        setup();
        Map<String,Object> canceled=new HashMap<>(Map.of("meal_service_id",9,"meal_date","2026-09-15","meal_slot","lunch","status","CANCELED","cancel_key","9"));
        Map<String,Object> live=new HashMap<>(Map.of("meal_service_id",8,"meal_date","2026-09-15","meal_slot","lunch","status","DRAFT","cancel_key",""));
        when(mapper.services(anyMap())).thenReturn(List.of(canceled,live));
        service.saveCompletePlan(payload());
        verify(usage,never()).reopen(argThat(p->Integer.valueOf(9).equals(p.get("meal_service_id"))));
        verify(usage,never()).cancel(argThat(p->Integer.valueOf(9).equals(p.get("meal_service_id"))));
        verify(usage).reopen(argThat(p->Integer.valueOf(8).equals(p.get("meal_service_id"))));
    }
    /** 2026-12-19 버그: 화면용 상세 조회는 취소한 끼니를 빼고 돌려준다(취소한 메뉴가 식단표·편집 창에 남던 문제) */
    @Test void detailsForScreenHideCanceledMeals() {
        service.details(Map.of("account_id","ACCOUNT","table_id","PLAN"));
        verify(mapper).details(argThat(p->"Y".equals(p.get("exclude_canceled"))&&"PLAN".equals(p.get("table_id"))));
    }
    @Test void userCanceledOnlyWhenCancelKeyIsSet() {
        assertThat(MealPlanV2Service.userCanceled(Map.of("cancel_key","9"))).isTrue();
        assertThat(MealPlanV2Service.userCanceled(Map.of("cancel_key",""))).isFalse();
        assertThat(MealPlanV2Service.userCanceled(Map.of("status","CANCELED"))).isFalse(); // 반영 SQL 전 DB(칸 없음)
    }
    @Test void missingServingsDoesNotCreateAHeader() {
        var p=payload();p.remove("planned_servings");
        assertThatThrownBy(()->service.saveCompletePlan(p)).hasMessageContaining("예정 식수");
        verify(mapper,never()).insertPlan(anyMap());
    }
}
