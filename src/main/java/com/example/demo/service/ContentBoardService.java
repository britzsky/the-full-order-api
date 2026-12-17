package com.example.demo.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.mapper.ContentBoardMapper;
import com.example.demo.security.WorkspaceUser;

/**
 * 콘텐츠 게시판(2026-12-16 사용자 요청): 본사가 메뉴 개발 영상 + 레시피 PDF를 올리고 본사·현장이 본다.
 * 등록·수정·삭제는 본사만(WorkspaceAccess), 보기·PDF 내려받기는 로그인한 본사·현장 모두.
 *
 * 파일 올리기는 두 단계: ① upload-url로 저장 경로와 올릴 주소를 받고 ② 브라우저가 그 주소로 파일을 PUT한 뒤
 * ③ 등록·수정 요청에 경로를 넣는다. 운영(S3)은 ②가 S3로 바로 가서 영상이 커도 서버·nginx 한도와 상관없다(사용자 결정).
 * 로컬(디스크)은 ②가 이 서버의 local-upload로 온다. 보기·내려받기도 운영은 S3 기한 있는 주소, 로컬은 서버가 흘려보낸다.
 *
 * 2026-12-17 사용자 요청: 영상과 레시피 PDF를 따로 올린다(게시물 종류 content_kind — 한 주는 영상, 한 주는 PDF).
 * 열람(VIEW)·영상 재생(PLAY)·PDF 내려받기(DOWNLOAD)를 사람·사업장별로 남기고 좋아요를 받아, 본사 콘텐츠전략팀이 통계를 본다.
 * 같은 사람이 짧은 시간에 다시 열거나 재생하면 한 번만 센다(열람·재생 30분, 내려받기 1분 — 두 번 누름 방지).
 */
@Service
public class ContentBoardService {
	/** 저장 폴더(S3 키 앞부분). 이 폴더는 로그인 없이 열린 /image/** 로는 받을 수 없다(S3ImageController) */
	public static final String FOLDER = "content";
	static final long MAX_VIDEO_BYTES = 5L * 1024 * 1024 * 1024; // S3 한 번 PUT 최대 5GB
	static final long MAX_PDF_BYTES = 100L * 1024 * 1024;
	private static final Duration UPLOAD_TTL = Duration.ofHours(2);
	/** 재생 중 구간 이동도 같은 주소를 쓰므로 영상은 넉넉히, PDF는 누르자마자 받으니 짧게 */
	private static final Duration VIDEO_TTL = Duration.ofHours(6);
	private static final Duration PDF_TTL = Duration.ofMinutes(10);
	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	/** 같은 사람이 이 시간 안에 다시 하면 세지 않는다 */
	private static final Map<String, Duration> REPEAT_WINDOW = Map.of("VIEW", Duration.ofMinutes(30), "PLAY", Duration.ofMinutes(30),
			"DOWNLOAD", Duration.ofMinutes(1));
	/** 통계 '전체 기간' 시작 */
	private static final LocalDate STATS_BEGIN = LocalDate.of(2026, 1, 1);
	private static final Map<String, String> VIDEO_TYPES = Map.of("mp4", "video/mp4", "m4v", "video/x-m4v", "mov", "video/quicktime", "webm", "video/webm");

	public enum Kind {
		VIDEO, PDF;

		String folder() { return name().toLowerCase(Locale.ROOT); }

		static Kind of(Object value) {
			try {
				return Kind.valueOf(String.valueOf(value).trim().toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("파일 종류는 VIDEO 또는 PDF입니다.");
			}
		}
	}

	private final ContentBoardMapper mapper;
	private final S3FileStorageService storage;

	public ContentBoardService(ContentBoardMapper mapper, S3FileStorageService storage) {
		this.mapper = mapper;
		this.storage = storage;
	}

	/** 목록 + 조회·재생·내려받기·좋아요 수, 내가 좋아요 눌렀는지 */
	public List<Map<String, Object>> list(String userId) {
		return mapper.list(userId);
	}

