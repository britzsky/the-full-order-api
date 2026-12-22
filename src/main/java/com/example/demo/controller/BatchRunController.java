package com.example.demo.controller;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.example.demo.mapper.BatchRunLogMapper;

/** 배치(예약 작업) 실행 기록 조회(2026-12-22). 본사 전용(WorkspaceAccess) */
@RestController
@RequestMapping("/v2/batch-runs")
public class BatchRunController {
	private final BatchRunLogMapper mapper;

	public BatchRunController(BatchRunLogMapper mapper) {
		this.mapper = mapper;
	}

	/*
	 * part : 배치 실행 기록 method : list comment : 기간(from~to, 기본 최근 7일)·배치별 실행 기록(최신 500건)과 배치마다 가장 최근 실행
	 */
	@GetMapping
	public ResponseEntity<?> list(@RequestParam(value = "from", required = false) String from,
			@RequestParam(value = "to", required = false) String to,
			@RequestParam(value = "job_code", required = false) String jobCode) {
		LocalDate end, start;
		try {
			end = to == null || to.isBlank() ? LocalDate.now(ZoneId.of("Asia/Seoul")) : LocalDate.parse(to);
			start = from == null || from.isBlank() ? end.minusDays(6) : LocalDate.parse(from);
		} catch (DateTimeParseException e) {
			return ResponseEntity.badRequest().body(Map.of("code", 400, "message", "기간은 YYYY-MM-DD 형식이어야 합니다."));
		}
		if (start.isAfter(end))
			return ResponseEntity.badRequest().body(Map.of("code", 400, "message", "시작일이 종료일보다 늦습니다."));
		Map<String, Object> p = new HashMap<>();
		p.put("from", start.toString());
		p.put("to", end.toString());
		p.put("job_code", jobCode);
		return ResponseEntity.ok(Map.of("from", start.toString(), "to", end.toString(), "rows", mapper.list(p), "latest", mapper.latest()));
	}
}
