package com.example.demo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.server.ResponseStatusException;

import com.example.demo.controller.S3ImageController;
import com.example.demo.mapper.ContentBoardMapper;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** 콘텐츠 게시판(2026-12-16): 올리기 두 단계, 등록·수정 파일 확인, 보기 주소, /image/**로 못 받게 막기 */
class ContentBoardServiceTest {

	@TempDir
	Path dir;

	private final ContentBoardMapper mapper = mock(ContentBoardMapper.class);

	private static <T> ObjectProvider<T> provider(T instance) {
		return new ObjectProvider<T>() {
			@Override public T getObject() { return instance; }
			@Override public T getObject(Object... args) { return instance; }
			@Override public T getIfAvailable() { return instance; }
			@Override public T getIfUnique() { return instance; }
		};
	}

	private S3FileStorageService localStorage() {
		return new S3FileStorageService(provider(null), false, "", "", dir.toString());
	}

	/** 로컬: upload-url → local-upload로 파일 쓰기 → 등록 경로 */
	private String uploadLocal(ContentBoardService service, String kind, String name, byte[] bytes) throws Exception {
		Map<String, Object> ticket = service.uploadTicket(Map.of("kind", kind, "file_name", name, "content_type", "", "size", bytes.length));
		assertThat(ticket.get("direct")).isEqualTo(false);
		String url = ticket.get("upload_url").toString();
		assertThat(url).startsWith("/v2/contents/local-upload?path=");
		String path = URLDecoder.decode(url.substring(url.indexOf('=') + 1), StandardCharsets.UTF_8);
		assertThat(path).isEqualTo(ticket.get("path"));
		service.localUpload(path, new ByteArrayInputStream(bytes));
		return path;
	}