	public Map<String, Object> get(long contentId) {
		Map<String, Object> row = new LinkedHashMap<>(find(contentId));
		row.remove("video_path");
		row.remove("pdf_path");
		return row;
	}

	/** ① 올릴 파일의 저장 경로와 올릴 주소. body: kind(VIDEO/PDF), file_name, content_type, size */
	public Map<String, Object> uploadTicket(Map<String, Object> body) {
		Kind kind = Kind.of(body.get("kind"));
		String fileName = text(body.get("file_name"));
		if (fileName.isBlank()) throw new IllegalArgumentException("파일 이름이 없습니다.");
		long size = size(body.get("size"));
		String contentType = contentType(kind, fileName, text(body.get("content_type")));
		if (size <= 0) throw new IllegalArgumentException("빈 파일은 올릴 수 없습니다.");
		long max = kind == Kind.VIDEO ? MAX_VIDEO_BYTES : MAX_PDF_BYTES;
		if (size > max) throw new IllegalArgumentException((kind == Kind.VIDEO ? "영상은 5GB" : "PDF는 100MB") + "까지 올릴 수 있습니다.");

		String path = storage.newStoredPath(fileName, FOLDER, kind.folder());
		Map<String, Object> ticket = new LinkedHashMap<>();
		ticket.put("path", path);
		ticket.put("content_type", contentType);
		if (storage.isS3Enabled()) {
			ticket.put("upload_url", storage.presignUpload(path, contentType, size, UPLOAD_TTL));
			ticket.put("direct", true);
		} else {
			ticket.put("upload_url", "/v2/contents/local-upload?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
			ticket.put("direct", false);
		}
		return ticket;
	}

	/** ② 로컬(디스크) 저장일 때만: 브라우저가 보낸 파일을 그 경로에 쓴다 */
	public void localUpload(String path, InputStream body) throws IOException {
		if (storage.isS3Enabled()) throw new IllegalArgumentException("운영 저장소는 S3로 바로 올립니다.");
		Kind kind = kindOfPath(path);
		Path target = storage.localPath(path);
		Files.createDirectories(target.getParent());
		long written = Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
		if (written > (kind == Kind.VIDEO ? MAX_VIDEO_BYTES : MAX_PDF_BYTES)) {
			Files.deleteIfExists(target);
			throw new IllegalArgumentException("파일이 너무 큽니다.");
		}
	}

	/**
	 * ③ 등록. body: content_kind(VIDEO/PDF, 없으면 VIDEO), title, content, 영상이면 video_path·video_name, PDF면 pdf_path·pdf_name.
	 * 게시물마다 파일 하나(2026-12-17) — 다른 종류 파일 경로는 무시한다.
	 */
	public Map<String, Object> create(Map<String, Object> body, String userId) {
		Kind kind = text(body.get("content_kind")).isBlank() ? Kind.VIDEO : Kind.of(body.get("content_kind"));
		Map<String, Object> row = fields(body);
		row.put("content_kind", kind.name());
		attach(row, Map.of(), kind == Kind.VIDEO ? Kind.PDF : Kind.VIDEO, null);
		attach(row, body, kind, null);
		if (row.get(kind == Kind.VIDEO ? "video_path" : "pdf_path") == null)
			throw new IllegalArgumentException(kind == Kind.VIDEO ? "영상을 올려 주세요." : "레시피 PDF를 올려 주세요.");
		row.put("user_id", userId);
		mapper.insert(row);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("code", 200);
		result.put("message", "콘텐츠를 등록했습니다.");
		result.put("content_id", row.get("content_id"));
		return result;
	}

	/**
	 * 수정. 종류는 바꾸지 않는다. 새 파일 경로를 넣은 것만 바뀐다(게시물의 파일은 뺄 수 없고 바꾸기만).
	 * 영상 게시물: 영상만 바꾼다. 2026-12-16에 영상과 같이 올린 PDF는 remove_pdf=true로 뺄 수만 있다.
	 */
	public Map<String, Object> update(long contentId, Map<String, Object> body, String userId) {
		Map<String, Object> before = find(contentId);
		Kind kind = kindOf(before);
		Map<String, Object> row = fields(body);
		row.put("content_id", contentId);
		if (kind == Kind.PDF) {
			attach(row, Map.of(), Kind.VIDEO, before);
			attach(row, body, Kind.PDF, before);
		} else if (Boolean.parseBoolean(text(body.get("remove_pdf")))) {
			attach(row, body, Kind.VIDEO, before);
			row.put("pdf_path", null);
			row.put("pdf_name", null);
			row.put("pdf_size", null);
		} else {
			attach(row, body, Kind.VIDEO, before);
			attach(row, Map.of(), Kind.PDF, before);
		}
		row.put("user_id", userId);
		if (mapper.update(row) != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "콘텐츠를 찾을 수 없습니다.");
		return Map.of("code", 200, "message", "콘텐츠를 수정했습니다.", "content_id", contentId);
	}

	public Map<String, Object> delete(long contentId, String userId) {
		if (mapper.delete(contentId, userId) != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "콘텐츠를 찾을 수 없습니다.");
		return Map.of("code", 200, "message", "콘텐츠를 삭제했습니다.");
	}

	/**
	 * 영상 재생·PDF 내려받기 주소. 운영은 S3 기한 있는 주소(영상은 S3가 구간 요청을 바로 처리), 로컬은 이 서버의 file 주소('/'로 시작).
	 */
	public Map<String, Object> fileUrl(long contentId, Kind kind) {
		Map<String, Object> row = find(contentId);
		String path = text(row.get(kind == Kind.VIDEO ? "video_path" : "pdf_path"));
		if (path.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing(kind));
		String name = text(row.get(kind == Kind.VIDEO ? "video_name" : "pdf_name"));
		String url = storage.isS3Enabled()
				? storage.presignDownload(path, name, kind == Kind.PDF, kind == Kind.VIDEO ? VIDEO_TTL : PDF_TTL)
				: "/v2/contents/" + contentId + "/file/" + kind.folder();
		return Map.of("url", url, "file_name", name);
	}

	/**
	 * PDF 보기 주소(2026-12-17 사용자 요청: 레시피를 화면에서 장마다 넘겨 본다). 내려받기와 달리 inline이고 다운로드 횟수에 넣지 않는다.
	 * 운영은 S3 기한 있는 주소 — 화면 스크립트(pdf.js)가 읽으므로 버킷 CORS에 GET이 있어야 한다(docs/CONTENT_BOARD_SETUP.md).
	 */
	public Map<String, Object> pdfViewUrl(long contentId) {
		Map<String, Object> row = find(contentId);
		String path = text(row.get("pdf_path"));
		if (path.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing(Kind.PDF));
		String name = text(row.get("pdf_name"));
		String url = storage.isS3Enabled() ? storage.presignDownload(path, name, false, PDF_TTL) : "/v2/contents/" + contentId + "/file/pdf";
		return Map.of("url", url, "file_name", name);
	}

	/** 로컬(디스크) 저장일 때 서버가 흘려보낼 파일 */
	public LocalFile localFile(long contentId, Kind kind) {
		Map<String, Object> row = find(contentId);
		String path = text(row.get(kind == Kind.VIDEO ? "video_path" : "pdf_path"));
		if (path.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing(kind));
		String type = kind == Kind.VIDEO ? text(row.get("video_type")) : "application/pdf";
		return new LocalFile(storage.localPath(path), text(row.get(kind == Kind.VIDEO ? "video_name" : "pdf_name")), type);
	}

	public record LocalFile(Path path, String name, String contentType) { }

	// ---- 기록·좋아요·통계(2026-12-17) ----

	/**
	 * 열람(VIEW)·영상 재생(PLAY)·PDF 내려받기(DOWNLOAD) 기록. 같은 사람이 짧은 시간에 다시 하면 남기지 않는다.
	 * 화면이 보내는 것은 VIEW·PLAY뿐이고 DOWNLOAD는 서버가 PDF 주소를 줄 때 남긴다. 기록이 실패해도 보기는 막지 않는다(호출하는 쪽).
	 */
	public Map<String, Object> record(long contentId, String type, WorkspaceUser user) {
		String event = text(type).trim().toUpperCase(Locale.ROOT);
		if (!REPEAT_WINDOW.containsKey(event)) throw new IllegalArgumentException("기록 종류는 VIEW·PLAY·DOWNLOAD입니다.");
		Map<String, Object> row = find(contentId);
		if (event.equals("PLAY") && text(row.get("video_name")).isBlank()) throw new IllegalArgumentException("영상이 없는 콘텐츠입니다.");
		LocalDateTime now = LocalDateTime.now(SEOUL);
		boolean recorded = mapper.recentEvents(contentId, event, user.userId(), now.minus(REPEAT_WINDOW.get(event))) == 0;
		if (recorded) mapper.insertEvent(contentId, event, user.userId(), siteOf(user), user.headquarters() ? "Y" : "N", now);
		return Map.of("code", 200, "recorded", recorded);
	}

	/** 좋아요 누르기·취소. 지금 상태와 좋아요 수를 돌려준다 */
	public Map<String, Object> like(long contentId, boolean liked, WorkspaceUser user) {
		find(contentId);
		if (liked) mapper.insertLike(contentId, user.userId(), siteOf(user), user.headquarters() ? "Y" : "N", LocalDateTime.now(SEOUL));
		else mapper.deleteLike(contentId, user.userId());
		return Map.of("code", 200, "liked", liked, "like_count", mapper.likeCount(contentId));
	}

	/**
	 * 본사 통계: 기간 [from, to] (yyyy-MM-dd, 서울 날짜). from이 없으면 전체 기간, to가 없으면 오늘. include_hq가 아니면 본사 사용자 기록을 뺀다.
	 * 콘텐츠별 횟수·사람 수·사업장 수·좋아요와 기간 합계.
	 */
	public Map<String, Object> stats(String from, String to, boolean includeHq) {
		LocalDate[] range = range(from, to);
		LocalDateTime start = range[0].atStartOfDay(), end = range[1].plusDays(1).atStartOfDay();
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("from", range[0].toString());
		result.put("to", range[1].toString());
		result.put("include_hq", includeHq);
		result.put("summary", mapper.statsSummary(start, end, includeHq));
		result.put("items", mapper.statsByContent(start, end, includeHq));
		return result;
	}

	/** 한 콘텐츠를 어느 사업장이 얼마나 봤는지(기간·본사 포함 여부는 stats와 같다) */
	public Map<String, Object> siteStats(long contentId, String from, String to, boolean includeHq) {
		Map<String, Object> content = get(contentId);
		LocalDate[] range = range(from, to);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("content_id", contentId);
		result.put("title", content.get("title"));
		result.put("sites", mapper.statsBySite(contentId, range[0].atStartOfDay(), range[1].plusDays(1).atStartOfDay(), includeHq));
		return result;
	}

	private static LocalDate[] range(String from, String to) {
		try {
			LocalDate end = text(to).isBlank() ? LocalDate.now(SEOUL) : LocalDate.parse(to.trim());
			LocalDate start = text(from).isBlank() ? STATS_BEGIN : LocalDate.parse(from.trim());
			if (start.isAfter(end)) throw new IllegalArgumentException("시작일이 종료일보다 늦습니다.");
			return new LocalDate[] { start, end };
		} catch (DateTimeParseException e) {
			throw new IllegalArgumentException("날짜는 2026-12-01처럼 넣어 주세요.");
		}
	}

	/** 현장 사용자의 소속 거래처(본사는 NULL — 통계에서 '본사' 한 줄) */
	private static String siteOf(WorkspaceUser user) {
		return user.headquarters() || user.accountId().isBlank() ? null : user.accountId();
	}

	private static Kind kindOf(Map<String, Object> row) {
		return text(row.get("content_kind")).equals("PDF") ? Kind.PDF : Kind.VIDEO;
	}

	private static String missing(Kind kind) {
		return kind == Kind.VIDEO ? "이 콘텐츠에는 영상이 없습니다." : "이 콘텐츠에는 레시피 PDF가 없습니다.";
	}

	private Map<String, Object> find(long contentId) {
		Map<String, Object> row = mapper.find(contentId);
		if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "콘텐츠를 찾을 수 없습니다.");
		return row;
	}

