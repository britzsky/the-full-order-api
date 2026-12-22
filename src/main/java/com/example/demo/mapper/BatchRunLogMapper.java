package com.example.demo.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 배치(예약 작업) 실행 기록(tb_batch_run_log, 2026-12-22). 시작에 RUNNING으로 넣고 끝나면 결과를 채운다 */
@Mapper
public interface BatchRunLogMapper {
    @Insert("INSERT INTO tb_batch_run_log(job_code,status,started_at) VALUES(#{job_code},'RUNNING',NOW())")
    @Options(useGeneratedKeys = true, keyProperty = "run_id", keyColumn = "run_id")
    int start(Map<String,Object> row);

    @Update("UPDATE tb_batch_run_log SET status=#{status},finished_at=NOW(),success_count=#{success_count},failure_count=#{failure_count},summary=#{summary},error_message=#{error_message} WHERE run_id=#{run_id}")
    int finish(Map<String,Object> row);

    /** 할 일이 없었던 잦은 배치(주문 대사 등)는 기록을 남기지 않는다 */
    @Delete("DELETE FROM tb_batch_run_log WHERE run_id=#{run_id}")
    int remove(Object runId);

    /** 기간 기록(최신순, 최대 500건). job_code가 있으면 그 배치만 */
    @Select("<script>SELECT run_id,job_code,status,started_at,finished_at,success_count,failure_count,summary,error_message"
            + " FROM tb_batch_run_log WHERE started_at&gt;=#{from} AND started_at&lt;DATE_ADD(#{to},INTERVAL 1 DAY)"
            + "<if test='job_code!=null and job_code!=\"\"'> AND job_code=#{job_code}</if>"
            + " ORDER BY run_id DESC LIMIT 500</script>")
    List<Map<String,Object>> list(Map<String,Object> p);

    /** 배치마다 가장 최근 실행(기간과 상관없이) */
    @Select("SELECT l.run_id,l.job_code,l.status,l.started_at,l.finished_at,l.success_count,l.failure_count,l.summary,l.error_message"
            + " FROM tb_batch_run_log l JOIN (SELECT job_code,MAX(run_id) run_id FROM tb_batch_run_log GROUP BY job_code) m ON m.run_id=l.run_id"
            + " ORDER BY l.job_code")
    List<Map<String,Object>> latest();
}
