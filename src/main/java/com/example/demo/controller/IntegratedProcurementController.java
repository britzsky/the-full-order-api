package com.example.demo.controller;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.example.demo.service.ProcurementBatchService;
import com.example.demo.service.OurhomeCatalogSyncJobs;
import com.fasterxml.jackson.databind.JsonNode;
@RestController
public class IntegratedProcurementController {
    private final ProcurementBatchService batches;
    private final OurhomeCatalogSyncJobs catalogJobs;
    public IntegratedProcurementController(ProcurementBatchService batches,OurhomeCatalogSyncJobs catalogJobs){this.batches=batches;this.catalogJobs=catalogJobs;}
    @PostMapping("/Procurement/OrdersBatch")
    public ResponseEntity<?> order(@RequestBody JsonNode input){return execute(()->batches.submit(input));}
    /** 아워홈 사업장 연결·상품 저장: 백그라운드 작업을 시작하고 작업 상태(job_id, status RUNNING)를 바로 돌려준다. */
    @PostMapping("/v2/supplier-integration/ourhome/sync-catalog")
    public ResponseEntity<?> sync(@RequestBody Map<String,Object> input){return execute(()->catalogJobs.start(input));}
    /** 작업 상태: status RUNNING·DONE·FAILED, message(진행 문구), 끝나면 products·changed. */
    @GetMapping("/v2/supplier-integration/ourhome/sync-catalog/jobs/{jobId}")
    public ResponseEntity<?> syncJob(@PathVariable("jobId") String jobId){
        var job=catalogJobs.job(jobId);
        return job==null?ResponseEntity.status(404).body(Map.of("message","저장 작업 기록이 없습니다(끝난 지 1시간이 지났거나 서버가 다시 시작됨). 상품 목록을 새로고침해 확인해주세요.")):ResponseEntity.ok(job);
    }
    /** 이 사업장의 가장 최근 저장 작업(없으면 빈 객체). 화면을 다시 열면 진행 중인 작업을 이어 본다. */
    @GetMapping("/v2/supplier-integration/ourhome/sync-catalog/jobs")
    public ResponseEntity<?> latestSyncJob(@RequestParam(name="siteCode") String siteCode){
        var job=catalogJobs.latest(siteCode);
        return ResponseEntity.ok(job==null?Map.of():job);
    }
    private ResponseEntity<?> execute(Supplier<Map<String,Object>> action){
        try{return ResponseEntity.ok(action.get());}
        catch(ProcurementBatchService.NotSubmittedException e){return ResponseEntity.badRequest().body(Map.of("message",e.getMessage(),"not_submitted",true));}
        catch(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("message",e.getMessage()));}
        catch(IllegalStateException e){return ResponseEntity.status(502).body(Map.of("message",e.getMessage()));}
    }
}