	private static Map<String, Object> fields(Map<String, Object> body) {
		String title = text(body.get("title")).trim();
		if (title.isEmpty()) throw new IllegalArgumentException("제목을 입력해 주세요.");
		if (title.length() > 200) throw new IllegalArgumentException("제목은 200자까지 쓸 수 있습니다.");
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("title", title);
		String content = text(body.get("content"));
		row.put("content", content.isBlank() ? null : content);
		return row;
	}

	/**
	 * 요청에 새 파일 경로가 있으면 실제로 올라갔는지 확인하고 크기는 저장소에서 읽는다(화면이 보낸 크기를 믿지 않음).
	 * 없으면 before(수정 전)의 값을 그대로 둔다.
	 */
	private void attach(Map<String, Object> row, Map<String, Object> body, Kind kind, Map<String, Object> before) {
		String prefix = kind == Kind.VIDEO ? "video" : "pdf";
		String path = text(body.get(prefix + "_path"));
		String previous = before == null ? "" : text(before.get(prefix + "_path"));
		if (path.isBlank() || path.equals(previous)) {
			row.put(prefix + "_path", before == null || previous.isBlank() ? null : previous);
			row.put(prefix + "_name", before == null ? null : before.get(prefix + "_name"));
			row.put(prefix + "_size", before == null ? null : before.get(prefix + "_size"));
			if (kind == Kind.VIDEO) row.put("video_type", before == null ? null : before.get("video_type"));
			return;
		}
		if (kindOfPath(path) != kind) throw new IllegalArgumentException("파일 경로를 확인해 주세요.");
		S3FileStorageService.StoredObjectMetadata meta;
		try {
			meta = storage.metadata(path);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException((kind == Kind.VIDEO ? "영상" : "PDF") + " 파일이 아직 올라가지 않았습니다. 다시 올려 주세요.");
		}
		String name = text(body.get(prefix + "_name")).trim();
		if (name.isBlank()) name = meta.filename().replaceFirst("^[0-9a-fA-F-]{36}_", "");
		row.put(prefix + "_path", path);
		row.put(prefix + "_name", name.length() > 255 ? name.substring(name.length() - 255) : name);
		row.put(prefix + "_size", meta.contentLength());
		if (kind == Kind.VIDEO) row.put("video_type", contentType(Kind.VIDEO, name, text(meta.contentType())));
	}

