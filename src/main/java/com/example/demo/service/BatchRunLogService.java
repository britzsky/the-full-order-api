package com.example.demo.service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.example.demo.mapper.BatchRunLogMapper;

/**
 * 배치 실행 기록(2026-12-22 사용자 요청: 서버에 접속하지 않고 화면에서 배치 결과 확인). 예약 작업을 감싸 시작·끝·성공·실패 건수·요약을
 * tb_batch_run_log에 남긴다. 기록이 실패해도(표가 아직 없는 등) 배치는 그대로 돈다 — 기록은 로그 경고로만.
 */
@Service
public class BatchRunLogService {
	private static final Logger log = LoggerFactory.getLogger(BatchRunLogService.class);
	private final BatchRunLogMapper mapper;

	public BatchRunLogService(BatchRunLogMapper mapper) {
		this.mapper = mapper;
	}

	/** 성공·실패 건수(배치마다 세는 단위가 다름). 모르면 null */
	public record Counts(Integer success, Integer failure) {
		public static Counts of(Object success, Object failure) {
			return new Counts(number(success), number(failure));
		}
	}

	public <T> T run(String job, Supplier<T> work, Function<T, Counts> counts) {
		return run(job, work, counts, true);
	}

	/** keepEmpty=false면 성공·실패가 모두 0인 실행(할 일이 없던 잦은 배치)은 기록을 지운다. 오류로 멈춘 실행은 항상 남긴다. */
	public <T> T run(String job, Supplier<T> work, Function<T, Counts> counts, boolean keepEmpty) {
		Object runId = start(job);
		T result;
		try {
			result = work.get();
		} catch (RuntimeException e) {
			finish(runId, job, "FAILED", null, errorText(e));
			throw e;
		}
		Counts c;
		try {
			c = counts.apply(result);
		} catch (RuntimeException e) {
			c = new Counts(null, null);
		}
		int success = c.success() == null ? 0 : c.success(), failure = c.failure() == null ? 0 : c.failure();
		if (!keepEmpty && success == 0 && failure == 0) {
			remove(runId);
			return result;
		}
		String status = failure == 0 ? "SUCCESS" : success == 0 ? "FAILED" : "PARTIAL";
		Map<String, Object> row = new HashMap<>();
		row.put("success_count", c.success());
		row.put("failure_count", c.failure());
		row.put("summary", cut(String.valueOf(result), 2000));
		finish(runId, job, status, row, null);
		return result;
	}

	private static String errorText(RuntimeException e) {
		String message = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
		return cut(message, 1000);
	}

	private Object start(String job) {
		try {
			Map<String, Object> row = new HashMap<>();
			row.put("job_code", job);
			mapper.start(row);
			return row.get("run_id");
		} catch (RuntimeException e) {
			log.warn("배치 실행 기록 시작 실패 job={}: {}", job, e.getMessage());
			return null;
		}
	}

	private void finish(Object runId, String job, String status, Map<String, Object> values, String error) {
		if (runId == null)
			return;
		try {
			Map<String, Object> row = values == null ? new HashMap<>() : values;
			row.put("run_id", runId);
			row.put("status", status);
			row.put("error_message", error);
			mapper.finish(row);
		} catch (RuntimeException e) {
			log.warn("배치 실행 기록 마무리 실패 job={}: {}", job, e.getMessage());
		}
	}

	private void remove(Object runId) {
		if (runId == null)
			return;
		try {
			mapper.remove(runId);
		} catch (RuntimeException e) {
			log.warn("빈 배치 실행 기록 삭제 실패: {}", e.getMessage());
		}
	}

	static String cut(String value, int max) {
		return value == null || value.length() <= max ? value : value.substring(0, max - 1) + "…";
	}

	static Integer number(Object value) {
		if (value == null)
			return null;
		if (value instanceof Number n)
			return n.intValue();
		try {
			return Integer.valueOf(value.toString().trim());
		} catch (NumberFormatException e) {
			return null;
		}
	}
}
