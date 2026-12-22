package com.example.demo.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.example.demo.mapper.BatchRunLogMapper;

class BatchRunLogServiceTest {
	private final BatchRunLogMapper mapper = mock(BatchRunLogMapper.class);
	private final BatchRunLogService service = new BatchRunLogService(mapper);

	private void startReturnsId() {
		when(mapper.start(anyMap())).thenAnswer(i -> { Map<String, Object> row = i.getArgument(0); row.put("run_id", 7L); return 1; });
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> finished() {
		ArgumentCaptor<Map<String, Object>> row = ArgumentCaptor.forClass(Map.class);
		verify(mapper).finish(row.capture());
		return row.getValue();
	}

	@Test
	void recordsStatusByCounts() {
		startReturnsId();
		var result = service.run("JOB", () -> Map.of("ok", 3, "bad", 1), r -> BatchRunLogService.Counts.of(r.get("ok"), r.get("bad")));
		assertThat(result).containsEntry("ok", 3);
		assertThat(finished()).containsEntry("run_id", 7L).containsEntry("status", "PARTIAL").containsEntry("success_count", 3)
				.containsEntry("failure_count", 1).containsEntry("error_message", null);
	}

	@Test
	void allFailedIsFailedAndNoFailureIsSuccess() {
		startReturnsId();
		service.run("JOB", () -> 0, r -> new BatchRunLogService.Counts(0, 2));
		assertThat(finished()).containsEntry("status", "FAILED");
		reset(mapper);
		startReturnsId();
		service.run("JOB", () -> 0, r -> new BatchRunLogService.Counts(5, 0));
		assertThat(finished()).containsEntry("status", "SUCCESS");
	}

	@Test
	void exceptionIsRecordedAndRethrown() {
		startReturnsId();
		assertThatThrownBy(() -> service.run("JOB", () -> { throw new IllegalStateException("공급사 응답 없음"); }, r -> null))
				.isInstanceOf(IllegalStateException.class);
		assertThat(finished()).containsEntry("status", "FAILED").containsEntry("error_message", "공급사 응답 없음");
	}

	@Test
	void emptyFrequentRunIsRemoved() {
		startReturnsId();
		service.run("JOB", () -> Map.of("checked", 0), r -> BatchRunLogService.Counts.of(r.get("checked"), 0), false);
		verify(mapper).remove(7L);
		verify(mapper, never()).finish(anyMap());
	}

	@Test
	void jobStillRunsWhenLogTableIsMissing() {
		when(mapper.start(anyMap())).thenThrow(new RuntimeException("Table 'tb_batch_run_log' doesn't exist"));
		var result = service.run("JOB", () -> "done", r -> new BatchRunLogService.Counts(1, 0));
		assertThat(result).isEqualTo("done");
		verify(mapper, never()).finish(anyMap());
	}

	@Test
	void longSummaryIsCut() {
		startReturnsId();
		service.run("JOB", () -> "가".repeat(3000), r -> new BatchRunLogService.Counts(1, 0));
		assertThat((String) finished().get("summary")).hasSize(2000).endsWith("…");
	}
}