	/** 저장 경로가 콘텐츠 폴더(content/video/·content/pdf/)의 것인지와 그 종류 */
	private Kind kindOfPath(String path) {
		String key;
		try {
			key = storage.toObjectKey(path);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("파일 경로를 확인해 주세요.");
		}
		for (Kind kind : Kind.values())
			if (key.startsWith(FOLDER + "/" + kind.folder() + "/") && key.indexOf('/', (FOLDER + "/" + kind.folder() + "/").length()) < 0) return kind;
		throw new IllegalArgumentException("파일 경로를 확인해 주세요.");
	}

	/** 확장자로 종류를 확인하고 MIME 타입을 정한다(브라우저가 빈 타입을 주는 경우가 있어 확장자 기준) */
	static String contentType(Kind kind, String fileName, String given) {
		String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
		if (kind == Kind.PDF) {
			if (!ext.equals("pdf")) throw new IllegalArgumentException("레시피는 PDF 파일만 올릴 수 있습니다.");
			return "application/pdf";
		}
		if (!VIDEO_TYPES.containsKey(ext)) throw new IllegalArgumentException("영상은 mp4·mov·m4v·webm 파일만 올릴 수 있습니다.");
		return given != null && given.startsWith("video/") ? given : VIDEO_TYPES.get(ext);
	}

	private static long size(Object value) {
		try {
			return Long.parseLong(text(value).trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("파일 크기를 확인해 주세요.");
		}
	}

	private static String text(Object value) {
		return value == null ? "" : value.toString();
	}
}
