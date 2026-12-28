package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import com.example.demo.mapper.OrderWorkflowMapper;
import com.example.demo.mapper.SupplierIntegrationMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class OrderWorkflowServiceTest {
    private final OrderWorkflowMapper mapper=mock(OrderWorkflowMapper.class);
    private final SupplierIntegrationMapper catalog=mock(SupplierIntegrationMapper.class);
    private final WelstoryItemLookupService api=mock(WelstoryItemLookupService.class);
    private final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    private final ObjectMapper json=new ObjectMapper();
    private final ShortageProcurementService shortages=mock(ShortageProcurementService.class);
    private OrderWorkflowService service;
    private ObjectNode payload;
    @BeforeEach void setup() throws Exception {
        when(manager.getTransaction(any())).thenAnswer(i->new SimpleTransactionStatus());
        when(mapper.order(anyMap())).thenReturn(null);
        service=new OrderWorkflowService(mapper,catalog,api,json,manager,shortages);
        payload=json.createObjectNode();
        String day=LocalDate.now().plusDays(2).format(DateTimeFormatter.BASIC_ISO_DATE);
        payload.putObject("order").put("account_id","ACCOUNT").put("sold_to","A0000001").put("request_key","12345678-1234-1234-1234-123456789000").put("req_delivery_date",day);
        payload.putArray("items").addObject().put("welstory_item_code","1000000001").put("order_qty",2);
        Map<String,Object> offer=new HashMap<>();
        offer.put("lead_time_days",1);offer.put("cutoff_time","11:00:00");
        offer.put("supplier_id",1L);offer.put("product_status","ACTIVE");
        offer.put("purchase_price",1000);offer.put("base_qty",1000);offer.put("minimum_order_qty",1);offer.put("order_increment_qty",1);
        offer.put("decimal_order_allowed","N");offer.put("supplier_item_code","1000000001");offer.put("base_unit","g");offer.put("order_unit","EA");
        when(catalog.offers(anyMap())).thenReturn(List.of(offer));
        offer.put("supplier_product_id", 10L);
        offer.put("product_name", "양파 1kg");
        when(api.call(eq("/fdapi/service/payer-realtime-item"),any())).thenReturn(json.readTree("{\"dataBody\":{\"resCd\":\"S0000\",\"data\":{\"price\":\"1000\",\"stopType\":\"\"}}}"));
        when(api.call(eq("/fdapi/service/payer-soldto-order"),any())).thenReturn(json.readTree("{\"dataBody\":{\"resCd\":\"S0000\",\"data\":[{\"clientOrdItem\":\"1\",\"resCd\":\"S0000\"}]}}"));
    }
    @Test void commitsInternalOrderBeforeSendingExternalOrder() {
        assertThat(service.order(payload).get("status")).isEqualTo("ORDERED");
        var sequence=inOrder(mapper,manager,api);
        sequence.verify(mapper).insertOrder(anyMap());sequence.verify(mapper).insertItem(anyMap());
        sequence.verify(mapper).insertExchange(anyMap());sequence.verify(manager).commit(any());
        sequence.verify(api).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void missingDeadlineRequiresManualConfirmationBeforeAnyProviderCall() {
        var row=new HashMap<>(catalog.offers(Map.of()).get(0));row.remove("cutoff_time");when(catalog.offers(anyMap())).thenReturn(List.of(row));
        assertThatThrownBy(()->service.order(payload)).hasMessageContaining("미확인 · 본사 확인 요망");verifyNoInteractions(api);
        ((ObjectNode)payload.path("items").get(0)).put("delivery_terms_confirmed",true);
        service.order(payload);
        verify(mapper).insertItem(argThat(item->Boolean.TRUE.equals(item.get("delivery_terms_confirmed"))&&item.get("product_snapshot").toString().contains("delivery_terms_confirmed")));
    }
    @Test void ourhomeUsesItsOwnAdapterAndFiveCharacterSiteWithStableOrderKey() {
        OurhomeOrderAdapter ourhome=mock(OurhomeOrderAdapter.class);service.setOurhome(ourhome);
        ((ObjectNode)payload.path("order")).put("supplier_code","OURHOME").put("sold_to","FU0UP");
        when(ourhome.validate(anyString(),anyString(),anyString(),anyMap(),any())).thenReturn(json.createObjectNode().put("itemCode","1000000001").put("price",1000));
        when(ourhome.request(anyMap(),anyList())).thenAnswer(i->json.createObjectNode().put("extnOrderKey",((Map<?,?>)i.getArgument(0)).get("client_ord").toString()));
        ObjectNode response=json.createObjectNode();response.putObject("dataBody").put("resCd","S0000").putArray("data").addObject().put("clientOrdItem","1").put("resCd","S0000");
        when(ourhome.submit(any(),anyMap(),anyList())).thenReturn(response);
        assertThat(service.order(payload).get("status")).isEqualTo("ORDERED");
        verifyNoInteractions(api);
        verify(catalog).offers(argThat(p->"OURHOME".equals(p.get("supplier_code"))&&"FU0UP".equals(p.get("external_site_code"))));
        verify(mapper).insertOrder(argThat(p->p.get("client_ord").equals(p.get("purchase_order_id"))));
        var sequence=inOrder(mapper,manager,ourhome);sequence.verify(mapper).insertOrder(anyMap());sequence.verify(manager).commit(any());sequence.verify(ourhome).submit(any(),anyMap(),anyList());
    }
    @Test void orderRemembersTheIngredientToStockWithoutLinkingTheProduct() {
        ((ObjectNode)payload.path("items").get(0)).put("source_ingredient_id","ONION");
        when(mapper.lockSourceIngredient(anyMap())).thenReturn(Map.of("base_unit","g"));
        service.order(payload);
        verify(mapper).insertItem(argThat(row -> "ONION".equals(row.get("source_ingredient_id"))
            && Long.valueOf(10L).equals(row.get("supplier_product_id"))
            && row.get("product_snapshot").toString().contains("provider_realtime_product")));
    }
    @Test void unknownIngredientIsRejectedBeforeProviderOrder() {
        ((ObjectNode)payload.path("items").get(0)).put("source_ingredient_id","OTHER_ACCOUNT");
        assertThatThrownBy(() -> service.order(payload)).hasMessageContaining("거래처 식재료");
        verify(api,never()).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void orderChoosesThePackThatConvertsToTheIngredientUnit() {
        ((ObjectNode)payload.path("items").get(0)).put("source_ingredient_id","ONION");
        when(mapper.lockSourceIngredient(anyMap())).thenReturn(Map.of("base_unit","g"));
        var offer = new HashMap<>(catalog.offers(Map.of()).get(0));
        offer.put("base_qty",1); offer.put("base_unit","EA"); offer.put("alt_base_qty",2000); offer.put("alt_base_unit","g");
        when(catalog.offers(anyMap())).thenReturn(List.of(offer));
        service.order(payload);
        verify(mapper).insertItem(argThat(row -> "g".equals(row.get("base_unit")) && new BigDecimal("2000").compareTo((BigDecimal)row.get("base_qty"))==0));
    }
    @Test void typedPackQuantityIsUsedWhenUnitsCannotConvert() {
        var item=(ObjectNode)payload.path("items").get(0);
        item.put("source_ingredient_id","TOFU");item.put("stock_base_qty_per_unit","300");
        when(mapper.lockSourceIngredient(anyMap())).thenReturn(Map.of("base_unit","g"));
        var offer = new HashMap<>(catalog.offers(Map.of()).get(0));
        offer.put("base_qty",1); offer.put("base_unit","EA");
        when(catalog.offers(anyMap())).thenReturn(List.of(offer));
        service.order(payload);
        verify(mapper).insertItem(argThat(row -> "g".equals(row.get("base_unit")) && new BigDecimal("300").compareTo(new BigDecimal(row.get("base_qty").toString()))==0));
    }
    @Test void unconvertiblePackWithoutTypedQuantityIsRejected() {
        ((ObjectNode)payload.path("items").get(0)).put("source_ingredient_id","TOFU");
        when(mapper.lockSourceIngredient(anyMap())).thenReturn(Map.of("base_unit","g"));
        var offer = new HashMap<>(catalog.offers(Map.of()).get(0));
        offer.put("base_qty",1); offer.put("base_unit","EA");
        when(catalog.offers(anyMap())).thenReturn(List.of(offer));
        assertThatThrownBy(() -> service.order(payload)).hasMessageContaining("1포장당 수량 입력 요망");
        verify(api,never()).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void productOnlyPurchaseLeavesTheIngredientForReceipt() {
        service.order(payload);
        verify(mapper).insertItem(argThat(row -> "".equals(row.get("source_ingredient_id")) && Long.valueOf(10L).equals(row.get("supplier_product_id"))));
        verify(mapper,never()).lockSourceIngredient(anyMap());
        verify(mapper,never()).ensureBalance(anyMap());
    }
    @Test void failedInternalSaveDoesNotSendOrder() {
        when(mapper.insertItem(anyMap())).thenThrow(new IllegalStateException("DB unavailable"));
        assertThatThrownBy(()->service.order(payload)).isInstanceOf(IllegalStateException.class);
        verify(api,never()).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void timeoutKeepsAnUnknownOrderForReconciliation() {
        when(api.call(eq("/fdapi/service/payer-soldto-order"),any())).thenThrow(new IllegalStateException("timeout"));
        assertThat(service.order(payload).get("status")).isEqualTo("UNKNOWN");
        verify(mapper).updateOrder(argThat(p->"UNKNOWN".equals(p.get("status"))));
    }
    @Test void repeatedRequestReturnsSavedResultWithoutCallingProvider() {
        Map<String,Object> saved=new HashMap<>();saved.put("account_id","ACCOUNT");saved.put("purchase_order_id","saved");saved.put("status","UNKNOWN");
        saved.put("requested_delivery_date",LocalDate.now().plusDays(2).toString());
        when(mapper.order(anyMap())).thenReturn(saved);
        when(mapper.items(anyMap())).thenReturn(List.of(Map.of("supplier_item_code","1000000001","order_qty",2)));
        assertThat(service.order(payload).get("replayed")).isEqualTo(true);
        verifyNoInteractions(api);
    }
    @Test void missingItemResponseIsNotReportedAsSuccess() throws Exception {
        when(api.call(eq("/fdapi/service/payer-soldto-order"),any())).thenReturn(json.readTree("{\"dataBody\":{\"resCd\":\"S0000\",\"data\":[]}}"));
        assertThat(service.order(payload).get("status")).isEqualTo("UNKNOWN");
    }
    @Test void validatesMinimumIncrementAndDecimalRules() {
        assertThatThrownBy(()->OrderWorkflowService.validateQuantity(new BigDecimal("1.5"),BigDecimal.ONE,new BigDecimal("0.5"),"N")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->OrderWorkflowService.validateQuantity(new BigDecimal("4"),new BigDecimal("3"),new BigDecimal("3"),"Y")).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(()->OrderWorkflowService.validateQuantity(new BigDecimal("6"),new BigDecimal("3"),new BigDecimal("3"),"N")).doesNotThrowAnyException();
    }
    @Test void rechecksShortageUnderSupplierLockBeforeSavingOrSending() {
        payload.withObject("/order").putObject("shortage_criteria").put("source","PLAN");
        doThrow(new IllegalArgumentException("이미 발주된 부족량")).when(shortages).validateSubmission(anyMap(),anyList());
        assertThatThrownBy(()->service.order(payload)).hasMessageContaining("이미 발주된 부족량");
        var sequence=inOrder(mapper,shortages);sequence.verify(mapper).lockSupplier(anyMap());sequence.verify(shortages).validateSubmission(anyMap(),anyList());
        verify(mapper,never()).insertOrder(anyMap());verify(api,never()).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    /** 2026-12-18: 저장된 식단 기준 발주는 품목마다 근거 끼니를 발주와 같은 트랜잭션에 남긴다(품목 식재료가 필요한 끼니만) */
    @Test void planOrderRecordsTheMealsEachItemWasOrderedFor() {
        payload.withObject("/order").putObject("shortage_criteria").put("source","PLAN").put("table_id","T1");
        ((ObjectNode)payload.path("items").get(0)).put("source_ingredient_id","ONION");
        when(mapper.lockSourceIngredient(anyMap())).thenReturn(Map.of("base_unit","g"));
        Map<String,Object> lunch=new HashMap<>(Map.of("meal_service_id",11L,"table_id","T1","meal_date","2026-12-21","meal_slot","2","planned_servings",80,"menu_id","M1","ingredient_id","ONION","required_base_qty",4000,"base_unit","g"));
        Map<String,Object> dinner=new HashMap<>(lunch);dinner.put("meal_service_id",12L);dinner.put("meal_slot","5");dinner.put("planned_servings",30);
        Map<String,Object> garlic=new HashMap<>(lunch);garlic.put("ingredient_id","GARLIC");
        when(shortages.planBasis(anyMap())).thenReturn(Map.of("ONION",List.of(lunch,dinner),"GARLIC",List.of(garlic)));
        assertThat(service.order(payload).get("status")).isEqualTo("ORDERED");
        verify(mapper,times(2)).insertMealBasis(anyMap());
        verify(mapper).insertMealBasis(argThat(b->Long.valueOf(12L).equals(b.get("meal_service_id"))&&"1".equals(b.get("client_ord_item"))
            &&"ACCOUNT".equals(b.get("account_id"))&&b.get("purchase_order_id")!=null&&Integer.valueOf(30).equals(b.get("planned_servings"))));
        var sequence=inOrder(mapper,manager,api);
        sequence.verify(mapper).insertItem(anyMap());sequence.verify(mapper,times(2)).insertMealBasis(anyMap());
        sequence.verify(manager).commit(any());sequence.verify(api).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void ordersWithoutPlanCriteriaRecordNoMealBasis() {
        service.order(payload);
        verify(mapper,never()).insertMealBasis(anyMap());verify(shortages,never()).planBasis(anyMap());
    }
    /** 2026-12-18 사용자 결정: 저장 전 식단(DRAFT)으로는 발주하지 않는다 — 근거 끼니를 남길 수 없어서 */
    @Test void unsavedDraftPlanCannotBeOrdered() {
        payload.withObject("/order").putObject("shortage_criteria").put("source","DRAFT");
        assertThatThrownBy(()->service.order(payload)).hasMessageContaining("먼저 저장");
        verify(mapper,never()).insertOrder(anyMap());verify(api,never()).call(eq("/fdapi/service/payer-soldto-order"),any());
    }
    @Test void emptyLookupDoesNotEraseKnownOrderFailureOrOriginalExchange() throws Exception {
        Map<String,Object> saved=new HashMap<>(Map.of("account_id","ACCOUNT","purchase_order_id","saved","supplier_code","WELSTORY",
            "status","FAILED","sold_to","A0000001","requested_delivery_date",LocalDate.now().toString(),"client_ord","CLIENT",
            "supplier_result_code","EE207","supplier_result_message","주문이 가능한 일자가 아닙니다."));
        when(mapper.order(anyMap())).thenReturn(saved);
        when(api.call(eq("/fdapi/service/payer-order-list"),any())).thenReturn(json.readTree("{\"dataBody\":{\"resCd\":\"EE120\",\"resMsg\":\"조회 결과가 없습니다.\",\"data\":[]}}"));
        var result=service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","saved"));
        assertThat(result.get("status")).isEqualTo("FAILED");
        assertThat(result.get("query_result_code")).isEqualTo("EE120");
        assertThat(saved.get("supplier_result_code")).isEqualTo("EE207");
        verify(mapper,never()).updateOrder(anyMap());verify(mapper,never()).updateItem(anyMap());verify(mapper,never()).finishExchange(anyMap());
        saved.put("status","UNKNOWN");
        assertThat(service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","saved")).get("status")).isEqualTo("UNKNOWN");
    }
    @Test void ourhomeOrderMissingFromSupplierLookupBecomesNotAcceptedAfterGracePeriod() {
        OurhomeOrderAdapter ourhome=mock(OurhomeOrderAdapter.class);service.setOurhome(ourhome);
        Map<String,Object> saved=new HashMap<>(Map.of("account_id","ACCOUNT","purchase_order_id","oh","supplier_code","OURHOME",
            "status","UNKNOWN","sold_to","FU0UR","requested_delivery_date","2026-10-09","client_ord","OH-1"));
        saved.put("ordered_at",java.time.LocalDateTime.now().minusMinutes(10));
        when(mapper.order(anyMap())).thenReturn(saved);
        when(mapper.items(anyMap())).thenReturn(List.of(new HashMap<>(Map.of("client_ord_item","1","supplier_item_code","25004786","order_qty",1,"item_status","SENDING"))));
        var empty=json.createObjectNode();empty.putObject("dataBody").putArray("data");
        when(ourhome.reconcile(anyMap(),anyList())).thenReturn(empty);
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","oh"));
        verify(mapper).updateItem(argThat(item->"FAILED".equals(item.get("item_status"))&&"NOT_FOUND".equals(item.get("supplier_result_code"))));
        assertThat(saved.get("status")).isEqualTo("FAILED");
    }
    // 2026-12-21: 주문 변경 응답 유실(UNKNOWN) 뒤 대사 — 공급사 수량으로 변경 반영 여부를 확정해야 품목이 UNKNOWN으로 막히지 않는다
    private Map<String,Object> welstoryOrder() {
        Map<String,Object> saved=new HashMap<>(Map.of("account_id","ACCOUNT","purchase_order_id","po","supplier_code","WELSTORY",
            "status","CONFIRMED","sold_to","A0000001","requested_delivery_date","2026-12-23","client_ord","C1"));
        when(mapper.order(anyMap())).thenReturn(saved);
        return saved;
    }
    private Map<String,Object> item(int qty) {
        return new HashMap<>(Map.of("client_ord_item","1","supplier_item_code","1000000001","order_qty",qty,"item_status","CONFIRMED",
            "received_order_qty",0,"shortage_order_qty",0));
    }
    private void pendingChange(String type,int before,int after) {
        when(mapper.pendingItemChanges(anyMap())).thenReturn(List.of(new HashMap<>(Map.of("change_id",7L,"client_ord_item","1",
            "change_type",type,"before_qty",before,"after_qty",after))));
        when(mapper.resolveItemChange(anyMap())).thenReturn(1);
    }
    private void welstoryLookup(String line) throws Exception {
        when(api.call(eq("/fdapi/service/payer-order-list"),any())).thenReturn(json.readTree(
            "{\"dataBody\":{\"resCd\":\"S0000\",\"data\":["+line+"]}}"));
    }
    @Test void lostQuantityChangeThatTheSupplierAppliedIsConfirmedByReconcile() throws Exception {
        var saved=welstoryOrder();
        pendingChange("QTY",2,3);
        when(mapper.items(anyMap())).thenReturn(List.of(item(2)),List.of(item(3)));
        welstoryLookup("{\"clientOrd\":\"C1\",\"clientOrdItem\":\"001\",\"itemCode\":\"1000000001\",\"ordQty\":\"3\",\"resCd\":\"S0000\"}");
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","po"));
        verify(mapper).resolveItemChange(argThat(c->"APPLIED".equals(c.get("change_status"))&&Long.valueOf(7).equals(c.get("change_id"))));
        verify(mapper).applyConfirmedItemChange(argThat(c->"QTY".equals(c.get("change_type"))&&Integer.valueOf(3).equals(c.get("after_qty"))));
        verify(mapper).refreshOrderTotal(anyMap());
        verify(mapper).updateItem(argThat(i->"CONFIRMED".equals(i.get("item_status"))));
        assertThat(saved.get("status")).as("수량 불일치로 막히지 않음").isEqualTo("CONFIRMED");
    }
    @Test void lostQuantityChangeThatNeverReachedTheSupplierIsMarkedRejected() throws Exception {
        var saved=welstoryOrder();
        pendingChange("QTY",2,3);
        when(mapper.items(anyMap())).thenReturn(List.of(item(2)));
        welstoryLookup("{\"clientOrd\":\"C1\",\"clientOrdItem\":\"1\",\"itemCode\":\"1000000001\",\"ordQty\":\"2\",\"resCd\":\"S0000\"}");
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","po"));
        verify(mapper).resolveItemChange(argThat(c->"REJECTED".equals(c.get("change_status"))));
        verify(mapper,never()).applyConfirmedItemChange(anyMap());
        assertThat(saved.get("status")).isEqualTo("CONFIRMED");
    }
    @Test void supplierQuantityMatchingNeitherSideLeavesTheChangeUnknown() throws Exception {
        welstoryOrder();
        pendingChange("QTY",2,3);
        when(mapper.items(anyMap())).thenReturn(List.of(item(2)));
        welstoryLookup("{\"clientOrd\":\"C1\",\"clientOrdItem\":\"1\",\"itemCode\":\"1000000001\",\"ordQty\":\"5\",\"resCd\":\"S0000\"}");
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","po"));
        verify(mapper).resolveItemChange(argThat(c->"UNKNOWN".equals(c.get("change_status"))&&c.get("supplier_message").toString().contains("공급사에 확인")));
        verify(mapper,never()).applyConfirmedItemChange(anyMap());
        verify(mapper).updateItem(argThat(i->"UNKNOWN".equals(i.get("item_status"))));
    }
    @Test void lostCancelThatTheSupplierDeletedCancelsTheItem() throws Exception {
        welstoryOrder();
        pendingChange("CANCEL",2,0);
        var canceled=item(2);canceled.put("item_status","CANCELED");
        var other=new HashMap<String,Object>(item(1));other.put("client_ord_item","2");
        when(mapper.items(anyMap())).thenReturn(List.of(item(2),other),List.of(canceled,other));
        welstoryLookup("{\"clientOrd\":\"C1\",\"clientOrdItem\":\"1\",\"itemCode\":\"1000000001\",\"ordQty\":\"2\",\"ordItemStatus\":\"D\",\"resCd\":\"S0000\"},"
            +"{\"clientOrd\":\"C1\",\"clientOrdItem\":\"2\",\"itemCode\":\"1000000001\",\"ordQty\":\"1\",\"resCd\":\"S0000\"}");
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","po"));
        verify(mapper).resolveItemChange(argThat(c->"APPLIED".equals(c.get("change_status"))));
        verify(mapper).applyConfirmedItemChange(argThat(c->"CANCEL".equals(c.get("change_type"))));
        verify(mapper,never()).updateItem(argThat(i->"1".equals(i.get("client_ord_item"))));
    }
    @Test void ourhomeLostCancelIsConfirmedFromTheSavedLookupWithoutCallingAgain() throws Exception {
        OurhomeOrderAdapter ourhome=mock(OurhomeOrderAdapter.class);service.setOurhome(ourhome);
        Map<String,Object> saved=new HashMap<>(Map.of("account_id","ACCOUNT","purchase_order_id","oh","supplier_code","OURHOME",
            "status","CONFIRMED","sold_to","FU0UR","requested_delivery_date","2026-12-23","client_ord","OH-1"));
        when(mapper.order(anyMap())).thenReturn(saved);
        pendingChange("CANCEL",2,0);
        when(mapper.items(anyMap())).thenReturn(List.of(item(2)));
        var lookup=json.readTree("{\"provider_response\":{\"rtnCd\":0,\"data\":[{\"extnOrderKey\":\"OH-1\",\"extnOrderNo\":\"1\",\"goodcd\":\"1000000001\",\"clhaqty\":\"2\",\"delYn\":\"Y\"}]},"
            +"\"dataBody\":{\"resCd\":\"S0000\",\"data\":[{\"clientOrdItem\":\"1\",\"resCd\":\"\"}]}}");
        when(ourhome.reconcile(anyMap(),anyList())).thenReturn(lookup);
        when(ourhome.renormalize(any(),anyMap(),anyList())).thenReturn(lookup);
        service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","oh"));
        verify(mapper).applyConfirmedItemChange(argThat(c->"CANCEL".equals(c.get("change_type"))));
        verify(ourhome,times(1)).reconcile(anyMap(),anyList());
        verify(ourhome).renormalize(any(),anyMap(),anyList());
    }
    @Test void reconcileWaitsWhileAChangeIsBeingSent() {
        welstoryOrder();
        when(mapper.sendingItemChanges(anyMap())).thenReturn(1);
        assertThatThrownBy(()->service.reconcile(Map.of("account_id","ACCOUNT","purchase_order_id","po"))).hasMessageContaining("보내는 중");
        verify(mapper,never()).resolveItemChange(anyMap());
    }
    @Test void recentOurhomeUnknownOrderIsNotClosedByEmptyLookup() {
        Map<String,Object> recent=new HashMap<>(Map.of("status","UNKNOWN"));
        recent.put("ordered_at",java.time.LocalDateTime.now().minusMinutes(1));
        assertThat(OrderWorkflowService.notFoundLongEnough(recent)).as("5분 전에는 확정하지 않음").isFalse();
        recent.put("ordered_at",java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(6)));
        assertThat(OrderWorkflowService.notFoundLongEnough(recent)).isTrue();
        recent.put("status","ORDERED");
        assertThat(OrderWorkflowService.notFoundLongEnough(recent)).as("접수 확인된 주문은 대상 아님").isFalse();
    }
}
