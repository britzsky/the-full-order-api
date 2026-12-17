package com.example.demo.security;

import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkspaceSecurityTest {
    JdbcTemplate jdbc;
    MockMvc mvc;
    @RestController static class Endpoint {
        @GetMapping({"/v2/inventory/movements", "/v2/supplier-integration/site-mapping", "/v2/dist/shop/products", "/v2/dist/shop/orders", "/v2/workspace/instagram", "/v2/contents", "/v2/contents/1/pdf-url", "/v2/contents/stats", "/v2/contents/1/stats"})
        Map<String,Object> read() { return Map.of("ok",true); }
        @PostMapping({"/v2/inventory/adjust", "/v2/contents", "/v2/contents/upload-url", "/v2/contents/1/events", "/v2/contents/1/like"})
        Map<String,Object> write(@RequestBody Map<String,Object> body) { return body; }
    }
    @BeforeEach void setup() {
        jdbc=mock(JdbcTemplate.class);
        var access=new WorkspaceAccess(jdbc);
        mvc=MockMvcBuilders.standaloneSetup(new Endpoint())
            .addInterceptors(new WorkspaceSecurityConfig(access).interceptor())
            .setControllerAdvice(new WorkspaceBodyAdvice(access,new ObjectMapper())).build();
    }
    MockHttpSession session(String role) {
        var session=new MockHttpSession();
        session.setAttribute(WorkspaceUser.SESSION_KEY,new WorkspaceUser("worker",""+role,"A"));
        return session;
    }
    @Test void requiresSession() throws Exception {
        mvc.perform(get("/v2/inventory/movements").param("account_id","A")).andExpect(status().isUnauthorized());
    }
    /** 손님은 더채움몰 상품·인스타그램만(2026-11-12), 내 주문은 로그인 필요 */
    @Test void guestReadsOnlyMallProductsAndInstagram() throws Exception {
        mvc.perform(get("/v2/dist/shop/products")).andExpect(status().isOk());
        mvc.perform(get("/v2/workspace/instagram")).andExpect(status().isOk());
        mvc.perform(get("/v2/dist/shop/orders")).andExpect(status().isUnauthorized());
        mvc.perform(post("/v2/inventory/adjust").contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }
    @Test void siteMustUseOwnScope() throws Exception {
        mvc.perform(get("/v2/inventory/movements").session(session("3"))).andExpect(status().isForbidden());
        mvc.perform(get("/v2/inventory/movements").session(session("3")).param("account_id","B")).andExpect(status().isForbidden());
        mvc.perform(get("/v2/inventory/movements").session(session("3")).param("account_id","A")).andExpect(status().isOk());
    }
    @Test void headquartersCanReadOtherAccountAndMapping() throws Exception {
        mvc.perform(get("/v2/inventory/movements").session(session("2")).param("account_id","B")).andExpect(status().isOk());
        mvc.perform(get("/v2/supplier-integration/site-mapping").session(session("2"))).andExpect(status().isOk());
        mvc.perform(get("/v2/supplier-integration/site-mapping").session(session("3")).param("account_id","A")).andExpect(status().isForbidden());
    }
    @Test void mutationRequiresRequestHeader() throws Exception {
        mvc.perform(post("/v2/inventory/adjust").session(session("3")).contentType("application/json").content("{}"))
            .andExpect(status().isForbidden());
    }
    @Test void overwritesActorAndInjectsSiteScope() throws Exception {
        mvc.perform(post("/v2/inventory/adjust").session(session("3")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{\"user_id\":\"forged\",\"order\":{\"user_id\":\"forged\"}}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.user_id").value("worker"))
            .andExpect(jsonPath("$.account_id").value("A")).andExpect(jsonPath("$.order.user_id").value("worker"));
    }
    @Test void rejectsForeignNestedAccount() throws Exception {
        mvc.perform(post("/v2/inventory/adjust").session(session("3")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{\"items\":[{\"account_id\":\"B\"}]}"))
            .andExpect(status().isForbidden());
    }
    /** 콘텐츠 게시판(2026-12-16): 보기·PDF 주소는 로그인한 현장도, 등록·파일 올리기는 본사만, 로그인 없으면 못 봄 */
    @Test void contentBoardReadForAllWriteForHeadquarters() throws Exception {
        mvc.perform(get("/v2/contents")).andExpect(status().isUnauthorized());
        mvc.perform(get("/v2/contents").session(session("3"))).andExpect(status().isOk());
        mvc.perform(get("/v2/contents/1/pdf-url").session(session("3"))).andExpect(status().isOk());
        mvc.perform(post("/v2/contents/upload-url").session(session("3")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/v2/contents").session(session("3")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/v2/contents").session(session("2")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{}")).andExpect(status().isOk());
    }
    /** 2026-12-17: 열람·재생 기록과 좋아요는 현장도, 통계는 본사만 */
    @Test void contentEventsAndLikesForAllStatsForHeadquarters() throws Exception {
        for (String path : List.of("/v2/contents/1/events", "/v2/contents/1/like"))
            mvc.perform(post(path).session(session("3")).header("X-Workspace-Request","1")
                .contentType("application/json").content("{}")).andExpect(status().isOk());
        for (String path : List.of("/v2/contents/stats", "/v2/contents/1/stats")) {
            mvc.perform(get(path).session(session("3"))).andExpect(status().isForbidden());
            mvc.perform(get(path).session(session("2"))).andExpect(status().isOk());
        }
    }
    @Test void rejectsForeignResourceEvenWhenAccountMatches() throws Exception {
        when(jdbc.queryForList(anyString(),eq(String.class),eq("foreign-balance"))).thenReturn(List.of("B"));
        mvc.perform(post("/v2/inventory/adjust").session(session("3")).header("X-Workspace-Request","1")
            .contentType("application/json").content("{\"account_id\":\"A\",\"inventory_balance_id\":\"foreign-balance\"}"))
            .andExpect(status().isForbidden());
    }
}
