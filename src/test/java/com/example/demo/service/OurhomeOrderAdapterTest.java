package com.example.demo.service;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
class OurhomeOrderAdapterTest {
    final OurhomeSiteService api=mock(OurhomeSiteService.class);
    final ObjectMapper json=new ObjectMapper();
    final OurhomeOrderAdapter adapter=new OurhomeOrderAdapter(api,json);
    final Map<String,Object> order=Map.of("sold_to","FU0UP","requested_delivery_date","2099-10-01","client_ord","ORDER-1");
    final Map<String,Object> row=Map.of("supplier_item_code","25000689","client_ord_item","1","order_qty",new BigDecimal("0.5"),"purchase_price",3880);
    ObjectNode raw(){var raw=json.createObjectNode().put("rtnCd",0);raw.putObject("result").putArray("data").addObject()
        .put("extnOrderKey","ORDER-1").put("extnOrderNo","1").put("goodcd","25000689").put("rtnCd",0)
        .put("ordQty","0.5").put("salsUcost","3880").put("crud","C").put("depositDt","20991001");return raw;}
    @Test void requiresLineIdentityQuantityPriceAndDateForAcceptance(){
        var raw=raw();assertThat(adapter.normalize(raw,order,List.of(row),false).path("dataBody").path("data").get(0).path("provider_verified").asBoolean()).isTrue();
        ((ObjectNode)raw.path("result").path("data").get(0)).put("ordQty","1");
        assertThat(adapter.normalize(raw,order,List.of(row),false).path("dataBody").path("data").get(0).path("provider_verified").asBoolean()).isFalse();
    }
    @Test void distinguishesEachRejectionFromUnknownAndDoesNotMatchOtherOrders(){
        var raw=raw();var line=(ObjectNode)raw.path("result").path("data").get(0);line.put("rtnCd",-1);
        assertThat(adapter.normalize(raw,order,List.of(row),false).toString()).contains("REJECTED");
        line.put("extnOrderKey","OTHER");assertThat(adapter.normalize(raw,order,List.of(row),false).path("dataBody").path("data")).isEmpty();
    }
    @Test void wholeRequestRejectionMarksEveryLineRejectedWithProviderMessage(){
        var raw=json.createObjectNode().put("rtnCd",-1).put("rtnMsg","주문 마감 시간이 지났습니다.");
        var body=adapter.normalize(raw,order,List.of(row),false).path("dataBody");
        assertThat(body.path("resCd").asText()).isEqualTo("REJECTED");
        assertThat(body.path("data").get(0).path("resCd").asText()).isEqualTo("REJECTED");
        assertThat(body.path("data").get(0).path("errorMsg").asText()).isEqualTo("주문 마감 시간이 지났습니다.");
        var secret=json.createObjectNode().put("rtnCd",-1).put("rtnMsg","invalid clientToken abc");
        assertThat(adapter.normalize(secret,order,List.of(row),false).path("dataBody").path("data").get(0).path("errorMsg").asText()).doesNotContain("abc");
        assertThat(adapter.normalize(raw,order,List.of(row),true).path("dataBody").path("data")).as("조회(대사)에는 적용 안 함").isEmpty();
    }
    @Test void renormalizeRechecksTheSavedLookupAgainstChangedQuantities(){
        // 2026-12-21: 주문 변경 응답 유실 뒤 대사 — 공급사 확정수량(clhaqty 0.8)이 우리 수량(0.5)과 달라 확인 필요였다가,
        // 변경을 반영해 우리 수량을 0.8로 맞추면 저장된 원문만으로(아워홈 재호출 없이) 접수 확인이 된다
        var raw=raw();((ObjectNode)raw.path("result").path("data").get(0)).put("clhaqty","0.8");
        var first=adapter.normalize(raw,order,List.of(row),true);
        assertThat(first.path("dataBody").path("data").get(0).path("provider_verified").asBoolean()).isFalse();
        var changed=new HashMap<String,Object>(row);changed.put("order_qty",new BigDecimal("0.8"));
        var again=adapter.renormalize(first,order,List.of(changed));
        assertThat(again.path("dataBody").path("data").get(0).path("provider_verified").asBoolean()).isTrue();
        verifyNoInteractions(api);
    }
    @Test void duplicateResultIdentityIsNotAccepted(){var raw=raw();((ObjectNode)raw.path("result")).withArray("data").add(raw.path("result").path("data").get(0).deepCopy());assertThat(adapter.normalize(raw,order,List.of(row),false).path("dataBody").path("data")).isEmpty();}
    @Test void requestUsesStableExternalKeysAndDecimalStringsWithoutToken(){
        for(String code:List.of("FU0UP","FU0TT")) {
            when(api.requireSite(code)).thenReturn(new OurhomeSiteService.Site(code,"사업장","HEAD","","","","","",List.of("2099-10-01")));
            var input=new HashMap<>(order); input.put("sold_to",code); input.put("user_id","LOCAL-OPERATOR");
            var request=adapter.request(input,List.of(row));
            assertThat(request.path("ordList").get(0).path("ordQty").asText()).isEqualTo("0.5");
            assertThat(request.path("ordList").get(0).path("extnOrderKey").asText()).isEqualTo("ORDER-1");
            assertThat(request.path("userId").asText()).isEqualTo(code);
            assertThat(request.path("busiplcd").asText()).isEqualTo(code);
            assertThat(request.has("tokenInfo")).isFalse();
        }
        verify(api,never()).submitOrder(any());
    }
}
