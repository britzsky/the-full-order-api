package com.example.demo.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 콘텐츠 게시판(tb_content_board, 2026-12-16). 파일은 저장 경로만 — 실제 파일은 S3(로컬은 디스크) */
@Mapper
public interface ContentBoardMapper {
    String COLUMNS = "content_id,title,content,video_name,video_size,video_type,pdf_name,pdf_size,"
            + "CASE WHEN pdf_path IS NULL THEN 'N' ELSE 'Y' END has_pdf,user_id,"
            + "DATE_FORMAT(reg_dt,'%Y-%m-%d %H:%i:%s') reg_dt,DATE_FORMAT(mod_dt,'%Y-%m-%d %H:%i:%s') mod_dt,mod_user_id";

    /** 지운 것 빼고 최근 등록 먼저 */
    @Select("SELECT " + COLUMNS + " FROM tb_content_board WHERE del_yn='N' ORDER BY reg_dt DESC,content_id DESC")
    List<Map<String, Object>> list();

    /** 한 건(파일 경로 포함 — 경로는 서버 안에서만 쓰고 응답에서는 뺀다) */
    @Select("SELECT " + COLUMNS + ",video_path,pdf_path FROM tb_content_board WHERE content_id=#{contentId} AND del_yn='N'")
    Map<String, Object> find(@Param("contentId") long contentId);

    @Insert("INSERT INTO tb_content_board(title,content,video_path,video_name,video_size,video_type,pdf_path,pdf_name,pdf_size,user_id)"
            + " VALUES(#{title},#{content},#{video_path},#{video_name},#{video_size},#{video_type},#{pdf_path},#{pdf_name},#{pdf_size},#{user_id})")
    @Options(useGeneratedKeys = true, keyProperty = "content_id", keyColumn = "content_id")
    int insert(Map<String, Object> row);

    /** 제목·내용·파일 수정. 바꾸지 않은 파일은 호출하는 쪽이 기존 값을 그대로 넘긴다 */
    @Update("UPDATE tb_content_board SET title=#{title},content=#{content},video_path=#{video_path},video_name=#{video_name},"
            + "video_size=#{video_size},video_type=#{video_type},pdf_path=#{pdf_path},pdf_name=#{pdf_name},pdf_size=#{pdf_size},"
            + "mod_dt=NOW(),mod_user_id=#{user_id} WHERE content_id=#{content_id} AND del_yn='N'")
    int update(Map<String, Object> row);

    /** 삭제 표시(파일은 남긴다) */
    @Update("UPDATE tb_content_board SET del_yn='Y',mod_dt=NOW(),mod_user_id=#{userId} WHERE content_id=#{contentId} AND del_yn='N'")
    int delete(@Param("contentId") long contentId, @Param("userId") String userId);
}
