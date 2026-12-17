package com.example.demo.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 콘텐츠 게시판(tb_content_board, 2026-12-16). 파일은 저장 경로만 — 실제 파일은 S3(로컬은 디스크).
 * 2026-12-17: 게시물 종류(content_kind), 열람·재생·내려받기 기록(tb_content_event), 좋아요(tb_content_like), 본사 통계.
 */
@Mapper
public interface ContentBoardMapper {
    String COLUMNS = "b.content_id,b.title,b.content,b.content_kind,b.video_name,b.video_size,b.video_type,b.pdf_name,b.pdf_size,"
            + "CASE WHEN b.pdf_path IS NULL THEN 'N' ELSE 'Y' END has_pdf,b.user_id,"
            + "DATE_FORMAT(b.reg_dt,'%Y-%m-%d %H:%i:%s') reg_dt,DATE_FORMAT(b.mod_dt,'%Y-%m-%d %H:%i:%s') mod_dt,b.mod_user_id";

    /** 지운 것 빼고 최근 등록 먼저. 조회·재생·내려받기·좋아요 수(전체 기간, 본사 포함)와 내가 좋아요 눌렀는지 */
    @Select("SELECT " + COLUMNS + ",COALESCE(e.view_count,0) view_count,COALESCE(e.play_count,0) play_count,"
            + "COALESCE(e.download_count,0) download_count,COALESCE(l.like_count,0) like_count,"
            + "CASE WHEN m.user_id IS NULL THEN 'N' ELSE 'Y' END liked"
            + " FROM tb_content_board b"
            + " LEFT JOIN (SELECT content_id,SUM(event_type='VIEW') view_count,SUM(event_type='PLAY') play_count,"
            + "SUM(event_type='DOWNLOAD') download_count FROM tb_content_event GROUP BY content_id) e ON e.content_id=b.content_id"
            + " LEFT JOIN (SELECT content_id,COUNT(*) like_count FROM tb_content_like GROUP BY content_id) l ON l.content_id=b.content_id"
            + " LEFT JOIN tb_content_like m ON m.content_id=b.content_id AND m.user_id=#{userId}"
            + " WHERE b.del_yn='N' ORDER BY b.reg_dt DESC,b.content_id DESC")
    List<Map<String, Object>> list(@Param("userId") String userId);

    /** 한 건(파일 경로 포함 — 경로는 서버 안에서만 쓰고 응답에서는 뺀다) */
    @Select("SELECT " + COLUMNS + ",b.video_path,b.pdf_path FROM tb_content_board b WHERE b.content_id=#{contentId} AND b.del_yn='N'")
    Map<String, Object> find(@Param("contentId") long contentId);

    @Insert("INSERT INTO tb_content_board(title,content,content_kind,video_path,video_name,video_size,video_type,pdf_path,pdf_name,pdf_size,user_id)"
            + " VALUES(#{title},#{content},#{content_kind},#{video_path},#{video_name},#{video_size},#{video_type},#{pdf_path},#{pdf_name},#{pdf_size},#{user_id})")
    @Options(useGeneratedKeys = true, keyProperty = "content_id", keyColumn = "content_id")
    int insert(Map<String, Object> row);

    /** 제목·내용·파일 수정(종류는 바꾸지 않는다). 바꾸지 않은 파일은 호출하는 쪽이 기존 값을 그대로 넘긴다 */
    @Update("UPDATE tb_content_board SET title=#{title},content=#{content},video_path=#{video_path},video_name=#{video_name},"
            + "video_size=#{video_size},video_type=#{video_type},pdf_path=#{pdf_path},pdf_name=#{pdf_name},pdf_size=#{pdf_size},"
            + "mod_dt=NOW(),mod_user_id=#{user_id} WHERE content_id=#{content_id} AND del_yn='N'")
    int update(Map<String, Object> row);

    /** 삭제 표시(파일·기록은 남긴다) */
    @Update("UPDATE tb_content_board SET del_yn='Y',mod_dt=NOW(),mod_user_id=#{userId} WHERE content_id=#{contentId} AND del_yn='N'")
    int delete(@Param("contentId") long contentId, @Param("userId") String userId);

    // ---- 기록·좋아요(2026-12-17) ----

    /** 같은 사람이 같은 콘텐츠에 since 뒤로 같은 기록을 남겼는지(짧은 시간에 다시 열면 한 번만 센다) */
    @Select("SELECT COUNT(*) FROM tb_content_event WHERE user_id=#{userId} AND content_id=#{contentId} AND event_type=#{type} AND reg_dt>=#{since}")
    int recentEvents(@Param("contentId") long contentId, @Param("type") String type, @Param("userId") String userId,
            @Param("since") LocalDateTime since);

    @Insert("INSERT INTO tb_content_event(content_id,event_type,user_id,account_id,hq_yn,reg_dt)"
            + " VALUES(#{contentId},#{type},#{userId},#{accountId},#{hqYn},#{at})")
    int insertEvent(@Param("contentId") long contentId, @Param("type") String type, @Param("userId") String userId,
            @Param("accountId") String accountId, @Param("hqYn") String hqYn, @Param("at") LocalDateTime at);

    /** 좋아요(이미 눌렀으면 그대로) */
    @Insert("INSERT IGNORE INTO tb_content_like(content_id,user_id,account_id,hq_yn,reg_dt) VALUES(#{contentId},#{userId},#{accountId},#{hqYn},#{at})")
    int insertLike(@Param("contentId") long contentId, @Param("userId") String userId, @Param("accountId") String accountId,
            @Param("hqYn") String hqYn, @Param("at") LocalDateTime at);

