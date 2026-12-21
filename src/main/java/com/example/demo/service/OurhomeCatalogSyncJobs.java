package com.example.demo.service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import jakarta.annotation.PreDestroy;

/**
 * 아워홈 '이 사업장 연결·상품 저장'을 백그라운드로 돌린다.
 * 상품 1만여 건 저장은 nginx 60초를 넘길 수 있어(2026-12-09 504) 요청은 작업만 시작하고 바로 돌아오며,
 * 화면은 작업 번호로 상태를 묻는다. 작업 기록은 이 서버 메모리에만 있고(재시작하면 사라짐) 끝난 뒤 1시간 보관한다.
 * 같은 사업장·납품일 작업이 돌고 있으면 새로 시작하지 않고 그 작업을 돌려준다.
 */
@Service
public class OurhomeCatalogSyncJobs {
	private static final Logger log = LoggerFactory.getLogger(OurhomeCatalogSyncJobs.class);
	static final long KEEP_MINUTES = 60;
	private final OurhomeCatalogSyncService sync;
	private final Map<String, Map<String, Object>> jobs = new ConcurrentHashMap<>();
	private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4), r -> {
		Thread t = new Thread(r, "ourhome-catalog-sync");
		t.setDaemon(true);
		return t;
	});

	public OurhomeCatalogSyncJobs(OurhomeCatalogSyncService sync) {
		this.sync = sync;
	}

	public synchronized Map<String, Object> start(Map<String, Object> input) {
		String account = required(input, "account_id", "거래처"), site = required(input, "siteCode", "아워홈 사업장"),
				date = required(input, "deliveryDate", "납품일");
		cleanup();
		for (var job : jobs.values())
			if ("RUNNING".equals(job.get("status")) && site.equals(job.get("siteCode")) && date.equals(job.get("deliveryDate")))
				return view(job);
		Map<String, Object> job = new ConcurrentHashMap<>();
		String id = UUID.randomUUID().toString();
		job.put("job_id", id);
		job.put("status", "RUNNING");
		job.put("message", "아워홈 상품 목록을 받기 시작했습니다.");
		job.put("account_id", account);
		job.put("siteCode", site);
		job.put("deliveryDate", date);
		job.put("started_at", LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).toString());
		jobs.put(id, job);
		Map<String, Object> command = new HashMap<>(input);
		try {
			executor.execute(() -> run(job, command));
		} catch (RejectedExecutionException e) {
			jobs.remove(id);
			throw new IllegalStateException("다른 상품 저장이 여러 건 진행 중입니다. 잠시 후 다시 시도해주세요.");
		}
		return view(job);
	}

	private void run(Map<String, Object> job, Map<String, Object> command) {
		try {
			var result = sync.sync(command, message -> job.put("message", message));
			job.put("products", result.get("products"));
			job.put("changed", result.get("changed"));
			job.put("message", job.get("siteCode") + " · " + job.get("deliveryDate") + " 상품 " + result.get("products") + "건 저장 완료");
			job.put("status", "DONE");
		} catch (IllegalArgumentException | IllegalStateException e) {
			job.put("message", e.getMessage() == null ? "상품 저장에 실패했습니다." : e.getMessage());
			job.put("status", "FAILED");
		} catch (RuntimeException e) {
			log.warn("아워홈 상품 저장 실패: site={}, date={}", job.get("siteCode"), job.get("deliveryDate"), e);
			job.put("message", "상품 저장에 실패했습니다. 잠시 후 다시 시도해주세요.");
			job.put("status", "FAILED");
		} finally {
			job.put("finished_at", LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).toString());
		}
	}

	/** 작업 번호로 상태 조회. 없으면(끝난 지 1시간 지남·서버 재시작) null. */
	public Map<String, Object> job(String id) {
		var job = id == null ? null : jobs.get(id);
		return job == null ? null : view(job);
	}

	/** 이 사업장의 가장 최근 작업(화면을 다시 열었을 때 진행 중인 작업을 이어 보기). 없으면 null. */
	public Map<String, Object> latest(String siteCode) {
		cleanup();
		return jobs.values().stream().filter(j -> Objects.equals(siteCode, j.get("siteCode")))
				.max(Comparator.comparing(j -> j.get("started_at").toString())).map(this::view).orElse(null);
	}

	private Map<String, Object> view(Map<String, Object> job) {
		return new LinkedHashMap<>(new TreeMap<>(job));
	}

	private void cleanup() {
		var limit = LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusMinutes(KEEP_MINUTES);
		jobs.values().removeIf(j -> j.get("finished_at") != null && LocalDateTime.parse(j.get("finished_at").toString()).isBefore(limit));
	}

	private static String required(Map<String, Object> input, String key, String label) {
		Object value = input == null ? null : input.get(key);
		String text = value == null ? "" : value.toString().trim();
		if (text.isEmpty())
			throw new IllegalArgumentException(label + "을(를) 선택해주세요.");
		return text;
	}

	@PreDestroy
	public void close() {
		executor.shutdownNow();
	}
}