	@Test
	void localUploadThenCreateReadsSizeFromStorageAndSessionUser() throws Exception {
		ContentBoardService service = new ContentBoardService(mapper, localStorage());
		String video = uploadLocal(service, "VIDEO", "김치찜 개발.mp4", new byte[] { 1, 2, 3, 4, 5 });
		String pdf = uploadLocal(service, "pdf", "김치찜 레시피.pdf", new byte[] { 9, 9 });
		assertThat(video).startsWith("/image/content/video/").endsWith("_김치찜 개발.mp4");
		assertThat(pdf).startsWith("/image/content/pdf/");

		Map<String, Object> body = new HashMap<>(Map.of("title", "  김치찜  ", "content", "본사 개발 메뉴", "video_path", video,
				"video_name", "김치찜 개발.mp4", "video_size", 999999, "pdf_path", pdf, "pdf_name", "김치찜 레시피.pdf"));
		service.create(body, "hq_user");

		@SuppressWarnings({ "unchecked", "rawtypes" })
		ArgumentCaptor<Map<String, Object>> row = (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
		verify(mapper).insert(row.capture());
		assertThat(row.getValue()).containsEntry("title", "김치찜").containsEntry("user_id", "hq_user")
				.containsEntry("video_path", video).containsEntry("video_size", 5L).containsEntry("video_type", "video/mp4")
				.containsEntry("pdf_path", pdf).containsEntry("pdf_name", "김치찜 레시피.pdf").containsEntry("pdf_size", 2L);
	}

	@Test
	void refusesWrongFilesAndPathsOutsideContentFolder() throws Exception {
		ContentBoardService service = new ContentBoardService(mapper, localStorage());
		assertThatThrownBy(() -> service.uploadTicket(Map.of("kind", "VIDEO", "file_name", "a.exe", "size", 10)))
				.hasMessageContaining("mp4");
		assertThatThrownBy(() -> service.uploadTicket(Map.of("kind", "PDF", "file_name", "a.docx", "size", 10)))
				.hasMessageContaining("PDF 파일만");
		assertThatThrownBy(() -> service.uploadTicket(Map.of("kind", "VIDEO", "file_name", "a.mp4", "size", ContentBoardService.MAX_VIDEO_BYTES + 1)))
				.hasMessageContaining("5GB");
		assertThatThrownBy(() -> service.localUpload("/image/menu/x.jpg", new ByteArrayInputStream(new byte[] { 1 })))
				.hasMessageContaining("경로");
		// 아직 안 올린 영상 경로, 영상 칸에 PDF 경로, 다른 폴더 경로는 등록되지 않는다
		assertThatThrownBy(() -> service.create(Map.of("title", "t", "video_path", "/image/content/video/none.mp4"), "hq"))
				.hasMessageContaining("아직 올라가지");
		String pdf = uploadLocal(service, "PDF", "r.pdf", new byte[] { 1 });
		assertThatThrownBy(() -> service.create(Map.of("title", "t", "video_path", pdf), "hq")).hasMessageContaining("경로");
		assertThatThrownBy(() -> service.create(Map.of("title", "t", "video_path", "/image/menu/a.mp4"), "hq")).hasMessageContaining("경로");
		assertThatThrownBy(() -> service.create(Map.of("title", " ", "video_path", pdf), "hq")).hasMessageContaining("제목");
		assertThatThrownBy(() -> service.create(Map.of("title", "t"), "hq")).hasMessageContaining("영상");
		verify(mapper, never()).insert(any());
	}

	@Test
	void updateKeepsUnchangedFilesAndCanRemovePdf() throws Exception {
		ContentBoardService service = new ContentBoardService(mapper, localStorage());
		Map<String, Object> before = new LinkedHashMap<>(Map.of("content_id", 7L, "video_path", "/image/content/video/old.mp4",
				"video_name", "old.mp4", "video_size", 100L, "video_type", "video/mp4", "pdf_path", "/image/content/pdf/old.pdf",
				"pdf_name", "old.pdf", "pdf_size", 20L));
		when(mapper.find(7L)).thenReturn(before);
		when(mapper.update(any())).thenReturn(1);

		String newPdf = uploadLocal(service, "PDF", "new.pdf", new byte[] { 1, 2, 3 });
		service.update(7L, Map.of("title", "새 제목", "video_path", "/image/content/video/old.mp4", "pdf_path", newPdf, "pdf_name", "new.pdf"), "hq2");
		service.update(7L, Map.of("title", "새 제목", "remove_pdf", true), "hq2");

		@SuppressWarnings({ "unchecked", "rawtypes" })
		ArgumentCaptor<Map<String, Object>> rows = (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
		verify(mapper, org.mockito.Mockito.times(2)).update(rows.capture());
		assertThat(rows.getAllValues().get(0)).containsEntry("video_path", "/image/content/video/old.mp4").containsEntry("video_size", 100L)
				.containsEntry("pdf_path", newPdf).containsEntry("pdf_size", 3L).containsEntry("user_id", "hq2").containsEntry("content_id", 7L);
		assertThat(rows.getAllValues().get(1)).containsEntry("video_path", "/image/content/video/old.mp4").containsEntry("pdf_path", null)
				.containsEntry("pdf_name", null);
	}

	@Test
	void fileUrlsAreLocalEndpointsAndDetailHidesPaths() {
		ContentBoardService service = new ContentBoardService(mapper, localStorage());
		Map<String, Object> row = new HashMap<>(Map.of("content_id", 3L, "title", "t", "video_path", "/image/content/video/a.mp4", "video_name", "a.mp4"));
		when(mapper.find(3L)).thenReturn(row);
		assertThat(service.fileUrl(3L, ContentBoardService.Kind.VIDEO)).containsEntry("url", "/v2/contents/3/file/video");
		assertThatThrownBy(() -> service.fileUrl(3L, ContentBoardService.Kind.PDF)).isInstanceOf(ResponseStatusException.class)
				.hasMessageContaining("PDF가 없습니다");
		assertThat(service.get(3L)).doesNotContainKeys("video_path", "pdf_path");
		when(mapper.find(anyLong())).thenReturn(null);
		assertThatThrownBy(() -> service.get(99L)).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void s3ModeGivesSignedPutAndAttachmentDownload() {
		S3FileStorageService storage = new S3FileStorageService(provider(mock(S3Client.class)), true, "thefull-upload", "uploads/image", dir.toString());
		storage.setPresigner(S3Presigner.builder().region(Region.AP_NORTHEAST_2)
				.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIAEXAMPLE", "secret"))).build());
		ContentBoardService service = new ContentBoardService(mapper, storage);

		Map<String, Object> ticket = service.uploadTicket(Map.of("kind", "VIDEO", "file_name", "영상.mov", "content_type", "video/quicktime", "size", 1234));
		assertThat(ticket.get("direct")).isEqualTo(true);
		assertThat(ticket.get("content_type")).isEqualTo("video/quicktime");
		String put = ticket.get("upload_url").toString();
		assertThat(put).startsWith("https://thefull-upload.s3.ap-northeast-2.amazonaws.com/uploads/image/content/video/")
				.contains("X-Amz-Signature=");

		when(mapper.find(5L)).thenReturn(Map.of("content_id", 5L, "video_path", "/image/content/video/a.mp4", "video_name", "a.mp4",
				"pdf_path", "/image/content/pdf/b.pdf", "pdf_name", "김치찜 레시피.pdf"));
		String pdf = service.fileUrl(5L, ContentBoardService.Kind.PDF).get("url").toString();
		assertThat(pdf).contains("/uploads/image/content/pdf/b.pdf").contains("response-content-disposition=attachment");
		String video = service.fileUrl(5L, ContentBoardService.Kind.VIDEO).get("url").toString();
		assertThat(video).contains("response-content-disposition=inline").contains("X-Amz-Expires=" + Duration.ofHours(6).toSeconds());
	}

	@Test
	void publicImagePathDoesNotServeContentFiles() throws Exception {
		S3FileStorageService storage = localStorage();
		Path file = dir.resolve("content/video/a.mp4");
		Files.createDirectories(file.getParent());
		Files.write(file, new byte[] { 1 });
		Files.createDirectories(dir.resolve("menu"));
		Files.write(dir.resolve("menu/a.jpg"), new byte[] { 1 });
		S3ImageController controller = new S3ImageController(storage);
		var request = mock(jakarta.servlet.http.HttpServletRequest.class);
		when(request.getRequestURI()).thenReturn("/image/content/video/a.mp4");
		assertThat(controller.view(request).getStatusCode().value()).isEqualTo(404);
		when(request.getRequestURI()).thenReturn("/image/%63ontent/video/a.mp4");
		assertThat(controller.view(request).getStatusCode().value()).isEqualTo(404);
		when(request.getRequestURI()).thenReturn("/image/menu/a.jpg");
		assertThat(controller.view(request).getStatusCode().value()).isEqualTo(200);
		verify(mapper, never()).find(eq(0L));
	}
}