    @Delete("DELETE FROM tb_content_like WHERE content_id=#{contentId} AND user_id=#{userId}")
    int deleteLike(@Param("contentId") long contentId, @Param("userId") String userId);

    @Select("SELECT COUNT(*) FROM tb_content_like WHERE content_id=#{contentId}")
    int likeCount(@Param("contentId") long contentId);

    // ---- 본사 통계(2026-12-17) — 기간 [from, to), includeHq=false면 본사 사용자 기록을 뺀다 ----

    String EVENT_RANGE = " reg_dt>=#{from} AND reg_dt<#{to} AND (#{includeHq} OR hq_yn='N')";

    /** 콘텐츠별: 횟수와 사람 수(같은 사람이 여러 번 = 1명), 본 사업장 수, 기간 안에 누른 좋아요(지금도 눌려 있는 것) */
    @Select("SELECT b.content_id,b.title,b.content_kind,b.user_id,DATE_FORMAT(b.reg_dt,'%Y-%m-%d %H:%i:%s') reg_dt,"
            + "COALESCE(e.view_count,0) view_count,COALESCE(e.viewer_count,0) viewer_count,"
            + "COALESCE(e.play_count,0) play_count,COALESCE(e.player_count,0) player_count,"
            + "COALESCE(e.download_count,0) download_count,COALESCE(e.downloader_count,0) downloader_count,"
            + "COALESCE(e.site_count,0) site_count,COALESCE(l.like_count,0) like_count"
            + " FROM tb_content_board b"
            + " LEFT JOIN (SELECT content_id,SUM(event_type='VIEW') view_count,COUNT(DISTINCT CASE WHEN event_type='VIEW' THEN user_id END) viewer_count,"
            + "SUM(event_type='PLAY') play_count,COUNT(DISTINCT CASE WHEN event_type='PLAY' THEN user_id END) player_count,"
            + "SUM(event_type='DOWNLOAD') download_count,COUNT(DISTINCT CASE WHEN event_type='DOWNLOAD' THEN user_id END) downloader_count,"
            + "COUNT(DISTINCT account_id) site_count FROM tb_content_event WHERE" + EVENT_RANGE + " GROUP BY content_id) e ON e.content_id=b.content_id"
            + " LEFT JOIN (SELECT content_id,COUNT(*) like_count FROM tb_content_like WHERE" + EVENT_RANGE + " GROUP BY content_id) l ON l.content_id=b.content_id"
            + " WHERE b.del_yn='N' ORDER BY b.reg_dt DESC,b.content_id DESC")
    List<Map<String, Object>> statsByContent(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to, @Param("includeHq") boolean includeHq);

    /** 기간 전체: 횟수, 쓴 사람 수, 사업장 수(지운 콘텐츠 기록 빼고) */
    @Select("SELECT COALESCE(SUM(e.event_type='VIEW'),0) view_count,COALESCE(SUM(e.event_type='PLAY'),0) play_count,"
            + "COALESCE(SUM(e.event_type='DOWNLOAD'),0) download_count,COUNT(DISTINCT e.user_id) user_count,COUNT(DISTINCT e.account_id) site_count,"
            + "(SELECT COUNT(*) FROM tb_content_like l JOIN tb_content_board lb ON lb.content_id=l.content_id AND lb.del_yn='N'"
            + " WHERE l.reg_dt>=#{from} AND l.reg_dt<#{to} AND (#{includeHq} OR l.hq_yn='N')) like_count"
            + " FROM tb_content_event e JOIN tb_content_board b ON b.content_id=e.content_id AND b.del_yn='N'"
            + " WHERE e.reg_dt>=#{from} AND e.reg_dt<#{to} AND (#{includeHq} OR e.hq_yn='N')")
    Map<String, Object> statsSummary(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to, @Param("includeHq") boolean includeHq);

    /** 사업장 이름(AccountSource.name과 같은 식 — 애너테이션에는 상수만 들어가서 여기 적음) */
    String SITE_NAME = "COALESCE((SELECT x_a.account_name FROM the_full.tb_account x_a WHERE x_a.account_id=s.account_id LIMIT 1),"
            + "(SELECT x_o.account_name FROM tb_order_account x_o WHERE x_o.account_id=s.account_id LIMIT 1))";

    /** 한 콘텐츠를 사업장별로: 어느 사업장이 얼마나 봤는지. 본사 사용자는 account_id NULL 한 줄. 재생·내려받기 많은 곳 먼저 */
    @Select("SELECT s.*," + SITE_NAME + " account_name FROM (SELECT e.account_id,MAX(e.hq_yn) hq_yn,"
            + "SUM(e.event_type='VIEW') view_count,SUM(e.event_type='PLAY') play_count,"
            + "SUM(e.event_type='DOWNLOAD') download_count,COUNT(DISTINCT e.user_id) user_count,"
            + "DATE_FORMAT(MAX(e.reg_dt),'%Y-%m-%d %H:%i:%s') last_dt,COUNT(*) total_count"
            + " FROM tb_content_event e WHERE e.content_id=#{contentId} AND e.reg_dt>=#{from} AND e.reg_dt<#{to} AND (#{includeHq} OR e.hq_yn='N')"
            + " GROUP BY e.account_id) s ORDER BY s.play_count+s.download_count DESC,s.total_count DESC")
    List<Map<String, Object>> statsBySite(@Param("contentId") long contentId, @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to, @Param("includeHq") boolean includeHq);

}
