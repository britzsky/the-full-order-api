package com.example.demo.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** 아워홈 상품 저장 백그라운드 작업: 바로 돌아오고, 같은 사업장·납품일은 한 번만, 끝나면 결과·실패 문구. */
class OurhomeCatalogSyncJobsTest {
	private static final Map<String, Object> INPUT = Map.of("account_id", "A1", "siteCode", "S1", "deliveryDate", "2026-12-11", "user_id", "hq");

	@Test
	@SuppressWarnings("unchecked")
	void startsInBackgroundReportsProgressAndResult() throws Exception {
		var sync = mock(OurhomeCatalogSyncService.class);
		var release = new CountDownLatch(1);
		when(sync.sync(anyMap(), any())).thenAnswer(call -> {
			((Consumer<String>) call.getArgument(1)).accept("아워홈 상품 목록 받는 중 500 / 1000건");
			assertTrue(release.await(5, TimeUnit.SECONDS));
			return Map.of("products", 1000, "changed", 1000);
		});
		var jobs = new OurhomeCatalogSyncJobs(sync);
		try {
			var started = jobs.start(INPUT);
			assertEquals("RUNNING", started.get("status"));
			String id = started.get("job_id").toString();
			// 같은 사업장·납품일을 다시 누르면 새 작업 없이 같은 작업
			assertEquals(id, jobs.start(INPUT).get("job_id"));
			waitFor(() -> String.valueOf(jobs.job(id).get("message")).contains("500 / 1000"));
			assertEquals(id, jobs.latest("S1").get("job_id"));
			release.countDown();
			waitFor(() -> "DONE".equals(jobs.job(id).get("status")));
			assertEquals(1000, jobs.job(id).get("products"));
			assertTrue(jobs.job(id).get("message").toString().contains("1000건 저장 완료"));
			verify(sync, times(1)).sync(anyMap(), any());
		} finally {
			release.countDown();
			jobs.close();
		}
	}

	@Test
	void failureKeepsReadableMessage() throws Exception {
		var sync = mock(OurhomeCatalogSyncService.class);
		when(sync.sync(anyMap(), any())).thenThrow(new IllegalArgumentException("발주 가능일을 선택하세요."));
		var jobs = new OurhomeCatalogSyncJobs(sync);
		try {
			String id = jobs.start(INPUT).get("job_id").toString();
			waitFor(() -> "FAILED".equals(jobs.job(id).get("status")));
			assertEquals("발주 가능일을 선택하세요.", jobs.job(id).get("message"));
			assertNull(jobs.job("unknown"));
			assertThrows(IllegalArgumentException.class, () -> jobs.start(Map.of("account_id", "A1")));
		} finally {
			jobs.close();
		}
	}

	private static void waitFor(java.util.function.BooleanSupplier done) throws InterruptedException {
		for (int i = 0; i < 100 && !done.getAsBoolean(); i++)
			Thread.sleep(50);
		assertTrue(done.getAsBoolean());
	}
}
