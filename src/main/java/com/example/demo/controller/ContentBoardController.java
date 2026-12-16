package com.example.demo.controller;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.example.demo.security.WorkspaceAccess;
import com.example.demo.service.ContentBoardService;
import com.example.demo.service.ContentBoardService.Kind;
import com.example.demo.service.S3FileStorageService;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 콘텐츠 게시판(2026-12-16). 보기·영상 재생·PDF 내려받기는 로그인한 본사·현장 모두,
 * 등록·수정·삭제·파일 올리기(GET이 아닌 요청)는 본사만(WorkspaceAccess). 작성자는 로그인 세션의 user_id.
 */
@RestController
@RequestMapping("/v2/contents")
public class ContentBoardController {
	private final ContentBoardService service;
	private final S3FileStorageService storage;

	public ContentBoardController(ContentBoardService service, S3FileStorageService storage) {
		this.service = service;
		this.storage = storage;
	}

	/*
	 * part : 콘텐츠 게시판 method : list comment : 목록(최근 등록 먼저). 파일 경로는 주지 않음
	 */
	@GetMapping
	public ResponseEntity<?> list() { return run(service::list); }

	/*
	 * part : 콘텐츠 게시판 method : get comment : 한 건(제목·내용·작성자·reg_dt·mod_dt·파일 이름/크기·has_pdf)
	 */
	@GetMapping("/{contentId}")
	public ResponseEntity<?> get(@PathVariable long contentId) { return run(() -> service.get(contentId)); }

	/*
	 * part : 콘텐츠 게시판 method : uploadUrl comment : 파일 올릴 주소(본사). body: kind(VIDEO/PDF), file_name, content_type, size
	 * → path, upload_url(운영은 S3 기한 있는 주소, 로컬은 /v2/contents/local-upload), content_type(PUT 때 이 값으로)
	 */
	@PostMapping("/upload-url")
	public ResponseEntity<?> uploadUrl(@RequestBody Map<String, Object> body) { return run(() -> service.uploadTicket(body)); }

	/*
	 * part : 콘텐츠 게시판 method : localUpload comment : 로컬(디스크) 저장일 때만 파일 본문을 받는다(본사)
	 */
	@PutMapping("/local-upload")
	public ResponseEntity<?> localUpload(@RequestParam String path, HttpServletRequest request) {
		return run(() -> {
			try {
				service.localUpload(path, request.getInputStream());
			} catch (IOException e) {
				throw new IllegalStateException("파일을 저장하지 못했습니다.", e);
			}
			return Map.of("code", 200, "path", path);
		});
	}

	/*
	 * part : 콘텐츠 게시판 method : create comment : 등록(본사). body: title, content, video_path·video_name, pdf_path·pdf_name(선택)
	 */
	@PostMapping
	public ResponseEntity<?> create(@RequestBody Map<String, Object> body, HttpServletRequest request) {
		return run(() -> service.create(body, userId(request)));
	}

	/*
	 * part : 콘텐츠 게시판 method : update comment : 수정(본사). 새로 올린 파일 경로만 바뀜, remove_pdf=true면 PDF 빼기. mod_dt 기록
	 */
	@PutMapping("/{contentId}")
	public ResponseEntity<?> update(@PathVariable long contentId, @RequestBody Map<String, Object> body, HttpServletRequest request) {
		return run(() -> service.update(contentId, body, userId(request)));
	}

	/*
	 * part : 콘텐츠 게시판 method : delete comment : 삭제(본사). 목록에서 빠지고 파일은 남는다
	 */
	@DeleteMapping("/{contentId}")
	public ResponseEntity<?> delete(@PathVariable long contentId, HttpServletRequest request) {
		return run(() -> service.delete(contentId, userId(request)));
	}

	/*
	 * part : 콘텐츠 게시판 method : videoUrl comment : 영상 재생 주소 { url } (운영: S3 기한 있는 주소)
	 */
	@GetMapping("/{contentId}/video-url")
	public ResponseEntity<?> videoUrl(@PathVariable long contentId) { return run(() -> service.fileUrl(contentId, Kind.VIDEO)); }

	/*
	 * part : 콘텐츠 게시판 method : pdfUrl comment : 레시피 PDF 내려받기 주소 { url, file_name } (본사·현장)
	 */
	@GetMapping("/{contentId}/pdf-url")
	public ResponseEntity<?> pdfUrl(@PathVariable long contentId) { return run(() -> service.fileUrl(contentId, Kind.PDF)); }

	/*
	 * part : 콘텐츠 게시판 method : file comment : 로컬 저장 파일 흘려보내기(Range 지원 — 영상 구간 이동). 운영은 S3 주소로 넘긴다
	 */
	@GetMapping("/{contentId}/file/{kind}")
	public ResponseEntity<Resource> file(@PathVariable long contentId, @PathVariable String kind) {
		Kind fileKind = Kind.valueOf(kind.toUpperCase(java.util.Locale.ROOT));
		if (storage.isS3Enabled()) {
			String url = String.valueOf(service.fileUrl(contentId, fileKind).get("url"));
			return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(url)).build();
		}
		ContentBoardService.LocalFile local = service.localFile(contentId, fileKind);
		if (!Files.isRegularFile(local.path())) return ResponseEntity.notFound().build();
		MediaType type;
		try {
			type = MediaType.parseMediaType(local.contentType());
		} catch (RuntimeException e) {
			type = MediaType.APPLICATION_OCTET_STREAM;
		}
		return ResponseEntity.ok().contentType(type)
				.header(HttpHeaders.CONTENT_DISPOSITION, (fileKind == Kind.PDF ? "attachment" : "inline") + "; filename*=UTF-8''"
						+ URLEncoder.encode(local.name(), StandardCharsets.UTF_8).replace("+", "%20"))
				.body(new FileSystemResource(local.path()));
	}

	private static String userId(HttpServletRequest request) {
		return WorkspaceAccess.user(request).userId();
	}

	private ResponseEntity<?> run(Supplier<?> action) {
		try {
			return ResponseEntity.ok(action.get());
		} catch (IllegalArgumentException e) {
			return ResponseEntity.badRequest().body(Map.of("code", 400, "message", e.getMessage()));
		}
	}
}
